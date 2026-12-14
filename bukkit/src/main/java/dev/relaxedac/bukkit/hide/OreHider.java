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
 * opened, a neighbouring chunk with a cave arrives), the real ore is sent. Ores on cave walls are sent as stone too
 * ({@code hiding.ores.cave-walls}) until the player could see them: within 8 blocks, or in sight within 48 (a
 * clear line from its eyes to an open face of the ore). What the client gets per chunk is kept per player: the real
 * state of each hidden ore, and which blocks on the four edges are open.
 */
public final class OreHider {
    /** For each block state id: the state to send in its place when hidden, or -1 when it is no ore. */
    private static volatile int[] replace;
    private static int globalBits;
    /** Ores on cave walls hidden too, until in sight (hiding.ores.cave-walls). */
    static volatile boolean caveWalls = true;
    /** Always shown this close; seen up to this far. */
    static final double NEAR = 8, SIGHT = 48;
    /** Sight lines per player and pass (the nearest ores first): a cave full of ores takes a few passes. */
    private static final int RAYS_PER_PASS = 160;

    /** What one player's client has of one chunk. */
    public static final class Sent {
        final int minY, height;
        /** Hidden ores: local index ((y - minY) << 8 | z << 4 | x) to the real state id. */
        final Int2IntOpenHashMap hidden = new Int2IntOpenHashMap();
        /** Hidden ores on cave walls (an open block next to them): shown once the player sees them. */
        final Int2IntOpenHashMap exposed = new Int2IntOpenHashMap();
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
        var mv = rp.movement();
        double px = mv.lastX, py = mv.lastY + 1.62, pz = mv.lastZ;
        boolean walls = caveWalls;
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
                boolean exp = exposed(secs, open, x, ly, z, height, west, east, north, south);
                if (exp) {
                    if (!walls) continue;
                    double dx = cx * 16 + x + 0.5 - px, dy = minY + ly + 0.5 - py, dz = cz * 16 + z + 0.5 - pz;
                    if (dx * dx + dy * dy + dz * dz <= NEAR * NEAR) continue; // right there: the real ore at once
                }
                if (changed[si] == null) {
                    changed[si] = new int[4096];
                    for (int k = 0; k < 4096; k++) changed[si][k] = sec.get(k & 15, k >> 8, (k >> 4) & 15);
                }
                changed[si][i] = rep[id];
                (exp ? s.exposed : s.hidden).put(ly << 8 | z << 4 | x, id);
            }
        }
        rp.oreChunks.put(ReplicaWorld.chunkKey(cx, cz), s);
        // neighbours whose edge ores face an open block of this chunk
        uncover(rp, west, s.edge[0], 15, true, cx - 1, cz, reveal);
        uncover(rp, east, s.edge[1], 0, true, cx + 1, cz, reveal);
        uncover(rp, north, s.edge[2], 15, false, cx, cz - 1, reveal);
        uncover(rp, south, s.edge[3], 0, false, cx, cz + 1, reveal);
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
    private static void uncover(RacPlayer rp, Sent n, BitSet edge, int at, boolean alongX, int cx, int cz, List<Packet<?>> reveal) {
        if (n == null || edge.isEmpty()) return;
        synchronized (n) {
            var it = n.hidden.int2IntEntrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                int k = e.getIntKey(), x = k & 15, z = (k >> 4) & 15, ly = k >> 8;
                if ((alongX ? x : z) != at || !edge.get(ly * 16 + (alongX ? z : x))) continue;
                int wx = cx * 16 + x, wy = n.minY + ly, wz = cz * 16 + z;
                if (far(rp, wx, wy, wz)) n.exposed.put(k, e.getIntValue()); // now on a cave wall: shown once seen
                else reveal.add(new ClientboundBlockUpdatePacket(new BlockPos(wx, wy, wz), Block.stateById(e.getIntValue())));
                it.remove();
            }
        }
    }

    /** Whether an uncovered ore at x y z waits for the player to see it (cave walls hidden, the player not right there). */
    private static boolean far(RacPlayer rp, int x, int y, int z) {
        if (!caveWalls) return false;
        var mv = rp.movement();
        double dx = x + 0.5 - mv.lastX, dy = y + 0.5 - (mv.lastY + 1.62), dz = z + 0.5 - mv.lastZ;
        return dx * dx + dy * dy + dz * dz > NEAR * NEAR;
    }

    /**
     * The hidden cave-wall ores the player now sees (or stands next to), as block updates with the real ore. Runs on
     * the player's network thread (its copy of the world is written there); the nearest ores first, a limited number
     * of sight lines per call. {@code ex ey ez}: its eyes.
     */
    public static List<Packet<?>> sightPass(RacPlayer rp, double ex, double ey, double ez) {
        List<Packet<?>> out = new java.util.ArrayList<>(0);
        if (!caveWalls || rp.oreChunks.isEmpty()) return out;
        ReplicaWorld w = rp.replica();
        boolean[] open = Concealer.openBlocks();
        int pcx = (int) Math.floor(ex) >> 4, pcz = (int) Math.floor(ez) >> 4, r = (int) Math.ceil(SIGHT / 16);
        List<long[]> cand = new java.util.ArrayList<>();
        for (int cx = pcx - r; cx <= pcx + r; cx++) {
            for (int cz = pcz - r; cz <= pcz + r; cz++) {
                long ck = ReplicaWorld.chunkKey(cx, cz);
                Sent s = rp.oreChunks.get(ck);
                if (s == null) continue;
                synchronized (s) {
                    if (s.exposed.isEmpty()) continue;
                    for (var e : s.exposed.int2IntEntrySet()) {
                        int k = e.getIntKey();
                        double dx = cx * 16 + (k & 15) + 0.5 - ex, dy = s.minY + (k >> 8) + 0.5 - ey, dz = cz * 16 + ((k >> 4) & 15) + 0.5 - ez;
                        double d2 = dx * dx + dy * dy + dz * dz;
                        if (d2 <= SIGHT * SIGHT) cand.add(new long[]{(long) d2, ck, k, cx, cz});
                    }
                }
            }
        }
        // standing still, nothing changed and every waiting ore already looked at: nothing new can be in sight
        double mx = ex - rp.oreEyeX, my = ey - rp.oreEyeY, mz = ez - rp.oreEyeZ;
        boolean still = mx * mx + my * my + mz * mz < 0.0625 && cand.size() == rp.oreWaiting
                && rp.oreChanges == rp.oreChangesSeen && rp.oreAllChecked;
        rp.oreEyeX = ex;
        rp.oreEyeY = ey;
        rp.oreEyeZ = ez;
        rp.oreWaiting = cand.size();
        rp.oreChangesSeen = rp.oreChanges;
        if (cand.isEmpty() || still) return out;
        cand.sort(java.util.Comparator.comparingLong(c -> c[0]));
        int rays = 0;
        for (long[] c : cand) {
            Sent s = rp.oreChunks.get(c[1]);
            if (s == null) continue;
            int k = (int) c[2], x = (int) c[3] * 16 + (k & 15), y = s.minY + (k >> 8), z = (int) c[4] * 16 + ((k >> 4) & 15);
            boolean show = c[0] <= NEAR * NEAR;
            if (!show) {
                if (rays >= RAYS_PER_PASS) break;
                rays++;
                show = seen(w, open, ex, ey, ez, x, y, z);
            }
            if (!show) continue;
            int real;
            synchronized (s) {
                if (!s.exposed.containsKey(k)) continue;
                real = s.exposed.remove(k);
            }
            out.add(new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), Block.stateById(real)));
        }
        rp.oreAllChecked = rays < RAYS_PER_PASS;
        return out;
    }

    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /** Whether the eye sees block x y z: a clear line to the middle of one of its open faces that faces the eye. */
    private static boolean seen(ReplicaWorld w, boolean[] open, double ex, double ey, double ez, int x, int y, int z) {
        for (int[] f : FACES) {
            if (!openAt(w, open, x + f[0], y + f[1], z + f[2])) continue;
            double fx = x + 0.5 + f[0] * 0.5, fy = y + 0.5 + f[1] * 0.5, fz = z + 0.5 + f[2] * 0.5;
            if ((ex - fx) * f[0] + (ey - fy) * f[1] + (ez - fz) * f[2] <= 0) continue; // its back
            if (clear(w, open, ex, ey, ez, fx + f[0] * 0.01, fy + f[1] * 0.01, fz + f[2] * 0.01)) return true;
        }
        return false;
    }

    /** A line from a to b crosses only blocks the eye sees through (the block a starts in is not counted). */
    private static boolean clear(ReplicaWorld w, boolean[] open, double ax, double ay, double az, double bx, double by, double bz) {
        int x = (int) Math.floor(ax), y = (int) Math.floor(ay), z = (int) Math.floor(az);
        int tx = (int) Math.floor(bx), ty = (int) Math.floor(by), tz = (int) Math.floor(bz);
        double dx = bx - ax, dy = by - ay, dz = bz - az;
        int sx = dx > 0 ? 1 : -1, sy = dy > 0 ? 1 : -1, sz = dz > 0 ? 1 : -1;
        double inf = Double.POSITIVE_INFINITY;
        double ddx = dx == 0 ? inf : 1 / Math.abs(dx), ddy = dy == 0 ? inf : 1 / Math.abs(dy), ddz = dz == 0 ? inf : 1 / Math.abs(dz);
        double mx = dx == 0 ? inf : (sx > 0 ? x + 1 - ax : ax - x) * ddx;
        double my = dy == 0 ? inf : (sy > 0 ? y + 1 - ay : ay - y) * ddy;
        double mz = dz == 0 ? inf : (sz > 0 ? z + 1 - az : az - z) * ddz;
        for (int i = 0; i < 256; i++) {
            if (x == tx && y == ty && z == tz) return true;
            if (mx < my && mx < mz) {
                x += sx;
                mx += ddx;
            } else if (my < mz) {
                y += sy;
                my += ddy;
            } else {
                z += sz;
                mz += ddz;
            }
            if (x == tx && y == ty && z == tz) return true;
            if (!openAt(w, open, x, y, z)) return false;
        }
        return false;
    }

    private static boolean openAt(ReplicaWorld w, boolean[] open, int x, int y, int z) {
        int id = w.confirmed(x, y, z);
        return id >= 0 && id < open.length && open[id];
    }

    /** The client gets {@code state} at {@code x y z}: hidden ores next to it are sent once it is open. */
    static void changed(RacPlayer rp, int x, int y, int z, BlockState state, List<Packet<?>> reveal) {
        rp.oreChanges++; // a sight line may have opened
        Sent s = rp.oreChunks.get(ReplicaWorld.chunkKey(x >> 4, z >> 4));
        if (s == null) return;
        int ly = y - s.minY, lx = x & 15, lz = z & 15;
        if (ly < 0 || ly >= s.height) return;
        boolean[] open = Concealer.openBlocks();
        int id = Block.getId(state);
        boolean o = id < 0 || id >= open.length || open[id];
        synchronized (s) {
            s.hidden.remove(ly << 8 | lz << 4 | lx); // the server's own update shows what is really there
            s.exposed.remove(ly << 8 | lz << 4 | lx);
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
            if (far(rp, x, y, z)) { // opened from further away (an explosion, a piston): shown once seen
                s.exposed.put(k, real);
                return;
            }
        }
        reveal.add(new ClientboundBlockUpdatePacket(new BlockPos(x, y, z), Block.stateById(real)));
    }
}
