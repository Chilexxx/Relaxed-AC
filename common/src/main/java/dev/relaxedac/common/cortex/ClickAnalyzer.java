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
 *   <li>phase-locked: within every burst of 16+ clicks the cumulative tick index stays within a band of
 *       {@link CortexConfig#clickLockBand} ticks around its fitted straight line (a fixed-period clock), and
 *       there is no pause;</li>
 * </ol>
 * A third, separate test covers human-model clickers (butterfly, jitter): windows with no double click, no
 * pause and a flat tempo (dispersion index &le; {@link CortexConfig#clickDispersionMax}). A steady person can
 * produce those too, so this test is judged only against the rate the server's own players show (population
 * mean + {@link CortexConfig#populationSdMult}·sd, never below {@link CortexConfig#clickEvenNullRate}) and stays
 * silent until {@link CortexConfig#clickEvenMinPlayers} players have been measured.
 * Evidence is the per-player rate of machine-like windows against the composite null rate
 * {@link CortexConfig#clickNullRate} (anytime-valid mixture e-process).
 */
final class ClickAnalyzer extends Analyzer {
    static final String KEY = "click.machine";
    static final String EVEN = "click.even";
    private long lastTick = Long.MIN_VALUE;
    private int[] window = new int[100];
    /** Whether a delay is the first one after a burst gap (its burst's phase is unrelated to the one before). */
    private boolean[] burstStart = new boolean[100];
    private boolean newBurst = true;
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
            burstStart = new boolean[window.length];
            size = 0;
        }
        if (lastTick != Long.MIN_VALUE) {
            long d = clientTick - lastTick;
            if (d < 0 || d > cfg.clickBurstGapTicks) {
                newBurst = true;
            } else {
                burstStart[size] = newBurst || size == 0;
                newBurst = false;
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
        // phase lock: within each burst of at least LOCK_MIN_RUN delays, the cumulative tick index stays in a
        // narrow band around its least-squares straight line (a fixed-period clock, tick-quantised). Bursts are
        // judged apart: the pause between two bursts shifts the phase. Every judged burst must be locked and
        // judged bursts must cover most of the window.
        double band = 0;
        int covered = 0;
        for (int start = 0; start < n; ) {
            int end = start + 1;
            while (end < n && !burstStart[end]) end++;
            if (end - start >= LOCK_MIN_RUN) {
                band = Math.max(band, lockBand(start, end));
                covered += end - start;
            }
            start = end;
        }
        if (covered < n * 0.6) band = Double.POSITIVE_INFINITY;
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
        boolean machine = constant || locked;
        profile().bern(KEY).add(machine);
        // even tempo: judged against how often this server's own players produce it (see evaluate)
        boolean even = zeros == 0 && pauses == 0 && dispersion <= cfg.clickDispersionMax;
        profile().bern(EVEN).add(even);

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
                + (machine ? " → machine-like (" + (constant ? "constant" : "") + (constant && locked ? " " : "")
                + (locked ? "phase-locked" : "") + ")" : " → human-like") + (even ? " (even tempo)" : "");
        owner.check(this);
    }

    private static final int LOCK_MIN_RUN = 16;

    /** Spread of the cumulative tick index of delays [from, to) around its least-squares line. */
    private double lockBand(int from, int to) {
        int m = to - from + 1; // points 0..len, the first at cumulative 0
        double sx = 0, sy = 0, sxx = 0, sxy = 0, cum = 0;
        for (int k = 0; k < m; k++) {
            if (k > 0) cum += window[from + k - 1];
            sx += k;
            sy += cum;
            sxx += (double) k * k;
            sxy += k * cum;
        }
        double den = m * sxx - sx * sx;
        double slope = den == 0 ? 0 : (m * sxy - sx * sy) / den;
        double icpt = (sy - slope * sx) / m;
        double minR = Double.POSITIVE_INFINITY, maxR = Double.NEGATIVE_INFINITY;
        cum = 0;
        for (int k = 0; k < m; k++) {
            if (k > 0) cum += window[from + k - 1];
            double r = cum - (icpt + slope * k);
            minR = Math.min(minR, r);
            maxR = Math.max(maxR, r);
        }
        return maxR - minR;
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest t = owner.bernTest(KEY, cfg.clickNullRate, cfg.clickMinWindows, cfg.clickMinHits);
        SubTest c = owner.bernTest(CADENCE, cfg.cadenceNullRate, cfg.cadenceMinRuns, cfg.cadenceMinRuns);
        // even tempo only counts once the server knows how evenly its real players click: until then it would
        // be a guess about humans, and a steady human must never be flagged on a guess
        long calibrated = owner.populationPlayers(EVEN);
        boolean evenOn = calibrated >= cfg.clickEvenMinPlayers;
        SubTest e = evenOn ? owner.bernTest(EVEN, cfg.clickEvenNullRate, cfg.clickEvenMinWindows, cfg.clickEvenMinHits,
                cfg.clickEvenMinPlayers) : null;
        boolean any = t.trials() > 0 || c.trials() > 0 || e != null && e.trials() > 0;
        if (!any) return Evaluation.NONE;
        int family = 1 + (c.trials() > 0 ? 1 : 0) + (e != null ? 1 : 0);
        SubTest best = t;
        String why = "machine-like click windows " + t.describe() + "; " + lastWindow;
        if (c.trials() > 0 && c.p() < best.p()) {
            best = c;
            why = "clock-timed attack runs " + c.describe() + "; " + lastCadence;
        }
        if (e != null && e.trials() > 0 && e.p() < best.p()) {
            best = e;
            why = "even-tempo click windows " + e.describe() + " (null set by " + calibrated + " players); " + lastWindow;
        }
        if (e == null) {
            why += " [even-tempo test waiting: " + calibrated + "/" + cfg.clickEvenMinPlayers + " players measured]";
        }
        return new Evaluation(Math.min(1.0, best.p() * family), true, why);
    }
}
