package dev.relaxedac.common.cortex;

import java.util.ArrayDeque;

/**
 * X-ray: counterfactual tunnel-replay permutation test per mining session, combined across sessions with
 * Fisher's method (plus an e-CUSUM over calibrated e-values as a second trigger that resists dilution by
 * many honest sessions).
 *
 * <p>Validity: under "the player has no information about hidden ores", the real start location is
 * exchangeable with random alternatives at the same Y (ore placement is horizontally stationary), so each
 * session p-value is super-uniform no matter how the player digs — strip mining, branch mining or random
 * tunnels. Reactive digging (following a vein you can see) is masked out and visible (cave) ores never count.
 */
final class XrayAnalyzer extends Analyzer {
    private MiningSession current;
    private final ArrayDeque<XrayTrialPlan> pending = new ArrayDeque<>();
    private int sessionCounter;
    private XrayResult last;

    XrayAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.XRAY;
    }

    private static final int MAX_SESSION_BREAKS = 4096;

    void onBreak(BlockBreak b) {
        CortexConfig cfg = cfg();
        if (current != null && current.shouldSplit(b, cfg)) closeSession();
        if (current == null) current = new MiningSession(sessionCounter++, b.world(), b.dimension(), b.nanoTime());
        current.record(b, cfg);
        // also closed after many distinct breaks: building or tree felling adds no path, and the session would
        // otherwise hold every block it ever saw for as long as the player keeps at it
        if (current.pathLen >= cfg.xrayMaxPathBlocks || current.minedCount() >= MAX_SESSION_BREAKS) closeSession();
    }

    /** Closes the current session and queues its plan if it is eligible. */
    void closeSession() {
        MiningSession s = current;
        current = null;
        if (s == null) return;
        CortexConfig cfg = cfg();
        long seed = owner.engine().seed() ^ owner.id().getMostSignificantBits() * 31
                ^ owner.id().getLeastSignificantBits() ^ ((long) s.index << 32);
        XrayTrialPlan plan = s.buildPlan(owner, cfg, seed);
        if (plan == null) {
            if (s.skipReason != null) {
                note = "session " + s.index + " not tested: " + s.skipReason;
                last = new XrayResult(s.index, false, 1, 0, Double.NaN, 0, 0, note);
            }
            return;
        }
        while (pending.size() >= Math.max(1, cfg.xrayMaxPendingPlans)) pending.pollFirst();
        pending.addLast(plan);
    }

    void closeIfStale(long nanoNow) {
        if (current != null && nanoNow - current.lastNanos > cfg().xraySessionGapMillis * 1_000_000L) closeSession();
    }

    /** Why the last closed session was not tested, once (then null). */
    String drainNote() {
        String n = note;
        note = null;
        return n;
    }

    private String note;

    XrayTrialPlan poll() {
        return pending.pollFirst();
    }

    int pendingCount() {
        return pending.size();
    }

    XrayResult evaluatePlan(XrayTrialPlan plan) {
        if (plan.owner != owner) throw new IllegalArgumentException("plan belongs to another player");
        if (!plan.complete()) throw new IllegalStateException("plan is not filled yet");
        if (plan.evaluated) throw new IllegalStateException("plan already evaluated");
        plan.evaluated = true;
        CortexConfig cfg = cfg();
        MiningSession.Summary s = plan.summary;
        int n = cfg.xrayAlternatives;
        double[] alt = new double[n];
        int valid = 0, rejPath = 0, rejOpen = 0, rejUnknown = 0;
        for (int c = 0; c < plan.candidates() && valid < n; c++) {
            if (plan.rejected[c]) {
                rejPath++;
                continue;
            }
            double open = plan.openFraction(c);
            if (open < 0) {
                rejUnknown++;
                continue;
            }
            if (open > s.openFraction() + cfg.xrayOpenTolerance) {
                rejOpen++;
                continue;
            }
            alt[valid++] = plan.score(c, cfg);
        }
        String rejections = "rejected: " + rejPath + " path, " + rejOpen + " open, " + rejUnknown + " unknown";
        if (valid < cfg.xrayMinAlternatives) {
            last = new XrayResult(s.index(), false, 1, s.actualScore(), Double.NaN, valid, s.valuableVeins(),
                    "session " + s.index() + " inconclusive: only " + valid + " valid alternatives (" + rejections + "; "
                            + plan.rejectReport() + ", " + s.pathBlocks() + " path blocks)");
            return last;
        }
        int ge = 0;
        double sum = 0;
        for (int i = 0; i < valid; i++) {
            if (alt[i] >= s.actualScore() - 1e-9) ge++;
            sum += alt[i];
        }
        double p = (1.0 + ge) / (1.0 + valid);
        double mean = sum / valid;

        PlayerProfile prof = profile();
        prof.xrayFisherSum += -2 * Math.log(p);
        prof.xrayTrials++;
        double kappa = 1 / Math.log(valid + 1.0);
        prof.xrayWealth = Math.max(0, prof.xrayWealth + CortexStats.logCalibratedE(p, kappa));
        prof.xrayValuableVeins += s.valuableVeins();
        prof.xrayValueVeins += s.valueVeins();
        s.veins().forEach((k, v) -> targets.merge(k, v, Integer::sum));
        upDigs += s.upDigs();
        turnTo += s.turnTo();
        prof.xrayVisibleValuable += s.visibleValuableBlocks();
        prof.xrayBlindBlocks += s.pathBlocks();
        if (p <= 0.01) prof.xraySignificantSessions++;
        prof.xrayMinP = Math.min(prof.xrayMinP, p);

        // supporting features (explanations / combiner only, never a trigger)
        double rate = 100.0 * s.actualScore() / s.pathBlocks();
        String key = "xray.rate." + s.dimension() + "." + Math.floorDiv(s.y(), 16);
        PopulationBaselines.Snapshot base = owner.engine().baselines().snapshot(key);
        String rateText = "score/100 blind blocks " + CortexStats.f2(rate);
        if (base.n() >= 30) {
            double z = base.z(rate);
            owner.observePlayer("xray.rateZ", z);
            rateText += " vs baseline " + CortexStats.f2(base.mean()) + "±" + CortexStats.f2(base.sd())
                    + " (z=" + CortexStats.f1(z) + ", n=" + base.n() + ")";
        }
        owner.observePopulation(key, rate);
        owner.observePlayer("xray.regularity", s.regularity());
        if (!Double.isNaN(s.beeline())) {
            owner.observePlayer("xray.beeline", s.beeline());
            owner.observePopulation("xray.beeline", s.beeline());
        }

        String details = "session " + s.index() + " (" + s.dimension() + " y=" + s.y() + "): blind veins " + s.classes()
                + " score " + CortexStats.f2(s.actualScore()) + " vs alternatives mean " + CortexStats.f2(mean)
                + " (" + ge + "/" + valid + " ≥) → p=" + CortexStats.fmtP(p)
                + "; " + rateText
                + "; blind path " + s.pathBlocks() + " (" + s.maskedBreaks() + " reactive masked, " + s.oreBreaks()
                + " ore breaks)"
                + "; valuable ore first seen exposed (caves) " + s.visibleValuableBlocks()
                + "; strip regularity " + CortexStats.f2(s.regularity())
                + (Double.isNaN(s.beeline()) ? "" : "; beeline " + CortexStats.f2(s.beeline()) + " (" + s.beelineEvents() + " turns)")
                + (s.turnTo() + s.upDigs() > 0 ? "; turned and dug straight to " + (s.turnTo() + s.upDigs())
                        + " hidden vein(s)" + (s.upDigs() > 0 ? " (" + s.upDigs() + " up)" : "") : "")
                + (Double.isNaN(s.timeToFirstValuable()) ? "" : "; first valuable after " + CortexStats.f1(s.timeToFirstValuable()) + "s")
                + "; " + rejections;
        last = new XrayResult(s.index(), true, p, s.actualScore(), mean, valid, s.valuableVeins(), details);
        owner.check(this);
        return last;
    }

    @Override
    Evaluation evaluate() {
        PlayerProfile prof = profile();
        if (prof.xrayTrials == 0) return last == null ? Evaluation.NONE : new Evaluation(1, false, last.details());
        CortexConfig cfg = cfg();
        double fisherP = CortexStats.fisherP(prof.xrayFisherSum, prof.xrayTrials);
        double ln10 = Math.log(10);
        double strength = prof.xrayWealth / ln10 - Math.log10(cfg.xrayEThreshold) - Math.log10(cfg.xrayFlagP);
        double eP = strength > 0 ? Math.pow(10, -strength) : 1;
        double p = Math.min(fisherP, eP);
        boolean eligible = prof.xrayTrials >= cfg.xrayMinSessions
                && prof.xrayValueVeins >= cfg.xrayMinValuableVeins
                && prof.xraySignificantSessions >= cfg.xrayMinSignificantSessions;
        String details = targetText() + "Fisher χ²=" + CortexStats.f1(prof.xrayFisherSum) + " over " + prof.xrayTrials
                + " sessions → p=" + CortexStats.fmtP(fisherP)
                + "; e-CUSUM ln W=" + CortexStats.f2(prof.xrayWealth) + "/" + CortexStats.f1(Math.log(cfg.xrayEThreshold))
                + "; significant sessions " + prof.xraySignificantSessions
                + "; blind valuable veins " + prof.xrayValuableVeins + " (all ores by worth "
                + CortexStats.f1(prof.xrayValueVeins) + ") in " + prof.xrayBlindBlocks + " blind blocks"
                + "; valuable ore first seen exposed " + prof.xrayVisibleValuable
                + (last != null ? " | last " + last.details() : "");
        return new Evaluation(p, eligible, details);
    }

    /** Hidden veins dug to in tested sessions this login, by ore, worth first. */
    private final java.util.Map<String, Integer> targets = new java.util.TreeMap<>();
    private int upDigs, turnTo;

    private double worth(String ore) {
        for (int c = BlockClass.COAL; c <= BlockClass.NETHER_QUARTZ; c++) {
            if (BlockClass.name(c).equals(ore)) return cfg().weight(c);
        }
        return 0;
    }

    private String targetText() {
        if (targets.isEmpty()) return "";
        StringBuilder b = new StringBuilder("x-raying for: ");
        targets.entrySet().stream()
                .sorted((a, c) -> Double.compare(worth(c.getKey()), worth(a.getKey())))
                .forEach(e -> b.append(b.length() > 14 ? ", " : "").append(e.getKey()).append(" (")
                        .append(e.getValue()).append(e.getValue() == 1 ? " hidden vein)" : " hidden veins)"));
        if (turnTo > 0 || upDigs > 0) {
            b.append("; turned and dug straight to ").append(turnTo + upDigs).append(" ore(s) it could not see");
            if (upDigs > 0) b.append(" (").append(upDigs).append(" straight up)");
        }
        return b.append(" | ").toString();
    }

    XrayResult lastResult() {
        return last;
    }
}
