package dev.relaxedac.bukkit.hide;

import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.engine.world.ChunkParser;
import dev.relaxedac.bukkit.engine.world.ReplicaWorld;
import dev.relaxedac.bukkit.engine.world.Section;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.BitSet;
import java.util.List;

/**
 * Anti x-ray of our own, for servers without Paper's: an ore that touches no air, water, glass or any other block
 * the eye sees through is sent as the stone around it. Once a block next to it opens up (mined, exploded, a door
 * opened, a neighbouring chunk with a cave arrives), the real ore is sent. What the client gets per chunk is kept
 * per player: the real state of each hidden ore, and which blocks on the four edges are open.
 */
public final class OreHider {
    /** For each block state id: the state to send in its place when hidden, or -1 when it is no ore. */
    private static volatile int[] replace;
    private static int globalBits;

    /** What one player's client has of one chunk. */
    public static final class Sent {
        final int minY, height;
        /** Hidden ores: local index ((y - minY) << 8 | z << 4 | x) to the real state id. */
        final Int2IntOpenHashMap hidden = new Int2IntOpenHashMap();
        /** Open blocks on the -x, +x, -z, +z edges, bit (y - minY) * 16 + the other coordinate. */
        final BitSet[] edge = {new BitSet(), new BitSet(), new BitSet(), new BitSet()};

        Sent(int minY, int height) {
            this.minY = minY;
            this.height = height;
        }
    }

    private OreHider() {
    }

    private static int[] replace() {
        int[] r = replace;
        if (r == null) {
            int n = Block.BLOCK_STATE_REGISTRY.size();
            r = new int[n];
            int stone = Block.getId(Blocks.STONE.defaultBlockState()), deep = Block.getId(Blocks.DEEPSLATE.defaultBlockState()),
                    nether = Block.getId(Blocks.NETHERRACK.defaultBlockState());
            for (int i = 0; i < n; i++) {
                BlockState st = Block.BLOCK_STATE_REGISTRY.byId(i);
                r[i] = -1;
                if (st == null) continue;
                String path = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
                if (path.equals("ancient_debris") || path.startsWith("nether_")) {
                    if (path.equals("ancient_debris") || path.endsWith("_ore")) r[i] = nether;
                } else if (path.endsWith("_ore")) {
                    r[i] = path.startsWith("deepslate_") ? deep : stone;
                }
            }
            globalBits = 32 - Integer.numberOfLeadingZeros(n - 1);
            replace = r;
        }
        return r;
    }

    /**
     * The section buffer of chunk {@code cx, cz} with its buried ores replaced, or null when nothing changed.
     * Records what was hidden, and adds to {@code reveal} the hidden ores of loaded neighbours this chunk opens up.
     */
    static byte[] hide(RacPlayer rp, int cx, int cz, byte[] buf, int off, int end, int minY, int sectionCount, List<Packet<?>> reveal) {
        int[] rep = replace();
        boolean[] open = Concealer.openBlocks();
        ChunkParser.Layout l = ChunkParser.layout(buf, off, end, sectionCount);
        if (l == null) return null;
        int height = sectionCount << 4;
        Sent s = new Sent(minY, height);
        Sent west = rp.oreChunks.get(ReplicaWorld.chunkKey(cx - 1, cz)), east = rp.oreChunks.get(ReplicaWorld.chunkKey(cx + 1, cz)),
                north = rp.oreChunks.get(ReplicaWorld.chunkKey(cx, cz - 1)), south = rp.oreChunks.get(ReplicaWorld.chunkKey(cx, cz + 1));
        Section[] secs = l.sections();
        int[][] changed = new int[sectionCount][];
        for (int si = 0; si < sectionCount; si++) {
            Section sec = secs[si];
            if (sec == null) continue;
            for (int i = 0; i < 4096; i++) {
                int x = i & 15, z = (i >> 4) & 15, y = i >> 8, ly = si * 16 + y;
                int id = sec.get(x, y, z);
                boolean o = id < 0 || id >= open.length || open[id];
                if (o) {
                    if (x == 0) s.edge[0].set(ly * 16 + z);
                    if (x == 15) s.edge[1].set(ly * 16 + z);
                    if (z == 0) s.edge[2].set(ly * 16 + x);
                    if (z == 15) s.edge[3].set(ly * 16 + x);
                    continue;
                }
                if (id >= rep.length || rep[id] < 0) continue;
                if (exposed(secs, open, x, ly, z, height, west, east, north, south)) continue;
                if (changed[si] == null) {
                    changed[si] = new int[4096];
                    for (int k = 0; k < 4096; k++) changed[si][k] = sec.get(k & 15, k >> 8, (k >> 4) & 15);
                }
                changed[si][i] = rep[id];
                s.hidden.put(ly << 8 | z << 4 | x, id);
            }
        }
        rp.oreChunks.put(ReplicaWorld.chunkKey(cx, cz), s);
        // neighbours whose edge ores face an open block of this chunk
        uncover(west, s.edge[0], 15, true, cx - 1, cz, reveal);
        uncover(east, s.edge[1], 0, true, cx + 1, cz, reveal);
        uncover(north, s.edge[2], 15, false, cx, cz - 1, reveal);
        uncover(south, s.edge[3], 0, false, cx, cz + 1, reveal);
        boolean any = false;
        for (int[] c : changed) any |= c != null;
        if (!any) return null;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(end - off + 1024);
        for (int si = 0; si < sectionCount; si++) {
            if (changed[si] == null) {
                out.write(buf, l.head()[si], l.end()[si] - l.head()[si]);
            } else {
                out.write(buf, l.head()[si], l.blocks()[si] - l.head()[si]); // block and fluid counts stay: ore for stone
                ChunkParser.writeBlocks(out, changed[si], globalBits);
                out.write(buf, l.biomes()[si], l.end()[si] - l.biomes()[si]);
            }
        }
        out.write(buf, l.tail(), end - l.tail());
        return out.toByteArray();
    }

