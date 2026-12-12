package dev.relaxedac.common.cortex;

/**
 * Hit counter for one sub-test. Under the composite null "at every trial the conditional probability of
 * a hit is at most r0", {@link CortexStats#anytimeP} is a valid p-value however often it is checked, so
 * evidence can accumulate across sessions without inflating false positives. Humans whose long-run hit
 * rate stays below r0 accumulate <i>negative</i> evidence and are never flagged by this test.
 */
public final class BernoulliEvidence {
    long trials;
    long hits;

    public void add(boolean hit) {
        trials++;
        if (hit) hits++;
    }

    public long trials() {
        return trials;
    }

    public long hits() {
        return hits;
    }

    public double rate() {
        return trials == 0 ? 0 : (double) hits / trials;
    }

    /** Anytime-valid p-value against null hit rate r0 (1 if fewer than the minimum trials/hits). */
    public double p(double r0, long minTrials, long minHits) {
        if (trials < minTrials || hits < minHits) return 1;
        return CortexStats.anytimeP(trials, hits, r0);
    }

    /** What was added since {@code before} was copied. */
    BernoulliEvidence since(BernoulliEvidence before) {
        BernoulliEvidence b = new BernoulliEvidence();
        b.trials = Math.max(0, trials - before.trials);
        b.hits = Math.min(b.trials, Math.max(0, hits - before.hits));
        return b;
    }

    void reset() {
        trials = hits = 0;
    }

    BernoulliEvidence copy() {
        BernoulliEvidence b = new BernoulliEvidence();
        b.trials = trials;
        b.hits = hits;
        return b;
    }
}
