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

    /**
     * Combined p over a family of anytime-valid sub-tests: each p is 1/E of an e-process, the mean of e-values is
     * an e-value whatever the dependence between the tests, so {@code n / ΣE} is a valid p-value. Never larger
     * than {@link #bonferroni}; tests without evidence (p = 1) contribute nothing.
     */
    static double averageE(SubTest... tests) {
        double sum = 0;
        for (SubTest t : tests) if (t.p() < 1) sum += 1 / Math.max(t.p(), 1e-300);
        return sum <= 0 ? 1 : Math.min(1, tests.length / sum);
    }

    static SubTest strongest(SubTest... tests) {
        SubTest best = tests[0];
        for (SubTest t : tests) if (t.p() < best.p()) best = t;
        return best;
    }
}
