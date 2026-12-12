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
 *   <li>{@code fish.flatTurn} — per turn out of stillness while fishing (no rotation for
 *       {@link CortexConfig#fishTurnStillTicks} ticks, then at least {@link CortexConfig#fishTurnMinDeg}° of yaw over
 *       3+ ticks, then still again): the pitch ended exactly where it started, to the mouse step. The anti-AFK nudge
 *       of auto-fish clients turns only sideways; its size and timing are random and it may wobble the pitch by a step
 *       on the way, but it always comes back, while a hand that moves a mouse that far hardly ever ends level. Players who never turn are
 *       never tested.</li>
 * </ul>
 * Rotation stillness while the bobber is out is reported as a supporting feature only (AFK fishing is not
 * automatically cheating).
 */
final class FishAnalyzer extends Analyzer {
    static final String FAST = "fish.fast", CONST = "fish.const", RECAST = "fish.recast", TURN = "fish.flatTurn";
    private long biteNanos = -1, lastReelNanos = -1;
    boolean fishing;
    private double[] rtWin = new double[12], recastWin = new double[12];
    private int rtN, recastN;
    private final int[] rtts = new int[8];
    private int rttCount, rttNext;
    private long fishingTicks, stillTicks;
    private String note = "";
    /** The turn going on (0 moving ticks: none), and how long the view was still before it / has been since. */
    private int turnMoving, stillBefore, stillNow;
    private double turnYaw, turnPitch;
    private int sinceReel = Integer.MAX_VALUE / 2;
    private String turnNote = "";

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
        sinceReel = 0;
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

    void onRotationTick(RotationTracker r) {
        onTurnTick(r);
        if (!fishing) return;
        fishingTicks++;
        if (r.magnitude() == 0) stillTicks++;
        if (fishingTicks >= 6000) flushStillness();
    }

    private void onTurnTick(RotationTracker r) {
        if (sinceReel < Integer.MAX_VALUE / 2) sinceReel++;
        CortexConfig cfg = cfg();
        if (r.forced || !fishing && sinceReel > cfg.fishTurnAfterReelTicks) {
            turnMoving = stillNow = 0;
            return;
        }
        double dy = r.yawDelta(), dp = r.dPitch;
        if (dy == 0 && dp == 0) {
            stillNow++;
            if (turnMoving > 0 && stillNow > cfg.fishTurnGapTicks) closeTurn(cfg);
            return;
        }
        if (turnMoving == 0) {
            stillBefore = stillNow;
            turnYaw = turnPitch = 0;
        }
        stillNow = 0;
        turnMoving++;
        turnYaw += dy;
        turnPitch += dp;
    }

    private void closeTurn(CortexConfig cfg) {
        boolean counts = stillBefore >= cfg.fishTurnStillTicks && turnMoving >= 3 && Math.abs(turnYaw) >= cfg.fishTurnMinDeg;
        if (counts) {
            boolean level = Math.abs(turnPitch) < 0.005; // the finest usable mouse step is bigger
            profile().bern(TURN).add(level);
            turnNote = "last turn " + (turnYaw >= 0 ? "+" : "") + CortexStats.f2(turnYaw) + "° over " + turnMoving
                    + " ticks" + (level ? ", ended perfectly level" : "");
        }
        turnMoving = 0;
        if (counts) owner.check(this);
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
        SubTest turn = owner.bernTest(TURN, cfg.fishTurnNullRate, cfg.fishTurnMinTrials, cfg.fishTurnMinHits);
        if (fast.trials() == 0 && recast.trials() == 0 && turn.trials() == 0) return Evaluation.NONE;
        double p = bonferroni(fast, cons, recast, turn);
        double still = profile().featureMean("fish.stillness");
        String details = fast.describe() + "; " + cons.describe() + "; " + recast.describe() + "; " + turn.describe()
                + (note.isEmpty() ? "" : "; " + note)
                + (turnNote.isEmpty() ? "" : "; " + turnNote)
                + (Double.isNaN(still) ? "" : "; still rotation while fishing " + pct(still));
        return new Evaluation(p, true, details);
    }
}
