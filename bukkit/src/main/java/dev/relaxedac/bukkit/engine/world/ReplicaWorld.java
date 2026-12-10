package dev.relaxedac.bukkit.engine.world;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * Per-player replica of the world as the client has been told about it, built from chunk, block
 * update and section update packets. All access happens on the owning player's Netty event loop.
 *
 * <p>Two layers sit on top of the confirmed state:
 * <ul>
 *   <li><b>pending</b> – changes sent to the client but not yet confirmed by a transaction pong.
 *       The client may or may not have applied them, so physics accepts either view.</li>
 *   <li><b>predicted</b> – client-side predictions (blocks the player placed/broke locally, awaiting
 *       the server's acknowledgement).</li>
 * </ul>
 */
public final class ReplicaWorld implements BlockView {
    private final Long2ObjectOpenHashMap<Section[]> columns = new Long2ObjectOpenHashMap<>();
    private final Long2IntOpenHashMap pending = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap predicted = new Long2IntOpenHashMap();
    /** Action sequence of each entry in {@link #predicted}: the prediction ends with that acknowledgement. */
    private final Long2IntOpenHashMap predictedSeq = new Long2IntOpenHashMap();
    /** In-flight change count per position; two or more means the client may be in any of several states. */
    private final Long2IntOpenHashMap inflight = new Long2IntOpenHashMap();
    private int unstableCount;
    /** Blocks the client changed on its own (placing, breaking, using doors): position -> action sequence. */
    private final Long2IntOpenHashMap clientPredicted = new Long2IntOpenHashMap();
    /** The subset of {@link #clientPredicted} that came from placing / using an item on a block. */
    private final Long2IntOpenHashMap clientPlaced = new Long2IntOpenHashMap();
    /**
     * Cells next to a block the client broke or placed itself: the client updates their shape at once (the other
     * half of a plant, door or bed, a torch on the broken block, fence arms), the replica only with the server's
     * update. Position -> action sequence, forgotten with the acknowledgement.
     */
    private final Long2IntOpenHashMap clientNear = new Long2IntOpenHashMap();
    /** Set when a lookup hit a position with several in-flight changes (tick becomes uncertain). */
    public boolean unstableTouched;
    private int minSectionY;
    private int sectionCount;
    private int airId;

    public ReplicaWorld(int minY, int height, int airId) {
        reset(minY, height);
        this.airId = airId;
        pending.defaultReturnValue(-1);
        predicted.defaultReturnValue(-1);
    }

    public void reset(int minY, int height) {
        columns.clear();
        pending.clear();
        predicted.clear();
        predictedSeq.clear();
        inflight.clear();
        unstableCount = 0;
        clientPredicted.clear();
        clientPlaced.clear();
        clientNear.clear();
        this.minSectionY = minY >> 4;
        this.sectionCount = Math.max(1, height >> 4);
    }

    public int minY() { return minSectionY << 4; }
    public int maxY() { return (minSectionY + sectionCount) << 4; }
    public int sectionCount() { return sectionCount; }

    public static long chunkKey(int cx, int cz) {
        return ((long) cx & 0xFFFFFFFFL) | (((long) cz & 0xFFFFFFFFL) << 32);
    }

    public static long posKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    public static int keyX(long k) { return (int) (k >> 38); }
    public static int keyY(long k) { return (int) (k << 52 >> 52); }
    public static int keyZ(long k) { return (int) (k << 26 >> 38); }

    public void putColumn(int cx, int cz, Section[] sections) {
        columns.put(chunkKey(cx, cz), sections);
    }

    public void removeColumn(int cx, int cz) {
        columns.remove(chunkKey(cx, cz));
    }

    public boolean isLoaded(int blockX, int blockZ) {
        return columns.containsKey(chunkKey(blockX >> 4, blockZ >> 4));
    }

    public int loadedChunks() { return columns.size(); }

    /** Confirmed state (what the client definitely has). */
    public int confirmed(int x, int y, int z) {
        Section[] col = columns.get(chunkKey(x >> 4, z >> 4));
        if (col == null) return UNLOADED;
        int si = (y >> 4) - minSectionY;
        if (si < 0 || si >= col.length) return airId;
        Section s = col[si];
        return s == null ? airId : s.get(x & 15, y & 15, z & 15);
    }

    public void setConfirmed(int x, int y, int z, int state) {
        Section[] col = columns.get(chunkKey(x >> 4, z >> 4));
        if (col == null) return;
        int si = (y >> 4) - minSectionY;
        if (si < 0 || si >= col.length) return;
        Section s = col[si];
        if (s == null || s.isShared()) {
            if (s != null && s.get(x & 15, y & 15, z & 15) == state) return;
            s = s == null ? Section.uniform(airId) : s.copy();
            col[si] = s;
        }
        s.set(x & 15, y & 15, z & 15, state);
    }

    @Override
    public int state(int x, int y, int z) {
        if (unstableCount > 0 && inflight.get(posKey(x, y, z)) >= 2) unstableTouched = true;
        if (!clientPredicted.isEmpty() && clientPredicted.containsKey(posKey(x, y, z))) unstableTouched = true;
        return confirmed(x, y, z);
    }

    /**
     * The client changed this block itself (prediction with {@code sequence}); until the server's
     * acknowledgement for that sequence is confirmed, the block may be in either state on the client.
     */
    public void clientPredict(int x, int y, int z, int sequence) {
        clientPredicted.put(posKey(x, y, z), sequence);
    }

    /** A predicted placement / block use: the block itself may differ on the client until acknowledged. */
    public void clientPredictPlace(int x, int y, int z, int sequence) {
        long k = posKey(x, y, z);
        clientPredicted.put(k, sequence);
        clientPlaced.put(k, sequence);
    }

    /** ClientboundBlockChangedAck(sequence) confirmed: predictions up to it are resolved. */
    public void ackPredictions(int sequence) {
        if (!predictedSeq.isEmpty()) {
            var it = predictedSeq.long2IntEntrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (e.getIntValue() <= sequence) {
                    predicted.remove(e.getLongKey());
                    it.remove();
                }
            }
        }
        if (!clientNear.isEmpty()) clientNear.values().removeIf(seq -> seq <= sequence);
        if (clientPredicted.isEmpty()) return;
        clientPredicted.values().removeIf(seq -> seq <= sequence);
        if (!clientPlaced.isEmpty()) clientPlaced.values().removeIf(seq -> seq <= sequence);
    }

    /** The client changed the block at this position itself: its neighbours may have changed with it. */
    public void clientChangedAround(int x, int y, int z, int sequence) {
        clientNear.put(posKey(x + 1, y, z), sequence);
        clientNear.put(posKey(x - 1, y, z), sequence);
        clientNear.put(posKey(x, y, z + 1), sequence);
        clientNear.put(posKey(x, y, z - 1), sequence);
        for (int dy = -2; dy <= 2; dy++) if (dy != 0) clientNear.put(posKey(x, y + dy, z), sequence);
    }

    public boolean nearOwnChange(int x, int y, int z) {
        return !clientNear.isEmpty() && clientNear.containsKey(posKey(x, y, z));
    }

    public boolean predictedByClient(int x, int y, int z) {
        return !clientPredicted.isEmpty() && clientPredicted.containsKey(posKey(x, y, z));
    }

    /**
     * Whether the block being mined may be a different one on the client: several server changes in flight,
     * or the client placed / used something there itself. The client's own dig packets do not count: they
     * only ever remove the block at the end.
     */
    public boolean unstableForDig(int x, int y, int z) {
        long k = posKey(x, y, z);
        return (unstableCount > 0 && inflight.get(k) >= 2) || (!clientPlaced.isEmpty() && clientPlaced.containsKey(k));
    }

    public boolean unstable(int x, int y, int z) {
        return (unstableCount > 0 && inflight.get(posKey(x, y, z)) >= 2) || predictedByClient(x, y, z);
    }

    // ---- pending (server → client, unconfirmed) ----

    public void addPending(int x, int y, int z, int state) {
        long k = posKey(x, y, z);
        pending.put(k, state);
        if (inflight.addTo(k, 1) == 1) unstableCount++;
    }

    public void confirmPending(int x, int y, int z, int state) {
        long k = posKey(x, y, z);
        int before = inflight.addTo(k, -1);
        if (before <= 1) {
            inflight.remove(k);
            if (pending.get(k) == state) pending.remove(k);
        } else if (before == 2) {
            unstableCount--;
        }
        setConfirmed(x, y, z, state);
    }
    public boolean hasPending() { return !pending.isEmpty() || !predicted.isEmpty(); }
    public Long2IntOpenHashMap pendingMap() { return pending; }

    // ---- client predictions (placing/breaking) ----

    public void predict(int x, int y, int z, int state) { predicted.put(posKey(x, y, z), state); }

    /**
     * The client finished breaking this block and removed it locally. Until the server's acknowledgement for
     * {@code sequence} reaches the client it sees air there (it even ignores block updates for the position), so
     * the optimistic view has air: a player who mines the block under their feet starts falling in that same tick.
     */
    public void predictBreak(int x, int y, int z, int sequence) {
        long k = posKey(x, y, z);
        predicted.put(k, airId);
        predictedSeq.put(k, sequence);
    }

    public void clearPrediction(int x, int y, int z) {
        predicted.remove(posKey(x, y, z));
        predictedSeq.remove(posKey(x, y, z));
    }

    public void clearPredictions() {
        predicted.clear();
        predictedSeq.clear();
    }
    public Long2IntOpenHashMap predictedMap() { return predicted; }

    /** A view where every pending change and client prediction is applied. */
    public BlockView optimisticView() {
        return (x, y, z) -> {
            long k = posKey(x, y, z);
            if (unstableCount > 0 && inflight.get(k) >= 2) unstableTouched = true;
            if (!clientPredicted.isEmpty() && clientPredicted.containsKey(k)) unstableTouched = true;
            int p = predicted.get(k);
            if (p >= 0) return p;
            int q = pending.get(k);
            if (q >= 0) return q;
            return confirmed(x, y, z);
        };
    }

    public long memoryBytes() {
        long total = 0;
        for (Section[] col : columns.values()) {
            for (Section s : col) if (s != null) total += s.memoryBytes();
        }
        return total;
    }
}
