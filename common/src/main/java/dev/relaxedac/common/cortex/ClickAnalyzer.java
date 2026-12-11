package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.RunningStats;
import dev.relaxedac.common.util.StatMath;

/**
 * Autoclicker analysis on click delays measured in <b>client ticks</b>. Vanilla processes clicks in the
 * client tick loop, so the server only ever sees tick-quantised timing; millisecond statistics would mostly
 * measure network jitter. Delays are collected from click bursts (gaps &gt; {@link CortexConfig#clickBurstGapTicks}
 * end a burst) into windows of {@link CortexConfig#clickWindow} delays.
 *
 * <p>A window is "machine-like" if it shows one of three tells, each something human clicking practically
 * never produces over ~100 clicks:
 * <ol>
 *   <li>constant: delay SD &le; {@link CortexConfig#clickConstSd} ticks;</li>
 *   <li>phase-locked: the cumulative tick index stays within a band of {@link CortexConfig#clickLockBand}
 *       ticks around a straight line (a fixed-period clock) and there is no pause;</li>
 *   <li>synthetic jitter: no double clicks, no pauses and a tempo dispersion index &le;
 *       {@link CortexConfig#clickDispersionMax} — i.i.d. bounded noise, where humans drift in tempo between
 *       and within bursts and produce occasional double clicks and hesitations.</li>
 * </ol>
 * Evidence is the per-player rate of machine-like windows against the composite null rate
 * {@link CortexConfig#clickNullRate} (anytime-valid mixture e-process).
 */
final class ClickAnalyzer extends Analyzer {
    static final String KEY = "click.machine";
    private long lastTick = Long.MIN_VALUE;
    private int[] window = new int[100];
    private int size;
    private String lastWindow = "";
    static final String CADENCE = "click.cadence";
    private long lastAttack = Long.MIN_VALUE;
    private long cadenceGap;
    private long lastCadenceGap;
    private int cadenceCount;
    private boolean cadenceSame;
    private String lastCadence = "";

    ClickAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.AUTO_CLICKER;
    }

    void onSwing(long clientTick) {
        CortexConfig cfg = cfg();
        if (window.length != cfg.clickWindow) {
            window = new int[Math.max(20, cfg.clickWindow)];
            size = 0;
        }
        if (lastTick != Long.MIN_VALUE) {
            long d = clientTick - lastTick;
            if (d >= 0 && d <= cfg.clickBurstGapTicks) {
                window[size++] = (int) d;
                if (size == window.length) {
                    processWindow(cfg);
                    size = 0;
                }
            }
        }
        if (clientTick >= lastTick || lastTick == Long.MIN_VALUE) lastTick = clientTick;
    }

    /**
     * Attacks timed by a clock: runs of {@link CortexConfig#cadenceRun} attack-to-attack gaps, each between
     * {@link CortexConfig#cadenceMinGap} and {@link CortexConfig#cadenceMaxGap} client ticks (slower than
     * spam clicking, which the windows above judge), that are all the very same number of ticks. That is an
     * aura hitting on the weapon cooldown; a person timing hits varies by a tick now and then.
     */
    void onAttack(long clientTick) {
        CortexConfig cfg = cfg();
        if (lastAttack != Long.MIN_VALUE && clientTick > lastAttack) {
            long g = clientTick - lastAttack;
            // the first hit of an engagement (a gap far from the one before) starts a new run: it says
            // nothing about how the hits within the fight are timed
            if (cadenceCount > 0 && Math.abs(g - lastCadenceGap) > cfg.cadenceRestartDiff) cadenceCount = 0;
            boolean restart = lastCadenceGap > 0 && Math.abs(g - lastCadenceGap) > cfg.cadenceRestartDiff;
            lastCadenceGap = g;
            if (restart) {
                // nothing: this gap only opens the run
            } else if (g >= cfg.cadenceMinGap && g <= cfg.cadenceMaxGap) {
                if (cadenceCount == 0) {
                    cadenceGap = g;
                    cadenceSame = true;
                } else if (g != cadenceGap) {
                    cadenceSame = false;
                }
                if (++cadenceCount >= cfg.cadenceRun) {
                    profile().bern(CADENCE).add(cadenceSame);
                    if (cadenceSame) lastCadence = cfg.cadenceRun + " attacks in a row exactly " + cadenceGap + " ticks apart";
                    cadenceCount = 0;
                    owner.check(this);
                }
            } else {
                cadenceCount = 0;
            }
        }
        if (clientTick >= lastAttack || lastAttack == Long.MIN_VALUE) lastAttack = clientTick;
    }

    private void processWindow(CortexConfig cfg) {
        int n = window.length;
        RunningStats rs = new RunningStats();
        double[] d = new double[n];
        for (int i = 0; i < n; i++) {
            d[i] = window[i];
            rs.add(d[i]);
        }
        double mean = rs.mean();
        if (mean <= 0) return;
        double cps = 20.0 / mean;
        if (cps < cfg.clickMinCps) return;
        double sd = rs.stdDev();
        int zeros = 0, pauses = 0;
        long pauseAt = Math.round(mean) + 2;
        for (int v : window) {
            if (v == 0) zeros++;
            if (v >= pauseAt) pauses++;
        }
        // phase lock: residual of the cumulative tick index around the best constant-period line
        double slope = (double) sumOf(window) / n;
        double cum = 0, minR = 0, maxR = 0;
        for (int i = 0; i < n; i++) {
            cum += window[i];
            double r = cum - slope * (i + 1);
            minR = Math.min(minR, r);
            maxR = Math.max(maxR, r);
        }
        double band = maxR - minR;
        // tempo dispersion index over 10 sub-windows (≈1 for i.i.d. delays, larger with tempo drift)
        int sub = 10, per = n / sub;
        double var = rs.variance();
        double dispersion = 0;
        if (var > 1e-12 && per >= 2) {
            RunningStats means = new RunningStats();
            for (int s = 0; s < sub; s++) {
                double m = 0;
                for (int i = s * per; i < (s + 1) * per; i++) m += window[i];
                means.add(m / per);
            }
            dispersion = means.variance() / (var / per);
        }
        double dup = StatMath.duplicateRatio(d, 0.5);
        double entropy = StatMath.entropy(d, 1);
        double ac = StatMath.autocorrelation(d);

        boolean constant = sd <= cfg.clickConstSd;
        boolean locked = band <= cfg.clickLockBand && pauses == 0;
        boolean synthetic = zeros == 0 && pauses == 0 && dispersion <= cfg.clickDispersionMax;
        boolean machine = constant || locked || synthetic;
        profile().bern(KEY).add(machine);

        owner.observeFeature("click.cps", cps);
        owner.observeFeature("click.sdMs", sd * 50);
        owner.observeFeature("click.kurtosis", rs.kurtosis());
        owner.observeFeature("click.dispersion", dispersion);
        owner.observeFeature("click.pauseRate", (double) pauses / n);
        owner.observeFeature("click.doubleRate", (double) zeros / n);

        lastWindow = "last window: " + CortexStats.f1(cps) + " cps, sd " + CortexStats.f1(sd * 50) + "ms, skew "
                + CortexStats.f2(rs.skewness()) + ", kurt " + CortexStats.f2(rs.kurtosis()) + ", dup "
                + CortexStats.f2(dup) + ", entropy " + CortexStats.f2(entropy) + "b, lag1 " + CortexStats.f2(ac)
                + ", pauses " + pauses + ", double-clicks " + zeros + ", phase band " + CortexStats.f2(band)
                + "t, dispersion " + CortexStats.f2(dispersion)
                + (machine ? " → machine-like (" + (constant ? "constant " : "") + (locked ? "phase-locked " : "")
                + (synthetic ? "synthetic-jitter" : "") + ")" : " → human-like");
        owner.check(this);
    }

    private static long sumOf(int[] a) {
        long s = 0;
        for (int v : a) s += v;
        return s;
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest t = owner.bernTest(KEY, cfg.clickNullRate, cfg.clickMinWindows, cfg.clickMinHits);
        SubTest c = owner.bernTest(CADENCE, cfg.cadenceNullRate, cfg.cadenceMinRuns, cfg.cadenceMinRuns);
        if (t.trials() == 0 && c.trials() == 0) return Evaluation.NONE;
        if (c.trials() > 0 && (t.trials() == 0 || c.p() < t.p())) {
            return new Evaluation(Math.min(1.0, c.p() * 2), true, "clock-timed attack runs " + c.describe() + "; " + lastCadence);
        }
        if (c.trials() > 0) return new Evaluation(Math.min(1.0, t.p() * 2), true, "machine-like click windows " + t.describe() + "; " + lastWindow);
        return new Evaluation(t.p(), true, "machine-like click windows " + t.describe() + "; " + lastWindow);
    }
}