    private static boolean exposed(Section[] secs, boolean[] open, int x, int ly, int z, int height, Sent west, Sent east, Sent north, Sent south) {
        if (isOpen(secs, open, x, ly + 1, z, height) || isOpen(secs, open, x, ly - 1, z, height)) return true;
        if (x > 0 ? isOpen(secs, open, x - 1, ly, z, height) : west != null && west.edge[1].get(ly * 16 + z)) return true;
        if (x < 15 ? isOpen(secs, open, x + 1, ly, z, height) : east != null && east.edge[0].get(ly * 16 + z)) return true;
        if (z > 0 ? isOpen(secs, open, x, ly, z - 1, height) : north != null && north.edge[3].get(ly * 16 + x)) return true;
        return z < 15 ? isOpen(secs, open, x, ly, z + 1, height) : south != null && south.edge[2].get(ly * 16 + x);
    }

    private static boolean isOpen(Section[] secs, boolean[] open, int x, int ly, int z, int height) {
        if (ly < 0) return false; // the bottom of the world
        if (ly >= height) return true;
        Section s = secs[ly >> 4];
        if (s == null) return true;
        int id = s.get(x, ly & 15, z);
        return id < 0 || id >= open.length || open[id];
    }

    /** Hidden ores of {@code n} at local x (alongX) or z {@code at} that now face an open block in {@code edge}. */
    private static void uncover(Sent n, BitSet edge, int at, boolean alongX, int cx, int cz, List<Packet<?>> reveal) {
        if (n == null || edge.isEmpty()) return;
        synchronized (n) {
            var it = n.hidden.int2IntEntrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                int k = e.getIntKey(), x = k & 15, z = (k >> 4) & 15, ly = k >> 8;
                if ((alongX ? x : z) != at || !edge.get(ly * 16 + (alongX ? z : x))) continue;
                reveal.add(new ClientboundBlockUpdatePacket(new BlockPos(cx * 16 + x, n.minY + ly, cz * 16 + z), Block.stateById(e.getIntValue())));
                it.remove();
            }
        }
    }

    /** The client gets {@code state} at {@code x y z}: hidden ores next to it are sent once it is open. */
    static void changed(RacPlayer rp, int x, int y, int z, BlockState state, List<Packet<?>> reveal) {
        Sent s = rp.oreChunks.get(ReplicaWorld.chunkKey(x >> 4, z >> 4));
        if (s == null) return;
        int ly = y - s.minY, lx = x & 15, lz = z & 15;
        if (ly < 0 || ly >= s.height) return;
        boolean[] open = Concealer.openBlocks();
        int id = Block.getId(state);
        boolean o = id < 0 || id >= open.length || open[id];
        synchronized (s) {
            s.hidden.remove(ly << 8 | lz << 4 | lx); // the server's own update shows what is really there
            if (lx == 0) s.edge[0].set(ly * 16 + lz, o);
            if (lx == 15) s.edge[1].set(ly * 16 + lz, o);
            if (lz == 0) s.edge[2].set(ly * 16 + lx, o);
            if (lz == 15) s.edge[3].set(ly * 16 + lx, o);
        }
        if (!o) return;
        reveal(rp, x + 1, y, z, reveal);
        reveal(rp, x - 1, y, z, reveal);
        reveal(rp, x, y + 1, z, reveal);
        reveal(rp, x, y - 1, z, reveal);
        reveal(rp, x, y, z + 1, reveal);
        reveal(rp, x, y, z - 1, reveal);
    }

    private static void reveal(RacPlayer rp, int x, int y, int z, List<Packet<?>> reveal) {
        Sent s = rp.oreChunks.get(ReplicaWorld.chunkKey(x >> 4, z >> 4));
        if (s == null) return;
        int ly = y - s.minY;
        if (ly < 0 || ly >= s.height) return;
        int real;
        synchronized (s) {
            int k = ly << 8 | (z & 15) << 4 | (x & 15);
            if (!s.hidden.containsKey(k)) return;
            real = s.hidden.remove(k);
        }
        reveal.add(new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), Block.stateById(real)));
    }
}
