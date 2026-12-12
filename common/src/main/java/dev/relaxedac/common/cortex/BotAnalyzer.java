package dev.relaxedac.common.cortex;

/**
 * Auto-mining / pathing bots and macros (Baritone-style). Decisions combine the e-values of the sub-tests
 * (their average is an e-value under any dependence, so several moderate signals add up while the
 * false-positive bound of every single test is kept):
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
    private final AutomationSignals auto;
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
        this.auto = new AutomationSignals(owner, rt);
    }

    void onDigStart(long tick, int x, int y, int z, float canonYawError, float canonPitchError, float centerError) {
        if (auto.onDigStart(tick, x, y, z, canonYawError, canonPitchError, centerError)) owner.check(this);
    }

    void onDigFinish(long tick) {
        auto.onDigFinish(tick);
    }

    void onPlace(long tick, int x, int y, int z, int face) {
        if (auto.onPlace(tick, x, y, z, face)) owner.check(this);
    }

    void onUseClick() {
        auto.onUseClick();
    }

    void onPlacedCell(long tick, int x, int y, int z, float towerPhase) {
        auto.onPlacedCell(tick, x, y, z, towerPhase);
    }

    void onStanding(long tick, boolean standing, int x, int y, int z, boolean sneaking) {
        if (auto.onStanding(tick, standing, x, y, z, sneaking)) owner.check(this);
    }

    void onBlockUse(long tick, long wallMillis, int x, int y, int z) {
        if (auto.onBlockUse(tick, wallMillis, x, y, z)) owner.check(this);
    }

    void onInput(int keys) {
        if (auto.onInput(keys)) owner.check(this);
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

    void onTick(long tick, int flags, boolean hasTarget) {
        CortexConfig cfg = cfg();
        if (auto.onTick(tick, flags, hasTarget)) owner.check(this);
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
        SubTest[] tests = {
                owner.bernTest(CENTER, cfg.botCenterNullRate, cfg.botMinDigs, cfg.botMinHits),
                owner.diffTest(OFFGRID, cfg.aimOffGridFloor, cfg.aimMinBaselineSegments, 20, cfg.botMinHits),
                owner.bernTest(AutomationSignals.JITTER, cfg.botJitterNullRate, cfg.botJitterMinWindows, cfg.botJitterMinHits),
                owner.bernTest(AutomationSignals.AUTOWALK, cfg.botWalkNullRate, cfg.botWalkMinWindows, cfg.botWalkMinHits),
                owner.bernTest(AutomationSignals.LOCK, cfg.botLockNullRate, cfg.botLockMinDigs, cfg.botLockMinHits),
                owner.bernTest(AutomationSignals.SNAP, cfg.botSnapNullRate, cfg.botSnapMinTrials, cfg.botSnapMinHits),
                owner.bernTest(AutomationSignals.ROT_REPEAT, cfg.botRepeatNullRate, cfg.botRepeatMinWindows, cfg.botRepeatMinHits),
                owner.bernTest(AutomationSignals.INPUT_REPEAT, cfg.botInputNullRate, cfg.botInputMinTrials, cfg.botInputMinHits),
                owner.bernTest(AutomationSignals.ROUTE, cfg.botRouteNullRate, cfg.botRouteMinHits, cfg.botRouteMinHits),
                owner.bernTest(AutomationSignals.COMBINED, cfg.botCombinedNullRate, cfg.botCombinedMinEpochs, cfg.botCombinedMinHits),
                owner.bernTest(AutomationSignals.USE_TIMER, cfg.botUseTimerNullRate, cfg.botUseTimerMinHits, cfg.botUseTimerMinHits),
                owner.bernTest(AutomationSignals.BRIDGE, cfg.botBridgeNullRate, cfg.botBridgeMinHits, cfg.botBridgeMinHits),
                owner.bernTest(AutomationSignals.TOWER, cfg.botTowerNullRate, cfg.botTowerMinHits, cfg.botTowerMinHits)};
        boolean any = false;
        for (SubTest t : tests) any |= t.trials() > 0;
        if (!any) return Evaluation.NONE;
        double p = averageE(tests);
        SubTest top = strongest(tests);
        if (top.p() >= 1) for (SubTest t : tests) if (t.trials() > top.trials()) top = t; // nothing suspicious: the busiest test
        StringBuilder sb = new StringBuilder();
        if (top.p() < 1) sb.append(label(top.key())).append(": ");
        sb.append(top.describe());
        for (SubTest t : tests) {
            if (t != top && t.p() < 0.05) sb.append("; ").append(t.describe());
        }
        double cv = profile().featureMean("bot.gapCv");
        double still = profile().featureMean("bot.digStillness");
        double repeat = profile().featureMean("bot.pathRepeat");
        double breakTiming = profile().featureMean("bot.breakTiming");
        double placeTiming = profile().featureMean("bot.placeTiming");
        double traverse = profile().featureMean("bot.traversePitch");
        int hours = profile().maxActiveHours24(owner.engine().wallMillis());
        if (!Double.isNaN(traverse) && traverse >= 0.3) sb.append("; pitch held at 26° in ").append(pct(traverse)).append(" of jitter windows");
        if (!Double.isNaN(breakTiming)) sb.append("; identical break intervals ").append(pct(breakTiming));
        if (!Double.isNaN(placeTiming)) sb.append("; identical place intervals ").append(pct(placeTiming));
        if (!Double.isNaN(cv)) sb.append("; dig cadence cv ").append(CortexStats.f2(cv));
        if (!Double.isNaN(still)) sb.append("; still while digging ").append(pct(still));
        if (!Double.isNaN(repeat)) sb.append("; repeated path segments ").append(pct(repeat));
        BernoulliEvidence idle = profile().bern(AutomationSignals.USE_IDLE);
        if (idle.trials() >= 5) sb.append("; no other input before ").append(pct(idle.rate())).append(" of ").append(idle.trials()).append(" spaced clicks on one block");
        sb.append("; active ").append(hours).append("h of 24");
        return new Evaluation(p, true, sb.toString());
    }

    /** Name staff see for the strongest signal. */
    private static String label(String key) {
        if (key.startsWith(OFFGRID)) return "Rotation";
        return switch (key) {
            case CENTER, AutomationSignals.LOCK -> "TargetLock";
            case AutomationSignals.SNAP -> "TargetLock (snap)";
            case AutomationSignals.JITTER, AutomationSignals.AUTOWALK -> "AutoWalk";
            case AutomationSignals.ROT_REPEAT -> "Repeated rotation";
            case AutomationSignals.INPUT_REPEAT -> "Repeated movement";
            case AutomationSignals.ROUTE -> "Repeated route";
            case AutomationSignals.COMBINED -> "Combined";
            case AutomationSignals.USE_TIMER -> "Timed clicks";
            case AutomationSignals.BRIDGE, AutomationSignals.TOWER -> "Scaffold";
            default -> "Bot";
        };
    }
}
