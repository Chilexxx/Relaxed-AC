package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.StatMath;

import java.util.Arrays;

/**
 * Numerical routines used by Cortex. Everything is computed in log space where tails get small,
 * because Cortex deals in p-values down to 1e-30 and below.
 */
public final class CortexStats {
    private static final double LN10 = Math.log(10);
    private static final double[] LANCZOS = {
            0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313,
            -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6,
            1.5056327351493116e-7};

    private CortexStats() {
    }

    /** ln Γ(x) for x &gt; 0 (Lanczos, g = 7; ~15 significant digits). */
    public static double logGamma(double x) {
        if (x < 0.5) return Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - logGamma(1 - x);
        x -= 1;
        double a = LANCZOS[0];
        double t = x + 7.5;
        for (int i = 1; i < 9; i++) a += LANCZOS[i] / (x + i);
        return 0.5 * Math.log(2 * Math.PI) + (x + 0.5) * Math.log(t) - t + Math.log(a);
    }

    public static double logBeta(double a, double b) {
        return logGamma(a) + logGamma(b) - logGamma(a + b);
    }

    /** ln of the regularized incomplete beta function I_x(a, b). */
    public static double logBetaInc(double a, double b, double x) {
        if (x <= 0) return Double.NEGATIVE_INFINITY;
        if (x >= 1) return 0;
        double lbt = a * Math.log(x) + b * Math.log1p(-x) - logBeta(a, b);
        if (x < (a + 1) / (a + b + 2)) {
            return lbt + Math.log(betaContinuedFraction(a, b, x)) - Math.log(a);
        }
        double complement = Math.exp(lbt + Math.log(betaContinuedFraction(b, a, 1 - x)) - Math.log(b));
        return complement >= 1 ? Double.NEGATIVE_INFINITY : Math.log1p(-complement);
    }

