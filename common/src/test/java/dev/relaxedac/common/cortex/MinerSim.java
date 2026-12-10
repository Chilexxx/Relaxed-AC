package dev.relaxedac.common.cortex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Drives a {@link PlayerCortex} with simulated mining in a {@link FakeWorld}. */
final class MinerSim {
    final FakeWorld world;
    final PlayerCortex cortex;
    final Random rnd;
    long nanos = 1_000_000_000L;
    int diamondsMined, breaks;
    final List<XrayResult> results = new ArrayList<>();

    MinerSim(FakeWorld world, PlayerCortex cortex, long seed) {
        this.world = world;
        this.cortex = cortex;
        this.rnd = new Random(seed);
    }

    /** Breaks one block (if solid) exactly the way the platform would report it. */
    boolean mine(int x, int y, int z) {
        int c = world.classify(x, y, z);
        if (BlockClass.isOpen(c) || c == BlockClass.OTHER || c == BlockClass.UNKNOWN) return false;
        int[] faces = BlockClass.describeFaces(world, x, y, z);
        long start = nanos + 50_000_000L;
        nanos += 250_000_000L + rnd.nextInt(400_000_000);
        world.setAir(x, y, z);
        cortex.onBlockBreak(new BlockBreak(nanos, "world", Dimension.OVERWORLD, x, y, z, c, faces, start, Float.NaN));
        breaks++;
        if (c == BlockClass.DIAMOND) diamondsMined++;
        return true;
    }

    /**
     * A player who sees ore on the walls of the hole they just opened mines it, including digging one
     * stone block to reach diagonally connected parts of the vein (reactive digging).
     *
     * @return classes of the veins mined
     */
    List<Integer> mineVisibleOres(int x, int y, int z, boolean onlyDiamond) {
        List<Integer> mined = new ArrayList<>();
        for (int f = 0; f < 6; f++) {
            int ox = x + BlockClass.DX[f], oy = y + BlockClass.DY[f], oz = z + BlockClass.DZ[f];
            int c = world.classify(ox, oy, oz);
            if (!BlockClass.isOre(c)) continue;
            if (onlyDiamond && c != BlockClass.DIAMOND) continue;
            mineVein(ox, oy, oz, c);
            mined.add(c);
        }
        return mined;
    }

    private void mineVein(int x, int y, int z, int cls) {
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{x, y, z});
        int steps = 0;
        while (!queue.isEmpty() && steps++ < 40) {
            int[] o = queue.poll();
            if (world.classify(o[0], o[1], o[2]) != cls) continue;
            mine(o[0], o[1], o[2]);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dy == 0 && dz == 0) continue;
                int nx = o[0] + dx, ny = o[1] + dy, nz = o[2] + dz;
                if (world.classify(nx, ny, nz) != cls) continue;
                int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                if (manhattan > 1) {
                    // diagonal part of the vein: dig a stone block next to it first (reactive dig)
                    if (dx != 0) mine(o[0] + dx, o[1], o[2]);
                    else if (dy != 0) mine(o[0], o[1] + dy, o[2]);
                }
                queue.add(new int[]{nx, ny, nz});
            }
        }
    }

    /** Evaluates any finished sessions like the platform would (fill on "region thread", evaluate). */
    void drainPlans() {
        XrayTrialPlan plan;
        while ((plan = cortex.pollXrayPlan()) != null) {
            while (!plan.fill(world, 5_000_000L)) {
                // keep filling across "ticks"
            }
            results.add(cortex.evaluateXray(plan));
        }
    }

    void pause(long seconds) {
        nanos += seconds * 1_000_000_000L;
    }

    // ------------------------------------------------------------------ human: branch / strip mining

    /** Digs one 1x2 tunnel step at feet position (x,y,z); a human mines ore they see on the walls. */
    private boolean humanStep(int x, int y, int z, double stopAfterDiamond) {
        boolean diamond = false;
        for (int dy = 1; dy >= 0; dy--) {
            if (mine(x, y + dy, z)) {
                for (int c : mineVisibleOres(x, y + dy, z, false)) if (c == BlockClass.DIAMOND) diamond = true;
            }
        }
        return diamond && rnd.nextDouble() < stopAfterDiamond;
    }

    /**
     * Classic branch mine at y: a main tunnel along +x with 1x2 branches every 4 blocks on both sides.
     * With probability {@code stopAfterDiamond} the player ends the trip right after finding diamonds
     * (optional stopping — a known pitfall for naive tests).
     */
    void humanBranchMine(int sx, int y, int sz, int mainLength, int branchLength, double stopAfterDiamond) {
        for (int i = 0; i < mainLength; i++) {
            int x = sx + i;
            if (humanStep(x, y, sz, stopAfterDiamond)) return;
            if (i % 4 == 2) {
                for (int side = -1; side <= 1; side += 2) {
                    int len = branchLength - 2 + rnd.nextInt(5);
                    for (int j = 1; j <= len; j++) {
                        if (humanStep(x, y, sz + side * j, stopAfterDiamond)) return;
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ x-ray cheater

    /**
     * Tunnels toward the nearest hidden diamond within {@code sight} blocks (what an x-ray client renders),
     * mines it, repeats; explores in a straight line when nothing is in sight.
     */
    void xrayMine(int sx, int sy, int sz, int maxBreaks, int sight) {
        int x = sx, y = sy, z = sz;
        int start = breaks;
        int heading = 0;
        while (breaks - start < maxBreaks) {
            int[] target = null;
            double best = Double.MAX_VALUE;
            for (int[] o : world.oresNear(x, z, sight, BlockClass.DIAMOND)) {
                if (world.exposed(o[0], o[1], o[2])) continue;
                double d = Math.abs(o[0] - x) + Math.abs(o[1] - y) * 2 + Math.abs(o[2] - z);
                if (d < best) {
                    best = d;
                    target = o;
                }
            }
            int guard = 0;
            if (target == null) {
                for (int k = 0; k < 6; k++) {
                    x += heading == 0 ? 1 : heading == 1 ? -1 : 0;
                    z += heading == 2 ? 1 : heading == 3 ? -1 : 0;
                    xrayStep(x, y, z);
                }
                heading = rnd.nextInt(4);
                continue;
            }
            while (world.classify(target[0], target[1], target[2]) == BlockClass.DIAMOND
                    && !world.exposed(target[0], target[1], target[2]) && guard++ < 200) {
                int dx = target[0] - x, dy = target[1] - y, dz = target[2] - z;
                if (dy != 0 && Math.abs(dx) + Math.abs(dz) <= 2 * Math.abs(dy)) {
                    y += Integer.signum(dy);
                } else if (Math.abs(dx) >= Math.abs(dz)) {
                    x += Integer.signum(dx);
                } else {
                    z += Integer.signum(dz);
                }
                xrayStep(x, y, z);
            }
            mineVisibleOres(x, y, z, true);
            mineVisibleOres(x, y + 1, z, true);
        }
    }

    private void xrayStep(int x, int y, int z) {
        for (int dy = 1; dy >= 0; dy--) {
            if (mine(x, y + dy, z)) mineVisibleOres(x, y + dy, z, true);
        }
    }
}
