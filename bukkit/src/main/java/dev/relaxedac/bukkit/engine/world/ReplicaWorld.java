package dev.relaxedac.bukkit.engine.world;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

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
    /**
     * The chunks, stored the way the client stores them ({@code ClientChunkCache.Storage}): a square of slots
     * around the view centre, a chunk's slot given by its coordinates modulo the square's width. A chunk is
     * only readable while it is within the radius of the centre, and it only goes away when the server tells
     * the client to forget it while it is in range or another chunk takes its slot. After a teleport far away
     * and back the client therefore still has the terrain it left, before the server has sent it again.
     */
    private Section[][] ring = new Section[0][];
    private long[] ringKey = new long[0];
    private int ringRadius = -1;
    private int ringRange = 1;
    private int chunkCount;
    private int viewDistance = 10;
    /** View centre as of the last packet sent: what the client has when it handles the packets sent after it. */
    private int sentCenterX, sentCenterZ;
    /** View centre the client is known to have (its answer arrived). */
    private int centerX, centerZ;
    private long cacheKey;
    private Section[] cacheCol;
    private boolean cacheValid;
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
    /** Marks of the tick being handled: they describe the world after its clicks, so they only count from the next tick on. */
    private final Long2IntOpenHashMap clientNearPending = new Long2IntOpenHashMap();
    /** Set when a lookup hit a position with several in-flight changes (tick becomes uncertain). */
    public boolean unstableTouched;
    private int minSectionY;
    private int sectionCount;
    private int airId;

    public ReplicaWorld(int minY, int height, int airId) {
        newLevel(minY, height);
        reset();
        this.airId = airId;
        pending.defaultReturnValue(-1);
        predicted.defaultReturnValue(-1);
    }

    /**
     * A login or respawn packet was sent: the client builds a new, empty level when it handles it, and the
     * chunks sent after it belong to that level (its view centre starts at 0,0 until the server sets it).
     */
    /** Counts levels: a change sent for an earlier level is not applied to this one. */
    private int generation;

    public int generation() { return generation; }

    public void newLevel(int minY, int height) {
        generation++;
        // changes in flight belonged to the old level; those sent from now on belong to this one
        pending.clear();
        inflight.clear();
        unstableCount = 0;
        swaps.clear();
        this.minSectionY = minY >> 4;
        this.sectionCount = Math.max(1, height >> 4);
        allocate(storageRadius(viewDistance));
        sentCenterX = sentCenterZ = 0;
        centerX = centerZ = 0;
    }

    /** {@code ClientChunkCache.calculateStorageRange}. */
    private static int storageRadius(int viewDistance) {
        return Math.max(2, viewDistance) + 3;
    }

    private void allocate(int radius) {
        ringRadius = radius;
        ringRange = radius * 2 + 1;
        ring = new Section[ringRange * ringRange][];
        ringKey = new long[ringRange * ringRange];
        chunkCount = 0;
        cacheValid = false;
    }

    private int slot(int cx, int cz) {
        return Math.floorMod(cz, ringRange) * ringRange + Math.floorMod(cx, ringRange);
    }

    /** The server's view distance as the client was told (login packet, SetChunkCacheRadius): resizes the storage. */
    public void viewDistance(int distance) {
        viewDistance = distance;
        int radius = storageRadius(distance);
        if (radius == ringRadius) return;
        Section[][] old = ring;
        long[] oldKey = ringKey;
        allocate(radius);
        for (int i = 0; i < old.length; i++) {
            if (old[i] == null) continue;
            int cx = (int) oldKey[i], cz = (int) (oldKey[i] >> 32);
            if (Math.abs(cx - sentCenterX) > ringRadius || Math.abs(cz - sentCenterZ) > ringRadius) continue;
            int idx = slot(cx, cz);
            if (ring[idx] == null) chunkCount++;
            ring[idx] = old[i];
            ringKey[idx] = oldKey[i];
        }
    }

    /** SetChunkCacheCenter was sent. */
    public void sentCenter(int cx, int cz) {
        sentCenterX = cx;
        sentCenterZ = cz;
    }

    /** The client answered after SetChunkCacheCenter (or we start watching a player who is already in the world). */
    public void clientCenter(int cx, int cz) {
        centerX = cx;
        centerZ = cz;
        cacheValid = false;
    }

    /** The column as the client can read it now, or null. */
    private Section[] column(int cx, int cz) {
        long key = chunkKey(cx, cz);
        if (cacheValid && key == cacheKey) return cacheCol;
        Section[] col = null;
        if (Math.abs(cx - centerX) <= ringRadius && Math.abs(cz - centerZ) <= ringRadius) {
            int idx = slot(cx, cz);
            if (ringKey[idx] == key) col = ring[idx];
        }
        if (col != null && !swaps.isEmpty()) {
            Swap s = swaps.get(key);
            if (s != null) col = s.old;
        }
        cacheKey = key;
        cacheCol = col;
        cacheValid = true;
        return col;
    }

    /**
     * Forgets every client prediction (the client entered a new level). Server changes in flight were sorted out
     * by {@link #newLevel} when the level was sent.
     */
    public void reset() {
        predicted.clear();
        predictedSeq.clear();
        clientPredicted.clear();
        clientPlaced.clear();
        clientNear.clear();
        clientNearPending.clear();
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

    /** A chunk packet was sent: the client drops it when it is outside its view range, else it takes its slot. */
    public void putColumn(int cx, int cz, Section[] sections) {
        if (Math.abs(cx - sentCenterX) > ringRadius || Math.abs(cz - sentCenterZ) > ringRadius) return;
        int idx = slot(cx, cz);
        if (ring[idx] == null) chunkCount++;
        ring[idx] = sections;
        ringKey[idx] = chunkKey(cx, cz);
        cacheValid = false;
    }

    /** Columns sent again while the client still has the earlier copy (what it has, until it answers). */
    private final java.util.HashMap<Long, Swap> swaps = new java.util.HashMap<>();
    private int swapGen;

    private static final class Swap {
        final Section[] old;
        int gen;

        Swap(Section[] old, int gen) {
            this.old = old;
            this.gen = gen;
        }
    }

    /**
     * A chunk packet was sent. For a column the client already has (a chunk sent again, e.g. when the
     * underground is shown or hidden), the client keeps its copy until it reads the packet: the replica keeps
     * it too. Returns a token for {@link #swapped} once the client has answered a ping sent after it, or 0
     * when the column was new (taken at once, as before).
     */
    public int resendColumn(int cx, int cz, Section[] sections) {
        Section[] cur = forgetToken(cx, cz);
        putColumn(cx, cz, sections);
        if (cur == null) return 0;
        int g = ++swapGen;
        if (g == 0) g = ++swapGen;
        long key = chunkKey(cx, cz);
        Swap s = swaps.get(key);
        if (s == null) swaps.put(key, new Swap(cur, g));
        else s.gen = g; // sent again before the client had the last one: it still has the oldest
        cacheValid = false;
        return g;
    }

    /** The client has the column sent with token {@code gen} (or a later one already answered). */
    public void swapped(int cx, int cz, int gen) {
        long key = chunkKey(cx, cz);
        Swap s = swaps.get(key);
        if (s != null && s.gen == gen) {
            swaps.remove(key);
            cacheValid = false;
        }
    }

    /** A column sent again that the client may not have yet, in the block area given: its ground is unsure. */
    public boolean swapPendingNear(double minX, double minZ, double maxX, double maxZ) {
        if (swaps.isEmpty()) return false;
        for (int cx = (int) Math.floor(minX) >> 4; cx <= (int) Math.floor(maxX) >> 4; cx++) {
            for (int cz = (int) Math.floor(minZ) >> 4; cz <= (int) Math.floor(maxZ) >> 4; cz++) {
                if (swaps.containsKey(chunkKey(cx, cz))) return true;
            }
        }
        return false;
    }

    /**
     * A forget-chunk packet was sent. The client only drops the chunk when it is within its view range at that
     * moment and still the one in its slot: returns what it will drop (null: nothing), to hand to
     * {@link #dropColumn} once the client has answered.
     */
    public Section[] forgetToken(int cx, int cz) {
        if (Math.abs(cx - sentCenterX) > ringRadius || Math.abs(cz - sentCenterZ) > ringRadius) return null;
        int idx = slot(cx, cz);
        return ringKey[idx] == chunkKey(cx, cz) ? ring[idx] : null;
    }

    /** The client handled the forget-chunk packet; a chunk that was sent again since then stays. */
    public void dropColumn(int cx, int cz, Section[] token) {
        if (token == null) return;
        int idx = slot(cx, cz);
        if (ring[idx] != token) return;
        swaps.remove(chunkKey(cx, cz));
        ring[idx] = null;
        chunkCount--;
        cacheValid = false;
    }

    public boolean isLoaded(int blockX, int blockZ) {
        return column(blockX >> 4, blockZ >> 4) != null;
    }

    public int loadedChunks() { return chunkCount; }

    /**
     * About how much memory this copy takes besides its sections, which go into {@code seen} (by identity, so a
     * section several players share is counted once over all of them). For /rac perf, from any thread.
     */
    public long memoryBytes(java.util.Set<Section> seen) {
        Section[][] r = ring;
        long bytes = 64L + r.length * 4L + ringKey.length * 8L + (pending.size() + predicted.size()) * 16L;
        for (Section[] col : r) {
            if (col == null) continue;
            bytes += 16 + col.length * 4L;
            for (Section s : col) if (s != null) seen.add(s);
        }
        return bytes;
    }

    /** Confirmed state (what the client definitely has). */
    public int confirmed(int x, int y, int z) {
        Section[] col = column(x >> 4, z >> 4);
        if (col == null) return UNLOADED;
        int si = (y >> 4) - minSectionY;
        if (si < 0 || si >= col.length) return airId;
        Section s = col[si];
        return s == null ? airId : s.get(x & 15, y & 15, z & 15);
    }

    public void setConfirmed(int x, int y, int z, int state) {
        Section[] col = column(x >> 4, z >> 4);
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
        // answered within the tick of the click itself: nothing is left to mark once that tick is over
        if (!clientNearPending.isEmpty()) clientNearPending.values().removeIf(seq -> seq <= sequence);
        if (clientPredicted.isEmpty()) return;
        clientPredicted.values().removeIf(seq -> seq <= sequence);
        if (!clientPlaced.isEmpty()) clientPlaced.values().removeIf(seq -> seq <= sequence);
    }

    /**
     * The client changed the block at this position itself: its neighbours may have changed with it. The client
     * picks its crosshair target before it clicks, so the click that made the change (and any other click of
     * the same tick) still saw the world without it: the marks apply once {@link #commitOwnChanges()} ran.
     */
    public void clientChangedAround(int x, int y, int z, int sequence) {
        clientNearPending.put(posKey(x + 1, y, z), sequence);
        clientNearPending.put(posKey(x - 1, y, z), sequence);
        clientNearPending.put(posKey(x, y, z + 1), sequence);
        clientNearPending.put(posKey(x, y, z - 1), sequence);
        for (int dy = -2; dy <= 2; dy++) if (dy != 0) clientNearPending.put(posKey(x, y + dy, z), sequence);
    }

    /** Start of the next client tick: the changes of the last one are now part of what the client sees. */
    public void commitOwnChanges() {
        if (clientNearPending.isEmpty()) return;
        clientNear.putAll(clientNearPending);
        clientNearPending.clear();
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

    /**
     * The client placed a block here itself and collides with it from that moment. Until the server's
     * acknowledgement for {@code sequence} reaches it, the optimistic view has the block.
     */
    public void predictPlace(int x, int y, int z, int state, int sequence) {
        long k = posKey(x, y, z);
        predicted.put(k, state);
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
        for (Section[] col : ring) {
            if (col == null) continue;
            for (Section s : col) if (s != null) total += s.memoryBytes();
        }
        return total;
    }
}
