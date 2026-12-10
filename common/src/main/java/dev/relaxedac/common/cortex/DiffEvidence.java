package dev.relaxedac.common.cortex;

/**
 * Differential hit counter: hits in an "exposed" condition (e.g. rotation segments while engaging a
 * target) versus a baseline condition of the same player (segments without a target). The null rate
 * for the exposed condition is the player's own baseline rate (its 99.95% Wilson upper bound, floored),
 * which makes the test robust to input devices that are simply unusual (controllers, trackpads, zoom
 * mods, cinematic camera): they are unusual in both conditions.
 */
public final class DiffEvidence {
    long trials1, hits1;
    long trials0, hits0;

    public void addExposed(boolean hit) {
        trials1++;
        if (hit) hits1++;
    }

    public void addBaseline(boolean hit) {
        trials0++;
        if (hit) hits0++;
    }

    public long exposedTrials() {
        return trials1;
    }

    public long exposedHits() {
        return hits1;
    }

    public long baselineTrials() {
        return trials0;
    }

    public long baselineHits() {
        return hits0;
    }

    /** Null rate used for the exposed condition. */
    public double nullRate(double floor) {
        return Math.max(floor, CortexStats.wilsonUpper(hits0, trials0, 3.29));
    }

    public double p(double floor, long minBaseline, long minExposed, long minHits) {
        if (trials0 < minBaseline || trials1 < minExposed || hits1 < minHits) return 1;
        return CortexStats.anytimeP(trials1, hits1, nullRate(floor));
    }

    void reset() {
        trials1 = hits1 = trials0 = hits0 = 0;
    }

    DiffEvidence copy() {
        DiffEvidence d = new DiffEvidence();
        d.trials1 = trials1;
        d.hits1 = hits1;
        d.trials0 = trials0;
        d.hits0 = hits0;
        return d;
    }
}
