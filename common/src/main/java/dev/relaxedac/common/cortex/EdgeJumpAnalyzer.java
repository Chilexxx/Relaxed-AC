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
    private final long[] hist = new long[3];

    EdgeJumpAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.EDGE_JUMP;
    }

    void onJump(JumpSample j) {
        CortexConfig cfg = cfg();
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
        if (t.trials() == 0) return Evaluation.NONE;
        return new Evaluation(t.p(), true, "last-tick edge jumps " + t.describe()
                + "; this session ticks-before-edge 0/1/2 = " + hist[0] + "/" + hist[1] + "/" + hist[2]);
    }
}
