package dev.relaxedac.common.cortex;

import java.util.UUID;

/**
 * The block positions Cortex needs classified to test one mining session: the session's blind dig path
 * and its shell, translated to a few hundred alternative start locations at the same Y.
 *
 * <p>Lifecycle: {@link PlayerCortex#pollXrayPlan()} (player thread) → {@link #fill(BlockProbe, long)}
 * repeatedly on the thread that owns the blocks (main / region thread) until it returns {@code true} →
 * {@link PlayerCortex#evaluateXray(XrayTrialPlan)} back on the player's thread. Hand the plan between
 * threads through a scheduler/executor (which gives the needed happens-before); never fill and evaluate
 * concurrently. Positions are in candidate-major order; index {@code i} = candidate {@code i / footprint()},
 * footprint element {@code i % footprint()}.
 *
 * <p>Memory: positions are not materialised (offsets + one footprint); class codes take 1 byte each.
 */
public final class XrayTrialPlan {
    final PlayerCortex owner;
    final int session;
    private final String world;
    private final Dimension dimension;
    private final int ax, ay, az;
    private final int[] fx, fy, fz;
    final int pathCount;
    final int[] cdx, cdz;
    final MiningSession.Summary summary;
    final byte[] codes;
    final boolean[] rejected;
    /** Path blocks per alternative that may be something other than natural stone/ore (counted as open). */
    int pathSlack;
    private final int[] badPath;
    private final int[] rejectDy;
    private int biomeRejects, unknownRejects;
    private final int footprint;
    private int cursor;
    private int anchorBiome = Integer.MIN_VALUE, endBiome = Integer.MIN_VALUE;
    boolean evaluated;

    XrayTrialPlan(PlayerCortex owner, int session, String world, Dimension dimension, int ax, int ay, int az,
                  int[] fx, int[] fy, int[] fz, int pathCount, int[] cdx, int[] cdz, MiningSession.Summary summary) {
        this.owner = owner;
        this.session = session;
        this.world = world;
        this.dimension = dimension;
        this.ax = ax;
        this.ay = ay;
        this.az = az;
        this.fx = fx;
        this.fy = fy;
        this.fz = fz;
        this.pathCount = pathCount;
        this.cdx = cdx;
        this.cdz = cdz;
        this.summary = summary;
        this.footprint = fx.length;
        this.codes = new byte[footprint * cdx.length];
        this.rejected = new boolean[cdx.length];
        this.badPath = new int[cdx.length];
        this.rejectDy = new int[cdx.length];
        java.util.Arrays.fill(rejectDy, Integer.MIN_VALUE);
    }

    public UUID player() {
        return owner.id();
    }

    public String world() {
        return world;
    }

    public Dimension dimension() {
        return dimension;
    }

    /** Block x of the real session's first blind block (use it to pick the Folia region to run on). */
    public int anchorX() {
        return ax;
    }

    public int anchorY() {
        return ay;
    }

    public int anchorZ() {
        return az;
    }

    public int size() {
        return codes.length;
    }

    public int footprint() {
        return footprint;
    }

    public int candidates() {
        return cdx.length;
    }

    public int x(int i) {
        return ax + fx[i % footprint] + cdx[i / footprint];
    }

    public int y(int i) {
        return ay + fy[i % footprint];
    }

    public int z(int i) {
        return az + fz[i % footprint] + cdz[i / footprint];
    }

    /** Positions classified so far (skipped positions of rejected candidates count as done). */
    public int progress() {
        return cursor;
    }

    public boolean complete() {
        return cursor >= codes.length;
    }

    /**
     * Classifies positions until done or until {@code budgetNanos} elapsed. Candidates whose path hits
     * anything but natural stone/ore (air, fluid, built blocks, unloaded chunks) are rejected immediately
     * and the rest of their positions skipped. Ores get the {@link BlockClass#EXPOSED} flag (6 extra probes).
     *
     * @return true when the plan is complete
     */
    public boolean fill(BlockProbe probe, long budgetNanos) {
        long deadline = System.nanoTime() + Math.max(0, budgetNanos);
        int ops = 0;
        while (cursor < codes.length) {
            int c = cursor / footprint;
            int j = cursor - c * footprint;
            if (rejected[c]) {
                cursor = (c + 1) * footprint;
                continue;
            }
            if (j == 0 && !sameBiome(probe, c)) {
                rejected[c] = true;
                biomeRejects++;
                cursor = (c + 1) * footprint;
                continue;
            }
            int x = ax + fx[j] + cdx[c], y = ay + fy[j], z = az + fz[j] + cdz[c];
            int code = BlockClass.classifyWithExposure(probe, x, y, z);
            codes[cursor] = (byte) code;
            if (badPosition(c, j, code)) rejected[c] = true;
            cursor++;
            if ((++ops & 31) == 0 && System.nanoTime() >= deadline) break;
        }
        return cursor >= codes.length;
    }

