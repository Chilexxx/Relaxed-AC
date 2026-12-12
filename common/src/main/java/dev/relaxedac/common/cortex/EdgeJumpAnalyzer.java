package dev.relaxedac.common.cortex;

/**
 * Auto-parkour / edge-jump. Among "edge jumps" (a drop within 2 ticks of travel, the player had been on the
 * ground long enough to have jumped earlier, moving, not sneaking), humans spread their timing over the
 * last few ticks; scripts jump on the very last tick every time. Test: rate of last-tick jumps against the
 * composite null {@link CortexConfig#edgeNullRate} (deliberately generous to cover skilled parkour players),
 * possibly raised by the population.
 */
final class EdgeJumpAnalyzer extends Analyzer {
    static final String KEY = "edge.lastTick";
    /** Jumps steered by one isolated yaw step on the take-off tick (still view before and after): a script. */
    static final String SNAP = "edge.snapSteer";
    /** Jumps whose turning around take-off is mostly off the player's own mouse-sensitivity grid: computed rotations. */
    static final String GRID = "edge.offGrid";
    private final int[] grid = new int[8];
    private final long[] hist = new long[3];
    private final float[] dYaw = new float[8];
    private long lastTick = Long.MIN_VALUE;
    private float lastYaw;
    private long pendingJump = Long.MIN_VALUE;

    EdgeJumpAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.EDGE_JUMP;
    }

    void onRotation(long tick, float yaw, int offGrid) {
        grid[(int) (tick & 7)] = offGrid;
        if (lastTick != Long.MIN_VALUE && tick == lastTick + 1) dYaw[(int) (tick & 7)] = yaw - lastYaw;
        else dYaw[(int) (tick & 7)] = Float.NaN;
        lastTick = tick;
        lastYaw = yaw;
        if (pendingJump != Long.MIN_VALUE && tick >= pendingJump + 2) {
            long j = pendingJump;
            pendingJump = Long.MIN_VALUE;
            judgeSnap(j);
        }
    }

    private float d(long t) { return lastTick - t < 0 || lastTick - t > 6 ? Float.NaN : dYaw[(int) (t & 7)]; }

    private void judgeSnap(long j) {
        CortexConfig cfg = cfg();
        boolean known = true, hit = false;
        for (long t = j - 2; t <= j + 2; t++) if (Float.isNaN(d(t))) known = false;
        if (!known) return;
        for (long k = j - 1; k <= j + 1; k++) {
            if (Math.abs(d(k)) >= cfg.edgeSnapMinDeg && d(k - 1) == 0.0F && d(k + 1) == 0.0F) hit = true;
        }
        profile().bern(SNAP).add(hit);
        int tested = 0, off = 0;
        for (long t = j - 3; t <= j + 2; t++) {
            if (lastTick - t < 0 || lastTick - t > 7) continue;
            int g = grid[(int) (t & 7)];
            if (g < 0) continue;
            tested++;
            off += g;
        }
        if (tested >= 2) profile().bern(GRID).add(off * 2 > tested);
        owner.check(this);
    }

    void onJump(JumpSample j) {
        CortexConfig cfg = cfg();
        if (!j.sneaking() && j.horizontalSpeed() >= cfg.edgeMinSpeed && lastTick != Long.MIN_VALUE) pendingJump = lastTick;
        if (j.sneaking() || j.horizontalSpeed() < cfg.edgeMinSpeed || j.groundTicks() < cfg.edgeMinGroundTicks) return;
        if (j.walkOffTicks() < 0 || j.walkOffTicks() > 2) return;
        hist[j.walkOffTicks()]++;
        profile().bern(KEY).add(j.walkOffTicks() == 0);
        owner.observeFeature("edge.edgeDistance", j.edgeDistance());
        owner.check(this);
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest t = owner.bernTest(KEY, cfg.edgeNullRate, cfg.edgeMinJumps, cfg.edgeMinHits);
        SubTest s = owner.bernTest(SNAP, cfg.edgeSnapNullRate, cfg.edgeSnapMinJumps, cfg.edgeSnapMinHits);
        SubTest g = owner.bernTest(GRID, cfg.edgeGridNullRate, cfg.edgeGridMinJumps, cfg.edgeGridMinHits);
        if (t.trials() == 0 && s.trials() == 0 && g.trials() == 0) return Evaluation.NONE;
        double p = Math.min(1.0, 3.0 * Math.min(t.p(), Math.min(s.p(), g.p()))); // three tests, Bonferroni
        return new Evaluation(p, true, "last-tick edge jumps " + t.describe() + "; jumps steered by one still-view yaw snap "
                + s.describe() + "; jumps turned off the mouse grid " + g.describe() + "; this session ticks-before-edge 0/1/2 = " + hist[0] + "/" + hist[1] + "/" + hist[2]);
    }
}
