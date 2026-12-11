package dev.relaxedac.common.util;

/**
 * Numerically stable running moments (Welford / Terriberry). Tracks mean, variance,
 * skewness and excess kurtosis without storing samples. Not thread-safe.
 */
public final class RunningStats {
    private long n;
    private double mean, m2, m3, m4;
    private double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;

    public void add(double x) {
        long n1 = n;
        n++;
        double delta = x - mean;
        double deltaN = delta / n;
        double deltaN2 = deltaN * deltaN;
        double term1 = delta * deltaN * n1;
        mean += deltaN;
        m4 += term1 * deltaN2 * (n * n - 3 * n + 3) + 6 * deltaN2 * m2 - 4 * deltaN * m3;
        m3 += term1 * deltaN * (n - 2) - 3 * deltaN * m2;
        m2 += term1;
        if (x < min) min = x;
        if (x > max) max = x;
    }

    public void merge(RunningStats o) {
        if (o.n == 0) return;
        if (n == 0) { copyFrom(o); return; }
        long nA = n, nB = o.n, nX = nA + nB;
        double delta = o.mean - mean, delta2 = delta * delta, delta3 = delta * delta2, delta4 = delta2 * delta2;
        double newMean = (nA * mean + nB * o.mean) / nX;
        double newM2 = m2 + o.m2 + delta2 * nA * nB / nX;
        double newM3 = m3 + o.m3 + delta3 * nA * nB * (nA - nB) / ((double) nX * nX)
                + 3.0 * delta * (nA * o.m2 - nB * m2) / nX;
        double newM4 = m4 + o.m4 + delta4 * nA * nB * (nA * nA - nA * nB + nB * nB) / ((double) nX * nX * nX)
                + 6.0 * delta2 * (nA * nA * o.m2 + nB * nB * m2) / ((double) nX * nX)
                + 4.0 * delta * (nA * o.m3 - nB * m3) / nX;
        n = nX; mean = newMean; m2 = newM2; m3 = newM3; m4 = newM4;
        min = Math.min(min, o.min); max = Math.max(max, o.max);
    }

    private void copyFrom(RunningStats o) {
        n = o.n; mean = o.mean; m2 = o.m2; m3 = o.m3; m4 = o.m4; min = o.min; max = o.max;
    }

    public void reset() { n = 0; mean = m2 = m3 = m4 = 0; min = Double.POSITIVE_INFINITY; max = Double.NEGATIVE_INFINITY; }
    public long count() { return n; }
    public double mean() { return mean; }
    public double variance() { return n > 1 ? m2 / (n - 1) : 0; }
    public double stdDev() { return Math.sqrt(variance()); }
    public double skewness() { return n > 2 && m2 > 0 ? Math.sqrt(n) * m3 / Math.pow(m2, 1.5) : 0; }
    public double kurtosis() { return n > 3 && m2 > 0 ? n * m4 / (m2 * m2) - 3.0 : 0; }
    public double min() { return n == 0 ? 0 : min; }
    public double max() { return n == 0 ? 0 : max; }

    /** z-score of a value relative to this distribution (0 when undefined). */
    public double z(double x) {
        double sd = stdDev();
        return sd > 1e-12 ? (x - mean) / sd : 0;
    }

    public double[] toArray() { return new double[]{n, mean, m2, m3, m4, min, max}; }

    /** Whether a serialised array is usable: 7 finite values, a non-negative count and variance sum. */
    public static boolean valid(double[] a) {
        if (a == null || a.length < 7) return false;
        for (int i = 0; i < 7; i++) if (!Double.isFinite(a[i])) return false;
        return a[0] >= 0 && a[2] >= 0 && (a[0] == 0 || a[5] <= a[6]);
    }

    public static RunningStats fromArray(double[] a) {
        RunningStats s = new RunningStats();
        if (a == null || a.length < 7) return s;
        s.n = (long) a[0]; s.mean = a[1]; s.m2 = a[2]; s.m3 = a[3]; s.m4 = a[4]; s.min = a[5]; s.max = a[6];
        return s;
    }
}
