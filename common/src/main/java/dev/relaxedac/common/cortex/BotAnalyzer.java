package dev.relaxedac.common.cortex;

/**
 * Auto-mining bots (Baritone-style). Decisions use two sub-tests (Bonferroni):
 * <ul>
 *   <li>{@code bot.center} — digging starts with the look vector within {@link CortexConfig#botCenterDeg} of
 *       the block centre (bots compute the rotation to the centre; human crosshairs land anywhere on the
 *       face, which spans ~20-40° at mining distance).</li>
 *   <li>{@code bot.offgridMining} (differential) — rotations off the player's own sensitivity grid while
 *       digging versus while not digging.</li>
 * </ul>
 * Supporting features (explanations/combiner only — strip-mining humans are regular and repetitive too):
 * dig cadence regularity, rotation stillness while digging, repeated path segments, and 24/7 activity
 * (hours active in any 24 h window).
 */
final class BotAnalyzer extends Analyzer {
    static final String CENTER = "bot.center", OFFGRID = "bot.offgridMining";
    private final RotationTracker rt;
    private long lastBreakNanos = -1;
    private final double[] gaps = new double[30];
    private int gapN;
    private int segTicks, segDig, segTarget, segGrid, segOff;
    private long digTicks, digStill;
    private int lastX, lastY, lastZ;
    private boolean hasLast;
    private final byte[] steps = new byte[200];
    private int stepN;

    BotAnalyzer(PlayerCortex owner, RotationTracker rt) {
        super(owner);
        this.rt = rt;
    }

    @Override
    Detector detector() {
        return Detector.BOT;
    }

    void onBreak(BlockBreak b) {
        if (!Float.isNaN(b.centerAngleError())) {
            profile().bern(CENTER).add(b.centerAngleError() <= cfg().botCenterDeg);
        }
        if (b.digStartNanos() > 0 && lastBreakNanos > 0) {
            double gap = (b.digStartNanos() - lastBreakNanos) / 1e6;
            if (gap >= 0 && gap <= 2000) {
                gaps[gapN++] = gap;
                if (gapN == gaps.length) {
                    double mean = 0;
                    for (double g : gaps) mean += g;
                    mean /= gapN;
                    double sd = CortexStats.robustSd(gaps, gapN);
                    if (mean > 1) owner.observeFeature("bot.gapCv", sd / mean);
                    gapN = 0;
                }
            }
        }
        lastBreakNanos = b.nanoTime();
        trackPath(b.x(), b.y(), b.z());
        owner.check(this);
    }

    /** "Identical path segments": share of 8-step break-to-break move sequences already seen in the window. */
    private void trackPath(int x, int y, int z) {
        if (hasLast) {
            int dx = x - lastX, dy = y - lastY, dz = z - lastZ;
            boolean unit = Math.abs(dx) <= 1 && Math.abs(dy) <= 1 && Math.abs(dz) <= 1;
            steps[stepN++] = (byte) (unit ? (dx + 1) * 9 + (dy + 1) * 3 + (dz + 1) : 27);
            if (stepN == steps.length) {
                java.util.HashSet<Long> seen = new java.util.HashSet<>();
                int repeats = 0, grams = 0;
                for (int i = 0; i + 8 <= stepN; i++) {
                    long h = 0;
                    for (int k = 0; k < 8; k++) h = h * 31 + steps[i + k];
                    grams++;
                    if (!seen.add(h)) repeats++;
                }
                owner.observeFeature("bot.pathRepeat", (double) repeats / grams);
                stepN = 0;
            }
        }
        lastX = x;
        lastY = y;
        lastZ = z;
        hasLast = true;
    }

    void onTick(int flags, boolean hasTarget) {
        CortexConfig cfg = cfg();
        boolean digging = (flags & PlayerCortex.DIGGING) != 0;
        segTicks++;
        if (digging) {
            segDig++;
            digTicks++;
            if (rt.magnitude() == 0) digStill++;
        }
        if (hasTarget) segTarget++;
        int g = (flags & PlayerCortex.VEHICLE) != 0 ? -1 : rt.offGridState(cfg);
        if (g >= 0) {
            segGrid++;
            if (g == 1) segOff++;
        }
        if (segTicks >= Math.max(4, cfg.aimSegmentTicks)) {
            if (segGrid >= 3) {
                if (segDig >= 3) profile().diff(OFFGRID).addExposed(segOff > 0);
                else if (segDig == 0 && segTarget == 0) profile().diff(OFFGRID).addBaseline(segOff > 0);
            }
            boolean check = segDig >= 3;
            segTicks = segDig = segTarget = segGrid = segOff = 0;
            if (check) owner.check(this);
        }
        if (digTicks >= 6000) flushStillness();
    }

    void flushStillness() {
        if (digTicks >= 200) owner.observePlayer("bot.digStillness", (double) digStill / digTicks);
        digTicks = digStill = 0;
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest center = owner.bernTest(CENTER, cfg.botCenterNullRate, cfg.botMinDigs, cfg.botMinHits);
        SubTest off = owner.diffTest(OFFGRID, cfg.aimOffGridFloor, cfg.aimMinBaselineSegments, 20, cfg.botMinHits);
        if (center.trials() == 0 && off.trials() == 0) return Evaluation.NONE;
        double p = bonferroni(center, off);
        double cv = profile().featureMean("bot.gapCv");
        double still = profile().featureMean("bot.digStillness");
        double repeat = profile().featureMean("bot.pathRepeat");
        int hours = profile().maxActiveHours24(owner.engine().wallMillis());
        String details = center.describe() + "; " + off.describe()
                + (Double.isNaN(cv) ? "" : "; dig cadence cv " + CortexStats.f2(cv))
                + (Double.isNaN(still) ? "" : "; still while digging " + pct(still))
                + (Double.isNaN(repeat) ? "" : "; repeated path segments " + pct(repeat))
                + "; active " + hours + "h of 24";
        return new Evaluation(p, true, details);
    }
}
