package dev.relaxedac.common.cortex;

import java.util.Arrays;

/**
 * Per-tick rotation deltas and the player's mouse-sensitivity grid.
 *
 * <p>Vanilla turns the camera by {@code counts × 1.2·(0.6·s + 0.2)³} degrees (s = sensitivity slider),
 * accumulated in float, so every rotation delta of a mouse player is an integer multiple of one step.
 * The step is estimated directly from the data (no formula needed, so mods with other scalings work):
 * the largest step for which &ge; {@link CortexConfig#aimGridCoherence} of recent pitch deltas lie on the
 * grid. If no such step exists (controllers, trackpads, cinematic camera, Bedrock) the grid is not
 * "coherent" and no off-grid evidence is ever produced for that player.
 */
final class RotationTracker {
    private final double[] samples;
    private int count, next, sinceEstimate;

    boolean has;
    long lastTick;
    float lastYaw, lastPitch;
    /** Raw (unwrapped) yaw delta and pitch delta of the latest update. */
    double dYaw, dPitch;
    boolean forced;
    /** Latest update directly followed the previous tick. */
    boolean consecutive;

    double step = Double.NaN;
    double gridFraction;
    boolean coherent;

    RotationTracker(int capacity) {
        samples = new double[Math.max(64, capacity)];
    }

    /**
     * @param learnGrid whether this tick may feed the sensitivity-grid estimate (false while engaging a target
     *                  or digging, so a cheat's own rotations cannot hide the grid it breaks)
     */
    void update(long tick, float yaw, float pitch, boolean forced, boolean learnGrid, CortexConfig cfg) {
        if (!has) {
            has = true;
            lastTick = tick;
            lastYaw = yaw;
            lastPitch = pitch;
            dYaw = dPitch = 0;
            this.forced = true;
            consecutive = false;
            return;
        }
        consecutive = tick == lastTick + 1;
        dYaw = (double) yaw - lastYaw;
        dPitch = (double) pitch - lastPitch;
        this.forced = forced;
        lastTick = tick;
        float prevPitch = lastPitch;
        lastYaw = yaw;
        lastPitch = pitch;
        if (forced || !learnGrid) return;
        double a = Math.abs(dPitch);
        if (a > 1e-7 && a <= 30 && Math.abs(pitch) < 89.9f && Math.abs(prevPitch) < 89.9f) {
            samples[next] = a;
            next = (next + 1) % samples.length;
            if (count < samples.length) count++;
            if (++sinceEstimate >= 64 && count >= 128) {
                estimate(cfg);
                sinceEstimate = 0;
            }
        }
    }

    static double wrap(double deg) {
        deg %= 360;
        if (deg >= 180) deg -= 360;
        if (deg < -180) deg += 360;
        return deg;
    }

    double yawDelta() {
        return wrap(dYaw);
    }

    double magnitude() {
        return Math.hypot(wrap(dYaw), dPitch);
    }

    /** -1: this tick cannot be tested; 0: on the grid; 1: off the sensitivity grid. */
    int offGridState(CortexConfig cfg) {
        if (!coherent || forced || !consecutive) return -1;
        boolean tested = false;
        boolean off = false;
        if (Math.abs(lastPitch) < 89.9f) {
            int s = residualState(dPitch, cfg);
            if (s >= 0) {
                tested = true;
                off = s == 1;
            }
        }
        if (Math.abs(lastYaw) < 1000) {
            int s = residualState(dYaw, cfg);
            if (s >= 0) {
                tested = true;
                off |= s == 1;
            }
        }
        return tested ? (off ? 1 : 0) : -1;
    }

    private int residualState(double delta, CortexConfig cfg) {
        double n = Math.abs(delta) / step;
        if (n < 0.5 || n > 2000) return -1;
        return Math.abs(n - Math.rint(n)) > cfg.aimGridTolerance ? 1 : 0;
    }

    private void estimate(CortexConfig cfg) {
        double[] s = Arrays.copyOf(samples, count);
        Arrays.sort(s);
        double best = Double.NaN, bestFrac = 0;
        int distinct = 0;
        double prev = -1;
        for (int i = 0; i < s.length && distinct < 12; i++) {
            if (s[i] - prev < 1e-6) continue;
            prev = s[i];
            distinct++;
            for (int m = 1; m <= 4; m++) {
                double f = s[i] / m;
                if (f < 0.003 || (!Double.isNaN(best) && f <= best)) continue;
                double frac = fraction(s, f, cfg.aimGridTolerance * 0.8);
                if (frac >= cfg.aimGridCoherence) {
                    best = f;
                    bestFrac = frac;
                }
            }
        }
        if (Double.isNaN(best)) {
            coherent = false;
            gridFraction = 0;
            return;
        }
        double num = 0, den = 0;
        for (double v : s) {
            double n = Math.rint(v / best);
            if (n < 1 || n > 2000 || Math.abs(v / best - n) > cfg.aimGridTolerance) continue;
            num += n * v;
            den += n * n;
        }
        double refined = den > 0 ? num / den : best;
        double refinedFrac = fraction(s, refined, cfg.aimGridTolerance * 0.8);
        if (refinedFrac >= bestFrac) {
            best = refined;
            bestFrac = refinedFrac;
        }
        step = best;
        gridFraction = bestFrac;
        coherent = bestFrac >= cfg.aimGridCoherence;
    }

    private static double fraction(double[] s, double f, double tol) {
        int tested = 0, ok = 0;
        for (double v : s) {
            double n = v / f;
            if (n > 2000) continue;
            tested++;
            if (Math.abs(n - Math.rint(n)) <= tol) ok++;
        }
        return tested < 32 ? 0 : (double) ok / tested;
    }
}
