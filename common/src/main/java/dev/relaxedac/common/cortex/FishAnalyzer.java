package dev.relaxedac.common.cortex;

/**
 * Auto-fishing. Reaction time = reel-in − bite (server clock), corrected by the player's <i>lowest</i> recent
 * RTT (subtracting less makes reactions look slower, i.e. the correction can only favour the player).
 * Sub-tests (Bonferroni-combined):
 * <ul>
 *   <li>{@code fish.fast} — per catch: corrected reaction &lt; {@link CortexConfig#fishFastMs} (humans need
 *       ~150 ms+ to see/hear the bite and click).</li>
 *   <li>{@code fish.const} — per window of {@link CortexConfig#fishWindow} catches: robust SD of reaction
 *       &lt; {@link CortexConfig#fishConstSdMs} (human reaction SD is ~40-100 ms).</li>
 *   <li>{@code fish.recast} — per window: robust SD of reel→recast delay &lt; {@link CortexConfig#fishRecastSdMs}.</li>
 * </ul>
 * Rotation stillness while the bobber is out is reported as a supporting feature only (AFK fishing is not
 * automatically cheating).
 */
final class FishAnalyzer extends Analyzer {
    static final String FAST = "fish.fast", CONST = "fish.const", RECAST = "fish.recast";
    private long biteNanos = -1, lastReelNanos = -1;
    boolean fishing;
    private double[] rtWin = new double[12], recastWin = new double[12];
    private int rtN, recastN;
    private final int[] rtts = new int[8];
    private int rttCount, rttNext;
    private long fishingTicks, stillTicks;
    private String note = "";

    FishAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.AUTO_FISH;
    }

    private void sizeWindows(CortexConfig cfg) {
        int w = Math.max(6, cfg.fishWindow);
        if (rtWin.length != w) {
            rtWin = new double[w];
            recastWin = new double[w];
            rtN = recastN = 0;
        }
    }

    void onCast(long nanos) {
        CortexConfig cfg = cfg();
        sizeWindows(cfg);
        if (lastReelNanos > 0) {
            double d = (nanos - lastReelNanos) / 1e6;
            if (d >= 0 && d <= cfg.fishMaxRecastMs) {
                recastWin[recastN++] = d;
                if (recastN == recastWin.length) {
                    double sd = CortexStats.robustSd(recastWin, recastN);
                    profile().bern(RECAST).add(sd < cfg.fishRecastSdMs);
                    owner.observeFeature("fish.recastSd", sd);
                    recastN = 0;
                    owner.check(this);
                }
            }
        }
        biteNanos = -1;
        fishing = true;
    }

    void onBite(long nanos) {
        if (fishing) biteNanos = nanos;
    }

    void onReel(long nanos, int rttMillis) {
        CortexConfig cfg = cfg();
        sizeWindows(cfg);
        fishing = false;
        lastReelNanos = nanos;
        if (rttMillis >= 0) {
            rtts[rttNext] = rttMillis;
            rttNext = (rttNext + 1) % rtts.length;
            if (rttCount < rtts.length) rttCount++;
        }
        long bite = biteNanos;
        biteNanos = -1;
        if (bite < 0 || nanos < bite) return;
        double rt = (nanos - bite) / 1e6;
        if (rt > cfg.fishMaxReactionMs) return;
        int minRtt = Integer.MAX_VALUE;
        for (int i = 0; i < rttCount; i++) minRtt = Math.min(minRtt, rtts[i]);
        double corrected = rt - (rttCount == 0 ? 0 : minRtt);
        profile().bern(FAST).add(corrected < cfg.fishFastMs);
        owner.observeFeature("fish.reaction", corrected);
        rtWin[rtN++] = corrected;
        if (rtN == rtWin.length) {
            double sd = CortexStats.robustSd(rtWin, rtN);
            double med = CortexStats.medianOf(rtWin, rtN);
            profile().bern(CONST).add(sd < cfg.fishConstSdMs);
            owner.observeFeature("fish.reactionSd", sd);
            note = "last " + rtN + " catches: median reaction " + CortexStats.f1(med) + "ms, robust sd "
                    + CortexStats.f1(sd) + "ms (rtt corr. " + (rttCount == 0 ? 0 : minRtt) + "ms)";
            rtN = 0;
        }
        owner.check(this);
    }

    void onRotationTick(double magnitude) {
        if (!fishing) return;
        fishingTicks++;
        if (magnitude == 0) stillTicks++;
        if (fishingTicks >= 6000) flushStillness();
    }

    void flushStillness() {
        if (fishingTicks >= 200) owner.observePlayer("fish.stillness", (double) stillTicks / fishingTicks);
        fishingTicks = stillTicks = 0;
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest fast = owner.bernTest(FAST, cfg.fishFastNullRate, cfg.fishMinCatches, cfg.fishMinHits);
        int minWindows = Math.max(3, cfg.fishMinCatches / Math.max(1, cfg.fishWindow));
        SubTest cons = owner.bernTest(CONST, cfg.fishConstNullRate, minWindows, cfg.fishMinHits);
        SubTest recast = owner.bernTest(RECAST, cfg.fishRecastNullRate, minWindows, cfg.fishMinHits);
        if (fast.trials() == 0 && recast.trials() == 0) return Evaluation.NONE;
        double p = bonferroni(fast, cons, recast);
        double still = profile().featureMean("fish.stillness");
        String details = fast.describe() + "; " + cons.describe() + "; " + recast.describe()
                + (note.isEmpty() ? "" : "; " + note)
                + (Double.isNaN(still) ? "" : "; still rotation while fishing " + pct(still));
        return new Evaluation(p, true, details);
    }
}
