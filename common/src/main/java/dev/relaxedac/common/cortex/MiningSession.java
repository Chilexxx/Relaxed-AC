package dev.relaxedac.common.cortex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * One contiguous mining session of a player, recorded break by break.
 *
 * <p>Key definitions (see CORTEX.md for the reasoning):
 * <ul>
 *   <li><b>Blind path P'</b> — breaks of natural STONE-class blocks that were not "reactive", i.e. not within
 *   {@link CortexConfig#xrayMaskRadius} of an ore the player had already seen. Ore breaks and breaks of other
 *   blocks are never in P'. Only P' is replayed at alternative locations.</li>
 *   <li><b>Shell S'</b> — face neighbours of P' that are not themselves in P'.</li>
 *   <li><b>Blind exposure</b> — an ore first observed as a face neighbour of a P' break while it touched no
 *   air/fluid (no {@link BlockClass#EXPOSED} flag). Ores seen through caves are never evidence.</li>
 *   <li><b>Score</b> — Σ weight(class) over distinct veins (same class, 26-connected) of blind exposures.</li>
 * </ul>
 */
final class MiningSession {
    final int index;
    final String world;
    final Dimension dimension;
    final long startNanos;
    long lastNanos;
    int lastX, lastY, lastZ;

    private final LongHashSet mined = new LongHashSet(512);
    private final Map<Long, Integer> firstObs = new HashMap<>();
    private long[] path = new long[256];
    private long[] pathNanos = new long[256];
    int pathLen;
    private final List<OreObs> ores = new ArrayList<>();
    private long[] knownOres = new long[64];
    private int knownOreCount;
    private long[] minedList = new long[256];
    private int minedCount;

    int minedCount() { return minedCount; }

    int breaks, oreBreaks, maskedBreaks, otherBreaks, visibleValuableBlocks;

    record OreObs(int x, int y, int z, int cls, boolean blind, int pathIndex, long nanos) {
    }

    /** Statistics of the real session, carried by its plan to evaluation. */
    record Summary(int index, Dimension dimension, int y, double actualScore, int valuableVeins, String classes,
                   int pathBlocks, int shellBlocks, double openFraction, int breaks, int oreBreaks,
                   int maskedBreaks, int visibleValuableBlocks, double durationSeconds,
                   double timeToFirstValuable, double beeline, int beelineEvents, double regularity,
                   double valueVeins, Map<String, Integer> veins, int upDigs, int turnTo) {
    }

    MiningSession(int index, String world, Dimension dimension, long startNanos) {
        this.index = index;
        this.world = world;
        this.dimension = dimension;
        this.startNanos = startNanos;
        this.lastNanos = startNanos;
    }

    boolean shouldSplit(BlockBreak b, CortexConfig cfg) {
        if (!world.equals(b.world())) return true;
        if (b.nanoTime() - lastNanos > cfg.xraySessionGapMillis * 1_000_000L) return true;
        int d = Math.max(Math.abs(b.x() - lastX), Math.max(Math.abs(b.y() - lastY), Math.abs(b.z() - lastZ)));
        return d > cfg.xraySessionMaxJump;
    }

    void record(BlockBreak b, CortexConfig cfg) {
        long p = LongHashSet.pack(b.x(), b.y(), b.z());
        breaks++;
        lastNanos = b.nanoTime();
        lastX = b.x();
        lastY = b.y();
        lastZ = b.z();
        if (mined.contains(p)) return; // a block placed and broken again
        int cls = BlockClass.base(b.blockClass());
        boolean ore = BlockClass.isOre(cls);
        boolean masked = ore || cls != BlockClass.STONE || nearKnownOre(b.x(), b.y(), b.z(), cfg.xrayMaskRadius);
        mined.add(p);
        if (minedCount == minedList.length) minedList = Arrays.copyOf(minedList, minedCount * 2);
        minedList[minedCount++] = p;
        if (ore) {
            oreBreaks++;
            addKnownOre(p);
        } else if (cls != BlockClass.STONE) {
            otherBreaks++;
        } else if (masked) {
            maskedBreaks++;
        }
        int pathIndex = masked ? -1 : pathLen;
        int[] faces = b.faces();
        for (int f = 0; f < 6; f++) {
            int qx = b.x() + BlockClass.DX[f], qy = b.y() + BlockClass.DY[f], qz = b.z() + BlockClass.DZ[f];
            long q = LongHashSet.pack(qx, qy, qz);
            if (mined.contains(q) || firstObs.containsKey(q)) continue;
            int code = faces[f] & 0xFF;
            firstObs.put(q, code);
            if (BlockClass.isOre(code)) {
                boolean blind = !masked && !BlockClass.isExposed(code);
                ores.add(new OreObs(qx, qy, qz, BlockClass.base(code), blind, pathIndex, b.nanoTime()));
                if (BlockClass.isExposed(code) && cfg.weight(code) >= cfg.xrayValuableWeight) visibleValuableBlocks++;
                addKnownOre(q);
            }
        }
        if (!masked) {
            if (pathLen == path.length) {
                path = Arrays.copyOf(path, pathLen * 2);
                pathNanos = Arrays.copyOf(pathNanos, pathLen * 2);
            }
            path[pathLen] = p;
            pathNanos[pathLen] = b.nanoTime();
            pathLen++;
        }
    }

    private void addKnownOre(long p) {
        if (knownOreCount == knownOres.length) knownOres = Arrays.copyOf(knownOres, knownOreCount * 2);
        knownOres[knownOreCount++] = p;
    }

    private boolean nearKnownOre(int x, int y, int z, int r) {
        for (int i = knownOreCount - 1; i >= 0; i--) {
            long o = knownOres[i];
            if (Math.abs(LongHashSet.unpackX(o) - x) <= r && Math.abs(LongHashSet.unpackY(o) - y) <= r
                    && Math.abs(LongHashSet.unpackZ(o) - z) <= r) {
                return true;
            }
        }
        return false;
    }

    /** Why the last {@link #buildPlan} returned no plan. */
    String skipReason;

    private XrayTrialPlan skip(String why) {
        skipReason = why;
        return null;
    }

    /** Builds the probe plan for this session, or null if the session is not eligible for testing. */
    XrayTrialPlan buildPlan(PlayerCortex owner, CortexConfig cfg, long seed) {
        if (dimension == Dimension.END) return skip("the End is not tested");
        if (this.pathLen < cfg.xrayMinPathBlocks) {
            return skip("dig too short: " + this.pathLen + " blind blocks, needs " + cfg.xrayMinPathBlocks);
        }
        // Only the deepest layers of the dig are tested: the way down from the surface says nothing about
        // x-ray, and moved sideways it lands in hills, valleys, lakes and caves, which voids nearly every
        // alternative. The layers are chosen by height alone, never by where ores were found.
        int lowest = Integer.MAX_VALUE;
        for (int i = 0; i < this.pathLen; i++) lowest = Math.min(lowest, LongHashSet.unpackY(this.path[i]));
        int cut = cfg.xrayPathBand > 0 ? lowest + cfg.xrayPathBand - 1 : Integer.MAX_VALUE;
        int[] remap = new int[this.pathLen];
        long[] path = new long[this.pathLen];
        int pathLen = 0;
        for (int i = 0; i < this.pathLen; i++) {
            if (LongHashSet.unpackY(this.path[i]) <= cut) {
                remap[i] = pathLen;
                path[pathLen++] = this.path[i];
            } else {
                remap[i] = -1;
            }
        }
        if (pathLen < cfg.xrayMinPathBlocks) {
            return skip("dig too short in its lowest " + cfg.xrayPathBand + " layers: " + pathLen + " of "
                    + this.pathLen + " blind blocks, needs " + cfg.xrayMinPathBlocks);
        }
        LongHashSet pathSet = new LongHashSet(pathLen);
        for (int i = 0; i < pathLen; i++) pathSet.add(path[i]);
        LongHashSet shellSet = new LongHashSet(pathLen * 4);
        long[] shell = new long[pathLen * 6];
        int shellLen = 0;
        for (int i = 0; i < pathLen; i++) {
            int x = LongHashSet.unpackX(path[i]), y = LongHashSet.unpackY(path[i]), z = LongHashSet.unpackZ(path[i]);
            for (int f = 0; f < 6; f++) {
                long q = LongHashSet.pack(x + BlockClass.DX[f], y + BlockClass.DY[f], z + BlockClass.DZ[f]);
                if (!pathSet.contains(q) && shellSet.add(q)) shell[shellLen++] = q;
            }
        }
        int footprint = pathLen + shellLen;
        int open = 0;
        for (int i = 0; i < shellLen; i++) {
            Integer c = firstObs.get(shell[i]);
            if (c != null && BlockClass.isOpen(c)) open++;
        }
        double openFraction = shellLen == 0 ? 0 : (double) open / shellLen;

        // ---- real score: distinct veins among blind exposures
        List<OreObs> blind = new ArrayList<>();
        for (OreObs o : ores) {
            if (o.blind() && cfg.weight(o.cls()) > 0 && o.pathIndex() >= 0 && o.pathIndex() < remap.length
                    && remap[o.pathIndex()] >= 0) blind.add(o);
        }
        int[] xs = new int[blind.size()], ys = new int[blind.size()], zs = new int[blind.size()], cs = new int[blind.size()];
        for (int i = 0; i < blind.size(); i++) {
            OreObs o = blind.get(i);
            xs[i] = o.x();
            ys[i] = o.y();
            zs[i] = o.z();
            cs[i] = o.cls();
        }
        int[] comp = components(blind.size(), xs, ys, zs, cs);
        double score = 0;
        double valueVeins = 0;
        int valuable = 0;
        Map<String, Integer> classes = new TreeMap<>();
        double firstValuable = Double.NaN;
        boolean[] seen = new boolean[blind.size()];
        List<OreObs> veinFirst = new ArrayList<>();
        for (int i = 0; i < blind.size(); i++) {
            int root = comp[i];
            if (seen[root]) continue;
            seen[root] = true;
            OreObs o = blind.get(i); // first observation of this vein (ores are in time order)
            double w = cfg.weight(o.cls());
            score += w;
            // cheaper ores count toward the "valuable veins" minimum by their worth: an iron-only x-rayer
            // needs 20 iron veins where a diamond x-rayer needs 4 diamond veins
            if (cfg.xrayValuableWeight > 0) valueVeins += Math.min(1, w / cfg.xrayValuableWeight);
            classes.merge(BlockClass.name(o.cls()), 1, Integer::sum);
            if (w >= cfg.xrayValuableWeight) {
                valuable++;
                veinFirst.add(o);
                double t = (o.nanos() - startNanos) / 1e9;
                if (Double.isNaN(firstValuable) || t < firstValuable) firstValuable = t;
            }
        }

        // ---- beeline: did the dig direction turn toward hidden valuable veins before they were visible?
        double beeSum = 0;
        int beeN = 0, turnTo = 0;
        for (OreObs o : veinFirst) {
            int j = remap[o.pathIndex()];
            if (j < 12) continue;
            long s = path[j - 12], m = path[j - 6], e = path[j];
            double[] h1 = dir(s, m), h2 = dir(m, e);
            if (h1 == null || h2 == null) continue;
            if (dot(h1, h2) > Math.cos(Math.toRadians(25))) continue; // no turn
            double[] v = norm(o.x() - LongHashSet.unpackX(m), o.y() - LongHashSet.unpackY(m), o.z() - LongHashSet.unpackZ(m));
            if (v == null) continue;
            double gain = dot(h2, v) - dot(h1, v);
            beeSum += gain;
            beeN++;
            if (gain > 0.5 && dot(h2, v) > 0.8) turnTo++; // turned and now heads straight at it
        }
        double beeline = beeN == 0 ? Double.NaN : beeSum / beeN;

        // ---- dug straight up to a hidden vein: the last path blocks before it climb, the ore is above them
        int upDigs = 0;
        for (OreObs o : veinFirst) {
            int j = remap[o.pathIndex()];
            int rise = 0;
            for (int i = j; i > 0 && i > j - 8; i--) {
                int y1 = LongHashSet.unpackY(path[i]), y0 = LongHashSet.unpackY(path[i - 1]);
                if (y1 > y0) rise++;
                else if (y1 < y0) break;
            }
            if (rise >= 3 && o.y() > LongHashSet.unpackY(path[j])) upDigs++;
        }

        Summary summary = new Summary(index, dimension, LongHashSet.unpackY(path[0]), score, valuable,
                classes.toString(), pathLen, shellLen, openFraction, breaks, oreBreaks, maskedBreaks,
                visibleValuableBlocks, (lastNanos - startNanos) / 1e9, firstValuable, beeline, beeN, regularity(),
                valueVeins, classes, upDigs, turnTo);

        // ---- footprint relative to the anchor (first blind path block)
        int ax = LongHashSet.unpackX(path[0]), ay = LongHashSet.unpackY(path[0]), az = LongHashSet.unpackZ(path[0]);
        int[] fx = new int[footprint], fy = new int[footprint], fz = new int[footprint];
        int minX = 0, maxX = 0, minZ = 0, maxZ = 0;
        for (int i = 0; i < footprint; i++) {
            long q = i < pathLen ? path[i] : shell[i - pathLen];
            fx[i] = LongHashSet.unpackX(q) - ax;
            fy[i] = LongHashSet.unpackY(q) - ay;
            fz[i] = LongHashSet.unpackZ(q) - az;
            minX = Math.min(minX, fx[i]);
            maxX = Math.max(maxX, fx[i]);
            minZ = Math.min(minZ, fz[i]);
            maxZ = Math.max(maxZ, fz[i]);
        }
        // everything the real session touched: all mined blocks (incl. masked/ore breaks) and the shell
        LongHashSet actual = new LongHashSet(footprint + minedCount);
        int bMinX = Integer.MAX_VALUE, bMaxX = Integer.MIN_VALUE, bMinZ = Integer.MAX_VALUE, bMaxZ = Integer.MIN_VALUE;
        for (int i = 0; i < footprint + minedCount; i++) {
            long q = i < pathLen ? path[i] : i < footprint ? shell[i - pathLen] : minedList[i - footprint];
            actual.add(q);
            bMinX = Math.min(bMinX, LongHashSet.unpackX(q) - ax);
            bMaxX = Math.max(bMaxX, LongHashSet.unpackX(q) - ax);
            bMinZ = Math.min(bMinZ, LongHashSet.unpackZ(q) - az);
            bMaxZ = Math.max(bMaxZ, LongHashSet.unpackZ(q) - az);
        }
        int extent = Math.max(bMaxX - bMinX, bMaxZ - bMinZ);
        int minR = cfg.xrayMinRadius;
        int maxR = Math.max(cfg.xrayMaxRadius, extent + minR);
        int target = (int) Math.ceil(cfg.xrayAlternatives * cfg.xrayOversample);
        target = Math.min(target, cfg.xrayMaxPlanPositions / Math.max(1, footprint));
        if (target < cfg.xrayMinAlternatives) return skip("dig too large to compare (" + footprint + " blocks)");

        SplittableRandom rng = new SplittableRandom(seed);
        int[] cdx = new int[target], cdz = new int[target];
        LongHashSet usedOffsets = new LongHashSet(target);
        int cands = 0;
        for (int tries = 0; cands < target && tries < target * 30; tries++) {
            double ang = rng.nextDouble() * 2 * Math.PI;
            double r = Math.sqrt(minR * (double) minR + rng.nextDouble() * (maxR * (double) maxR - minR * (double) minR));
            int dx = (int) Math.round(r * Math.cos(ang)), dz = (int) Math.round(r * Math.sin(ang));
            if (!usedOffsets.add(LongHashSet.pack(dx, 0, dz))) continue;
            boolean boxesMeet = minX + dx <= bMaxX && maxX + dx >= bMinX && minZ + dz <= bMaxZ && maxZ + dz >= bMinZ;
            if (boxesMeet && overlaps(dx, dz, fx, fy, fz, ax, ay, az, actual)) continue;
            cdx[cands] = dx;
            cdz[cands] = dz;
            cands++;
        }
        if (cands < cfg.xrayMinAlternatives) return skip("only " + cands + " places to compare with");
        XrayTrialPlan plan = new XrayTrialPlan(owner, index, world, dimension, ax, ay, az, fx, fy, fz, pathLen,
                Arrays.copyOf(cdx, cands), Arrays.copyOf(cdz, cands), summary);
        plan.pathSlack = (int) Math.floor(pathLen * Math.max(0, cfg.xrayPathTolerance));
        return plan;
    }

    private static boolean overlaps(int dx, int dz, int[] fx, int[] fy, int[] fz, int ax, int ay, int az,
                                    LongHashSet actual) {
        for (int i = 0; i < fx.length; i++) {
            if (actual.contains(LongHashSet.pack(ax + fx[i] + dx, ay + fy[i], az + fz[i]))) return true;
        }
        return false;
    }

    /** Fraction of blind-path blocks lying on axis-aligned straight horizontal runs of &ge; 5 steps. */
    double regularity() {
        if (pathLen < 2) return 0;
        int inRuns = 0;
        int runLen = 0;
        int runDx = 0, runDz = 0;
        int lastX = LongHashSet.unpackX(path[0]), lastZ = LongHashSet.unpackZ(path[0]);
        for (int i = 1; i < pathLen; i++) {
            int x = LongHashSet.unpackX(path[i]), z = LongHashSet.unpackZ(path[i]);
            int dx = x - lastX, dz = z - lastZ;
            if (dx == 0 && dz == 0) continue; // vertical step inside a 1x2 tunnel
            boolean axis = (Math.abs(dx) == 1 && dz == 0) || (dx == 0 && Math.abs(dz) == 1);
            if (axis && dx == runDx && dz == runDz) {
                runLen++;
            } else {
                if (runLen >= 5) inRuns += runLen + 1;
                runLen = axis ? 1 : 0;
                runDx = axis ? dx : 0;
                runDz = axis ? dz : 0;
            }
            lastX = x;
            lastZ = z;
        }
        if (runLen >= 5) inRuns += runLen + 1;
        // a 1x2 tunnel has two path blocks per horizontal step
        return Math.min(1, 2.0 * inRuns / pathLen);
    }

    // ------------------------------------------------------------------ geometry helpers

    private static double[] dir(long a, long b) {
        return norm(LongHashSet.unpackX(b) - LongHashSet.unpackX(a), LongHashSet.unpackY(b) - LongHashSet.unpackY(a),
                LongHashSet.unpackZ(b) - LongHashSet.unpackZ(a));
    }

    private static double[] norm(double x, double y, double z) {
        double l = Math.sqrt(x * x + y * y + z * z);
        return l < 1e-9 ? null : new double[]{x / l, y / l, z / l};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    /** Union-find: component root per element; same class and 26-adjacent ⇒ same vein. */
    static int[] components(int n, int[] xs, int[] ys, int[] zs, int[] cs) {
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (cs[i] == cs[j] && Math.abs(xs[i] - xs[j]) <= 1 && Math.abs(ys[i] - ys[j]) <= 1
                        && Math.abs(zs[i] - zs[j]) <= 1) {
                    int a = find(parent, i), b = find(parent, j);
                    if (a != b) parent[Math.max(a, b)] = Math.min(a, b);
                }
            }
        }
        for (int i = 0; i < n; i++) parent[i] = find(parent, i);
        return parent;
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }
}
