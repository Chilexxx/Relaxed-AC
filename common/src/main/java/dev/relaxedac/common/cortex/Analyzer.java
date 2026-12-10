package dev.relaxedac.common.cortex;

/** Base of the per-player detectors. Package-private; confined to the owning {@link PlayerCortex}. */
abstract class Analyzer {
    final PlayerCortex owner;

    Analyzer(PlayerCortex owner) {
        this.owner = owner;
    }

    abstract Detector detector();

    /** Current p-value (or p-equivalent), whether the minimum-evidence gates pass, and an explanation. */
    abstract Evaluation evaluate();

    final CortexConfig cfg() {
        return owner.cfg();
    }

    final PlayerProfile profile() {
        return owner.profile();
    }

    record Evaluation(double p, boolean eligible, String details) {
        static final Evaluation NONE = new Evaluation(1, false, "no data");
    }

    /** Result of one Bernoulli/differential sub-test, for decisions and explanations. */
    record SubTest(String key, double p, long hits, long trials, double nullRate) {
        String describe() {
            return key + " " + hits + "/" + trials + " (" + pct(trials == 0 ? 0 : (double) hits / trials)
                    + " vs null≤" + pct(nullRate) + ") p=" + CortexStats.fmtP(p);
        }
    }

    static String pct(double v) {
        return CortexStats.f1(100 * v) + "%";
    }

    /** Bonferroni-combined p over a fixed family of sub-tests. */
    static double bonferroni(SubTest... tests) {
        double min = 1;
        for (SubTest t : tests) min = Math.min(min, t.p());
        return Math.min(1, min * tests.length);
    }

    static SubTest strongest(SubTest... tests) {
        SubTest best = tests[0];
        for (SubTest t : tests) if (t.p() < best.p()) best = t;
        return best;
    }
}