    private static double betaContinuedFraction(double a, double b, double x) {
        final double fpmin = 1e-300;
        double qab = a + b, qap = a + 1, qam = a - 1;
        double c = 1, d = 1 - qab * x / qap;
        if (Math.abs(d) < fpmin) d = fpmin;
        d = 1 / d;
        double h = d;
        for (int m = 1; m <= 20_000; m++) {
            int m2 = 2 * m;
            double aa = m * (b - m) * x / ((qam + m2) * (a + m2));
            d = 1 + aa * d;
            if (Math.abs(d) < fpmin) d = fpmin;
            c = 1 + aa / c;
            if (Math.abs(c) < fpmin) c = fpmin;
            d = 1 / d;
            h *= d * c;
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2));
            d = 1 + aa * d;
            if (Math.abs(d) < fpmin) d = fpmin;
            c = 1 + aa / c;
            if (Math.abs(c) < fpmin) c = fpmin;
            d = 1 / d;
            double del = d * c;
            h *= del;
            if (Math.abs(del - 1) < 1e-15) break;
        }
        return h;
    }

    /** Exact binomial upper tail P(X &ge; k) for X ~ Bin(n, p). */
    public static double binomialUpperTail(long n, long k, double p) {
        if (k <= 0) return 1;
        if (k > n) return 0;
        if (p <= 0) return 0;
        if (p >= 1) return 1;
        return Math.exp(logBetaInc(k, n - k + 1, p));
    }

    /**
     * ln of the mixture likelihood-ratio e-process for "hit rate &gt; r0" after {@code k} hits in
     * {@code n} Bernoulli trials (uniform mixing prior on (r0, 1]). Under the composite null
     * "conditional hit probability &le; r0 at every trial" this is a non-negative supermartingale,
     * so by Ville's inequality P(ever &ge; 1/α) &le; α: it can be checked after every trial
     * without inflating the false-positive rate.
     */
    public static double logMixtureE(long n, long k, double r0) {
        if (n <= 0) return 0;
        r0 = StatMath.clamp(r0, 1e-9, 1 - 1e-9);
        double lb = logBeta(k + 1, n - k + 1);
        double tail = logBetaInc(n - k + 1, k + 1, 1 - r0); // P(Beta(k+1, n-k+1) > r0)
        return lb + tail - Math.log1p(-r0) - k * Math.log(r0) - (n - k) * Math.log1p(-r0);
    }

    /** Anytime-valid p-value: min(1, 1/E) for the mixture e-process above. */
    public static double anytimeP(long n, long k, double r0) {
        double le = logMixtureE(n, k, r0);
        return le <= 0 ? 1 : Math.exp(-le);
    }

    /** Wilson score upper bound for a binomial proportion (z = 3.29 → one-sided 99.95%). */
    public static double wilsonUpper(long k, long n, double z) {
        if (n <= 0) return 1;
        double ph = (double) k / n;
        double z2 = z * z;
        double centre = ph + z2 / (2.0 * n);
        double margin = z * Math.sqrt(ph * (1 - ph) / n + z2 / (4.0 * n * n));
        return Math.min(1, (centre + margin) / (1 + z2 / n));
    }

    /** Standard normal upper tail P(Z &gt; z). */
    public static double normalSurvival(double z) {
        return 0.5 * erfc(z / Math.sqrt(2));
    }

    /** Complementary error function (Numerical Recipes erfcc, |rel err| &lt; 1.2e-7). */
    public static double erfc(double x) {
        double z = Math.abs(x);
        double t = 1 / (1 + 0.5 * z);
        double r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418
                + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587
                + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? r : 2 - r;
    }

    /**
     * ln P(χ²(2k) &gt; x): Fisher's combined p-value in log space. {@link StatMath#fisher} sums
     * {@code e^{-x/2}·(x/2)^i/i!} in linear space, which underflows to 0 once x/2 &gt; ~745 —
     * i.e. it would report p = 0 for a long-lived honest player with ~750+ sessions. This version
     * is exact for any size.
     */
    public static double logFisherSurvival(double sumNegTwoLnP, int k) {
        if (k <= 0 || sumNegTwoLnP <= 0) return 0;
        double m = sumNegTwoLnP / 2;
        double lm = Math.log(m);
        double max = Double.NEGATIVE_INFINITY;
        double[] terms = new double[k];
        for (int i = 0; i < k; i++) {
            terms[i] = -m + i * lm - logGamma(i + 1);
            if (terms[i] > max) max = terms[i];
        }
        double s = 0;
        for (double t : terms) s += Math.exp(t - max);
        return Math.min(0, max + Math.log(s));
    }

    /** Fisher's combined p-value; uses {@link StatMath#fisher} where it is numerically safe. */
    public static double fisherP(double sumNegTwoLnP, int k) {
        if (k <= 0) return 1;
        if (sumNegTwoLnP < 1200) return StatMath.fisher(sumNegTwoLnP, k);
        return Math.exp(logFisherSurvival(sumNegTwoLnP, k));
    }

    /** -log10(p), clamped to [0, max]; 0 for p &ge; 1. */
    public static double evidence(double p, double max) {
        if (!(p < 1)) return 0;
        if (p <= 0) return max;
        return Math.min(max, -Math.log(p) / LN10);
    }

    /** Calibrates a p-value into an e-value: e = κ·p^(κ-1), E[e] = 1 under a uniform p. */
    public static double logCalibratedE(double p, double kappa) {
        p = Math.max(p, 1e-300);
        return Math.log(kappa) + (kappa - 1) * Math.log(p);
    }

    /** Robust standard deviation estimate: 1.4826 · median(|x - median(x)|). */
    public static double robustSd(double[] v, int len) {
        if (len < 2) return 0;
        double[] c = Arrays.copyOf(v, len);
        double med = StatMath.median(c);
        for (int i = 0; i < len; i++) c[i] = Math.abs(c[i] - med);
        return 1.4826 * StatMath.median(c);
    }

    public static double medianOf(double[] v, int len) {
        return StatMath.median(Arrays.copyOf(v, len));
    }

    public static String fmtP(double p) {
        if (p >= 0.01) return String.format(java.util.Locale.ROOT, "%.3f", p);
        if (p <= 0) return "<1e-300";
        return String.format(java.util.Locale.ROOT, "%.2e", p);
    }

    public static String f2(double v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    public static String f1(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }
}
