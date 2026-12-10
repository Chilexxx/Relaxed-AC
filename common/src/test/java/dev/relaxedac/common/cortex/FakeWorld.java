package dev.relaxedac.common.cortex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

/**
 * Deterministic synthetic deepslate world for tests: stone everywhere, ore veins (random-walk blobs) and
 * small cave pockets in the y band [-64, -45], generated lazily per chunk. Ore placement is horizontally
 * stationary, like vanilla, which is what the x-ray permutation test relies on.
 */
final class FakeWorld implements BlockProbe {
    static final int BAND_MIN = -63, BAND_MAX = -50;

    private final long seed;
    private final HashMap<Long, Integer> blocks = new HashMap<>();
    private final HashSet<Long> generated = new HashSet<>();
    private final HashSet<Long> ready = new HashSet<>();
    private final HashMap<Long, List<long[]>> oresByChunk = new HashMap<>();

    /** Vein starts per chunk (16x16 column) inside the band, by class. */
    double diamond = 1.6, iron = 4, redstone = 3, coal = 2, gold = 1, lapis = 0.7, caves = 0.35;

    FakeWorld(long seed) {
        this.seed = seed;
    }

    static long key(int x, int y, int z) {
        return LongHashSet.pack(x, y, z);
    }

    @Override
    public int classify(int x, int y, int z) {
        long ck = chunkKey(x >> 4, z >> 4);
        if (!ready.contains(ck)) ensure(x >> 4, z >> 4);
        if (y < -64) return BlockClass.OTHER; // bedrock
        Integer c = blocks.get(key(x, y, z));
        return c == null ? BlockClass.STONE : c;
    }

    void setAir(int x, int y, int z) {
        classify(x, y, z);
        blocks.put(key(x, y, z), BlockClass.AIR);
    }

    private static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
    }

    private void ensure(int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) generate(cx + dx, cz + dz);
        ready.add(chunkKey(cx, cz));
    }

    private void generate(int cx, int cz) {
        long ck = chunkKey(cx, cz);
        if (!generated.add(ck)) return;
        Random r = new Random(seed ^ (cx * 341873128712L) ^ (cz * 132897987541L));
        List<long[]> list = new ArrayList<>();
        oresByChunk.put(ck, list);
        int n = poisson(r, caves);
        for (int i = 0; i < n; i++) {
            int x0 = (cx << 4) + r.nextInt(16), z0 = (cz << 4) + r.nextInt(16);
            int y0 = BAND_MIN + 1 + r.nextInt(BAND_MAX - BAND_MIN - 1);
            double rad = 1.5 + r.nextDouble() * 2;
            int ri = (int) Math.ceil(rad);
            for (int x = -ri; x <= ri; x++) for (int y = -ri; y <= ri; y++) for (int z = -ri; z <= ri; z++) {
                if (x * x + y * y + z * z <= rad * rad) blocks.putIfAbsent(key(x0 + x, y0 + y, z0 + z), BlockClass.CAVE_AIR);
            }
        }
        veins(r, cx, cz, BlockClass.DIAMOND, diamond, 2, 8, list);
        veins(r, cx, cz, BlockClass.IRON, iron, 3, 9, list);
        veins(r, cx, cz, BlockClass.REDSTONE, redstone, 3, 8, list);
        veins(r, cx, cz, BlockClass.COAL, coal, 3, 10, list);
        veins(r, cx, cz, BlockClass.GOLD, gold, 2, 7, list);
        veins(r, cx, cz, BlockClass.LAPIS, lapis, 2, 6, list);
    }

    private void veins(Random r, int cx, int cz, int cls, double lambda, int minSize, int maxSize, List<long[]> list) {
        int n = poisson(r, lambda);
        for (int i = 0; i < n; i++) {
            int x = (cx << 4) + r.nextInt(16), z = (cz << 4) + r.nextInt(16);
            int y = BAND_MIN + r.nextInt(BAND_MAX - BAND_MIN + 1);
            int size = minSize + r.nextInt(maxSize - minSize + 1);
            for (int k = 0; k < size; k++) {
                if (blocks.putIfAbsent(key(x, y, z), cls) == null) list.add(new long[]{x, y, z, cls});
                int f = r.nextInt(6);
                x += BlockClass.DX[f];
                y += BlockClass.DY[f];
                z += BlockClass.DZ[f];
            }
        }
    }

    private static int poisson(Random r, double lambda) {
        double l = Math.exp(-lambda), p = 1;
        int k = 0;
        do {
            k++;
            p *= r.nextDouble();
        } while (p > l);
        return k - 1;
    }

    /** Ore blocks of a class still in place within a horizontal radius (for the x-ray cheater). */
    List<int[]> oresNear(int x, int z, int radius, int cls) {
        List<int[]> out = new ArrayList<>();
        for (int cx = (x - radius) >> 4; cx <= (x + radius) >> 4; cx++) {
            for (int cz = (z - radius) >> 4; cz <= (z + radius) >> 4; cz++) {
                ensure(cx, cz);
                for (long[] o : oresByChunk.get(chunkKey(cx, cz))) {
                    if (o[3] != cls) continue;
                    int ox = (int) o[0], oy = (int) o[1], oz = (int) o[2];
                    if (Math.abs(ox - x) > radius || Math.abs(oz - z) > radius) continue;
                    if (classify(ox, oy, oz) != cls) continue;
                    out.add(new int[]{ox, oy, oz});
                }
            }
        }
        return out;
    }

    boolean exposed(int x, int y, int z) {
        for (int f = 0; f < 6; f++) {
            if (BlockClass.isOpen(classify(x + BlockClass.DX[f], y + BlockClass.DY[f], z + BlockClass.DZ[f]))) return true;
        }
        return false;
    }
}
