package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.RunningStats;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Population statistics per feature key, shared by all players (thread-safe). Only players who are not
 * suspected feed it ({@link PlayerCortex} enforces that), and once a baseline has 100 samples new values
 * are winsorised to mean ± 6 sd, so a single extreme player cannot drag it.
 *
 * <p>Two kinds of keys exist: window/session features ({@code click.cps}, {@code xray.rate.OVERWORLD.-4})
 * used for z-scores in explanations and model inputs, and {@code rate.<subtest>} — per-player long-run hit
 * rates used to <b>raise</b> (never lower) the null rates of the Bernoulli tests.
 */
public final class PopulationBaselines {
    private final ConcurrentHashMap<String, RunningStats> stats = new ConcurrentHashMap<>();

    /** Immutable view of one baseline. */
    public record Snapshot(long n, double mean, double sd) {
        public double z(double x) {
            return sd > 1e-12 ? (x - mean) / sd : 0;
        }
    }

    public void observe(String key, double value) {
        if (!Double.isFinite(value)) return;
        RunningStats s = stats.computeIfAbsent(key, k -> new RunningStats());
        synchronized (s) {
            if (s.count() >= 100) {
                double sd = s.stdDev();
                value = Math.max(s.mean() - 6 * sd, Math.min(s.mean() + 6 * sd, value));
            }
            s.add(value);
        }
    }

    public Snapshot snapshot(String key) {
        RunningStats s = stats.get(key);
        if (s == null) return new Snapshot(0, 0, 0);
        synchronized (s) {
            return new Snapshot(s.count(), s.mean(), s.stdDev());
        }
    }

    /**
     * Null hit rate for a Bernoulli sub-test: the prior, raised to (population mean + sdMult·sd) of
     * per-player rates once at least {@code minPlayers} players contributed. Capped at 0.95.
     */
    public double adaptiveNullRate(String subtest, double prior, int minPlayers, double sdMult) {
        Snapshot s = snapshot("rate." + subtest);
        if (s.n() < minPlayers) return prior;
        return Math.max(prior, Math.min(0.95, s.mean() + sdMult * s.sd()));
    }

    public int size() {
        return stats.size();
    }

    public void clear() {
        stats.clear();
    }

    void write(DataOutputStream out) throws IOException {
        Map<String, double[]> copy = new TreeMap<>();
        for (Map.Entry<String, RunningStats> e : stats.entrySet()) {
            synchronized (e.getValue()) {
                copy.put(e.getKey(), e.getValue().toArray());
            }
        }
        out.writeInt(copy.size());
        for (Map.Entry<String, double[]> e : copy.entrySet()) {
            out.writeUTF(e.getKey());
            for (double v : e.getValue()) out.writeDouble(v);
        }
    }

    void read(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 100_000) throw new IOException("corrupt baseline count " + n);
        Map<String, RunningStats> loaded = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            String key = in.readUTF();
            double[] a = new double[7];
            for (int j = 0; j < 7; j++) a[j] = in.readDouble();
            loaded.put(key, RunningStats.fromArray(a));
        }
        stats.clear();
        stats.putAll(loaded);
    }
}
