package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.StatMath;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * Online logistic-regression combiner. Turns per-detector evidence (−log10 p) and a few supporting
 * features into one probability that the player cheats. Starts from hand-set prior weights, so it works
 * before any training; staff verdicts nudge it with bounded SGD.
 *
 * <p>Safety: the model can never create a finding by itself — every detector also needs its own
 * statistical gate ({@link CortexConfig#flagP}). Each update moves each weight by at most
 * {@link CortexConfig#maxWeightStep}, pulls weights back toward their priors, and keeps them inside hard
 * bounds, so one wrong verdict cannot wreck it. Thread-safe: reads are lock-free on an immutable weight
 * snapshot, training is synchronised (copy-on-write).
 */
public final class CortexModel {
    public static final String[] FEATURES = {
            "bias",
            "ev.xray", "ev.autoclicker", "ev.aim", "ev.autofish", "ev.bot", "ev.edgejump", "ev.freecam",
            "xray.rateZ", "xray.regularity", "xray.beeline", "bot.activity", "aim.constVel", "aim.hitboxMiss",
            "ev.killaura", "ev.crystalaura"};
    public static final int SIZE = FEATURES.length;
    /** Index of the first per-detector evidence feature; detectors added later are appended (see {@link #evIndex}). */
    public static final int EV_OFFSET = 1;
    /** Detectors with ordinal below this sit at EV_OFFSET + ordinal; later ones at the end (saved models stay valid). */
    private static final int LEGACY_DETECTORS = 7;
    private static final int LATE_EV_OFFSET = 14;

    /** Feature index of the evidence of a detector. */
    public static int evIndex(Detector d) {
        int o = d.ordinal();
        return o < LEGACY_DETECTORS ? EV_OFFSET + o : LATE_EV_OFFSET + o - LEGACY_DETECTORS;
    }

    private static final double[] PRIOR = {
            -4.0,
            5.0, 5.0, 5.0, 5.0, 5.0, 5.0, 5.0,
            0.6, -0.6, 0.6, 0.5, 0.4, 1.0,
            5.0, 5.0};
    private static final double[] MIN = {
            -8.0,
            2.5, 2.5, 2.5, 2.5, 2.5, 2.5, 2.5,
            -1.0, -2.0, -1.0, -1.0, -1.0, -1.0,
            2.5, 2.5};
    private static final double[] MAX = {
            -2.0,
            9.0, 9.0, 9.0, 9.0, 9.0, 9.0, 9.0,
            2.0, 1.0, 2.0, 1.5, 1.5, 3.0,
            9.0, 9.0};

    private volatile double[] weights = PRIOR.clone();
    private volatile long updates;

    public double predict(double[] x) {
        double[] w = weights;
        double z = 0;
        for (int i = 0; i < SIZE; i++) z += w[i] * x[i];
        return StatMath.logistic(z);
    }

    /** One bounded SGD step on the log-loss for a labelled feature vector. */
    public synchronized void train(double[] x, boolean cheating, CortexConfig cfg) {
        double[] w = weights.clone();
        double z = 0;
        for (int i = 0; i < SIZE; i++) z += w[i] * x[i];
        double err = (cheating ? 1 : 0) - StatMath.logistic(z);
        for (int i = 0; i < SIZE; i++) {
            double step = cfg.learningRate * err * x[i] - cfg.weightPull * (w[i] - PRIOR[i]);
            step = StatMath.clamp(step, -cfg.maxWeightStep, cfg.maxWeightStep);
            w[i] = StatMath.clamp(w[i] + step, MIN[i], MAX[i]);
        }
        weights = w;
        updates++;
    }

    public double[] weights() {
        return weights.clone();
    }

    public static double[] priorWeights() {
        return PRIOR.clone();
    }

    public long updates() {
        return updates;
    }

    public synchronized void reset() {
        weights = PRIOR.clone();
        updates = 0;
    }

    synchronized void write(DataOutputStream out) throws IOException {
        out.writeInt(SIZE);
        for (double v : weights) out.writeDouble(v);
        out.writeLong(updates);
    }

    synchronized void read(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 1024) throw new IOException("corrupt model size " + n);
        double[] w = PRIOR.clone();
        for (int i = 0; i < n; i++) {
            double v = in.readDouble();
            if (i < SIZE && Double.isFinite(v)) w[i] = StatMath.clamp(v, MIN[i], MAX[i]);
        }
        long u = in.readLong();
        weights = w;
        updates = u;
    }

    @Override
    public String toString() {
        return "CortexModel" + Arrays.toString(weights);
    }
}
