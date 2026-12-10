package dev.relaxedac.common.util;

import java.util.Arrays;

/** Small statistics toolkit used by checks and Cortex. */
public final class StatMath {
    private StatMath() {
    }

    /** Greatest common divisor of two positive doubles, tolerant to float noise. */
    public static double gcd(double a, double b) {
        a = Math.abs(a); b = Math.abs(b);
        if (a < b) { double t = a; a = b; b = t; }
        int guard = 0;
        while (b > 1e-4 && guard++ < 64) {
            double t = a - Math.floor(a / b) * b;
            a = b;
            b = t;
        }
        return a;
    }

    public static double median(double[] values) {
        if (values.length == 0) return 0;
        double[] c = values.clone();
        Arrays.sort(c);
        int m = c.length / 2;
        return c.length % 2 == 0 ? (c[m - 1] + c[m]) / 2 : c[m];
    }

    /** Shannon entropy (bits) of values bucketed into bins of the given width. */
    public static double entropy(double[] values, double binWidth) {
        if (values.length == 0) return 0;
        java.util.HashMap<Long, Integer> bins = new java.util.HashMap<>();
        for (double v : values) bins.merge(Math.round(v / binWidth), 1, Integer::sum);
        double h = 0;
        for (int c : bins.values()) {
            double p = (double) c / values.length;
            h -= p * (Math.log(p) / Math.log(2));
        }
        return h;
    }

    /** Fraction of adjacent equal values (within eps) — robotic repetition indicator. */
    public static double duplicateRatio(double[] values, double eps) {
        if (values.length < 2) return 0;
        int dup = 0;
        for (int i = 1; i < values.length; i++) if (Math.abs(values[i] - values[i - 1]) <= eps) dup++;
        return (double) dup / (values.length - 1);
    }

    /** Lag-1 autocorrelation. */
    public static double autocorrelation(double[] v) {
        int n = v.length;
        if (n < 3) return 0;
        double mean = 0;
        for (double x : v) mean += x;
        mean /= n;
        double num = 0, den = 0;
        for (int i = 0; i < n; i++) {
            double d = v[i] - mean;
            den += d * d;
            if (i > 0) num += d * (v[i - 1] - mean);
        }
        return den == 0 ? 0 : num / den;
    }

    /** Upper-tail chi-square survival function for even degrees of freedom (exact). */
    public static double chiSquareSurvivalEvenDf(double x, int df) {
        if (df % 2 != 0) throw new IllegalArgumentException("df must be even");
        if (x <= 0) return 1.0;
        double log = logChiSquareSurvivalEvenDf(x, df);
        // never return exactly 0: callers divide and take logs; the smallest normal double is "beyond doubt"
        return Math.min(1.0, Math.max(Double.MIN_NORMAL, Math.exp(log)));
    }

    /**
     * Natural log of the even-df chi-square survival function, computed in log space so very strong
     * evidence (x in the thousands) does not underflow: S = e^{-m} * sum_{i<k} m^i / i!, m = x/2.
     */
    public static double logChiSquareSurvivalEvenDf(double x, int df) {
        if (x <= 0) return 0.0;
        double m = x / 2.0;
        double logM = Math.log(m);
        int k = df / 2;
        double logTerm = 0.0; // i = 0: log(1)
        double maxLog = 0.0;
        double[] logs = new double[k];
        for (int i = 0; i < k; i++) {
            if (i > 0) logTerm += logM - Math.log(i);
            logs[i] = logTerm;
            if (logTerm > maxLog || i == 0) maxLog = Math.max(maxLog, logTerm);
        }
        double acc = 0.0;
        for (double l : logs) acc += Math.exp(l - maxLog);
        return Math.min(0.0, -m + maxLog + Math.log(acc));
    }

    /** Fisher's method: combine independent p-values into one. */
    public static double fisher(double sumNegTwoLnP, int k) {
        if (k <= 0) return 1.0;
        return chiSquareSurvivalEvenDf(sumNegTwoLnP, 2 * k);
    }

    public static double logistic(double x) {
        if (x >= 0) { double e = Math.exp(-x); return 1 / (1 + e); }
        double e = Math.exp(x);
        return e / (1 + e);
    }

    public static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