    /** Unknown anywhere rejects; on the path, more than {@link #pathSlack} non-stone blocks reject. */
    private boolean badPosition(int c, int j, int code) {
        int base = code & BlockClass.CLASS_MASK;
        if (base == BlockClass.UNKNOWN) {
            unknownRejects++;
            return true;
        }
        if (j >= pathCount || base == BlockClass.STONE || BlockClass.isOre(base)) return false;
        if (++badPath[c] <= pathSlack) return false;
        rejectDy[c] = fy[j];
        return true;
    }

    /** Where alternatives were dropped: layers relative to the first tested block, and how many. */
    String rejectReport() {
        java.util.TreeMap<Integer, Integer> bands = new java.util.TreeMap<>();
        for (int c = 0; c < rejected.length; c++) {
            if (rejected[c] && rejectDy[c] != Integer.MIN_VALUE) bands.merge(Math.floorDiv(rejectDy[c], 4) * 4, 1, Integer::sum);
        }
        return biomeRejects + " of them for another biome, " + unknownRejects + " for unloaded chunks; path rejections by layer " + bands;
    }

    /** Whether a candidate lies in the same biome as the real dig at its start and at its path end. */
    private boolean sameBiome(BlockProbe probe, int c) {
        int last = Math.max(0, pathCount - 1);
        if (anchorBiome == Integer.MIN_VALUE) {
            anchorBiome = probe.biome(ax + fx[0], ay + fy[0], az + fz[0]);
            endBiome = probe.biome(ax + fx[last], ay + fy[last], az + fz[last]);
        }
        if (anchorBiome >= 0) {
            int b = probe.biome(ax + fx[0] + cdx[c], ay + fy[0], az + fz[0] + cdz[c]);
            if (b >= 0 && b != anchorBiome) return false;
        }
        if (endBiome >= 0) {
            int b = probe.biome(ax + fx[last] + cdx[c], ay + fy[last], az + fz[last] + cdz[c]);
            if (b >= 0 && b != endBiome) return false;
        }
        return true;
    }

    /**
     * Manual alternative to {@link #fill}: set the code (with {@link BlockClass#EXPOSED} for visible ores)
     * of position {@code i}. {@code i} must equal {@link #nextIndex()}; once a candidate is rejected the rest
     * of its positions are skipped automatically.
     */
    public void set(int i, int code) {
        if (i != cursor) throw new IllegalStateException("expected position " + cursor + " but got " + i);
        codes[i] = (byte) code;
        int c = i / footprint;
        int j = i - c * footprint;
        if (badPosition(c, j, code)) rejected[c] = true;
        cursor = rejected[c] ? (c + 1) * footprint : i + 1;
    }

    /** Next position that needs a code (after manual {@link #set} calls). */
    public int nextIndex() {
        return cursor;
    }

    /** Weighted count of distinct hidden veins in a candidate's footprint. */
    double score(int c, CortexConfig cfg) {
        int base = c * footprint;
        int n = 0;
        int[] idx = new int[16];
        for (int j = 0; j < footprint; j++) {
            int code = codes[base + j] & 0xFF;
            if (!BlockClass.isOre(code) || BlockClass.isExposed(code)) continue;
            if (cfg.weight(code) <= 0) continue;
            if (n == idx.length) idx = java.util.Arrays.copyOf(idx, n * 2);
            idx[n++] = j;
        }
        if (n == 0) return 0;
        int[] xs = new int[n], ys = new int[n], zs = new int[n], cs = new int[n];
        for (int i = 0; i < n; i++) {
            xs[i] = fx[idx[i]];
            ys[i] = fy[idx[i]];
            zs[i] = fz[idx[i]];
            cs[i] = codes[base + idx[i]] & BlockClass.CLASS_MASK;
        }
        int[] comp = MiningSession.components(n, xs, ys, zs, cs);
        double s = 0;
        for (int i = 0; i < n; i++) if (comp[i] == i) s += cfg.weight(cs[i]);
        return s;
    }

    /** Fraction of shell positions that are open (air/fluid) for a candidate, or -1 if any is unknown. */
    double openFraction(int c) {
        int base = c * footprint;
        int open = badPath[c];
        for (int j = pathCount; j < footprint; j++) {
            int b = codes[base + j] & BlockClass.CLASS_MASK;
            if (b == BlockClass.UNKNOWN) return -1;
            if (BlockClass.isOpen(b)) open++;
        }
        int shell = footprint - pathCount;
        return shell == 0 ? 0 : (double) open / (shell + badPath[c]);
    }
}
