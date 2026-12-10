package dev.relaxedac.common.util;

/** Exponentially weighted moving average with variance. */
public final class Ewma {
    private final double alpha;
    private double mean, var;
    private boolean init;

    public Ewma(double alpha) { this.alpha = alpha; }

    public void add(double x) {
        if (!init) { mean = x; var = 0; init = true; return; }
        double d = x - mean;
        double incr = alpha * d;
        mean += incr;
        var = (1 - alpha) * (var + d * incr);
    }

    public double mean() { return mean; }
    public double stdDev() { return Math.sqrt(var); }
    public boolean initialized() { return init; }
    public void set(double mean, double var) { this.mean = mean; this.var = var; this.init = true; }
    public double variance() { return var; }
}
