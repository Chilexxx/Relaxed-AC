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
    /** Network-wide merged view from the proxy (every zone's players), or empty. */
    private volatile Map<String, RunningStats> network = Map.of();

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
                // a floor on the spread: 100 identical values (a rate of 0, say) would otherwise lock it for good
                double sd = Math.max(s.stdDev(), Math.max(1.0E-3, Math.abs(s.mean()) * 0.05));
                value = Math.max(s.mean() - 6 * sd, Math.min(s.mean() + 6 * sd, value));
            }
            s.add(value);
        }
    }

    public Snapshot snapshot(String key) {
        RunningStats s = stats.get(key);
        Snapshot local;
        if (s == null) {
            local = new Snapshot(0, 0, 0);
        } else {
            synchronized (s) {
                local = new Snapshot(s.count(), s.mean(), s.stdDev());
            }
        }
        RunningStats n = network.get(key);
        if (n != null && n.count() > local.n()) return new Snapshot(n.count(), n.mean(), n.stdDev());
        return local;
    }

    // ------------------------------------------------------------------ network-wide calibration

    /** This zone's own table, compressed, for the proxy. */
    public byte[] exportLocal() {
        Map<String, double[]> copy = new TreeMap<>();
        for (Map.Entry<String, RunningStats> e : stats.entrySet()) {
            synchronized (e.getValue()) {
                copy.put(e.getKey(), e.getValue().toArray());
            }
        }
        return compress(copy);
    }

    /** Installs the network-wide table merged by the proxy. Never lowers anything below local data. */
    public void setNetwork(byte[] merged) throws IOException {
        Map<String, double[]> raw = decompress(merged);
        Map<String, RunningStats> view = new java.util.HashMap<>();
        raw.forEach((k, v) -> view.put(k, RunningStats.fromArray(v)));
        network = Map.copyOf(view);
    }

    public int networkSize() { return network.size(); }

    /** Proxy side: merges the tables of every zone (exact parallel merge of the running moments). */
    public static byte[] mergeTables(java.util.Collection<byte[]> tables) throws IOException {
        Map<String, RunningStats> merged = new TreeMap<>();
        for (byte[] t : tables) {
            for (Map.Entry<String, double[]> e : decompress(t).entrySet()) {
                merged.computeIfAbsent(e.getKey(), k -> new RunningStats()).merge(RunningStats.fromArray(e.getValue()));
            }
        }
        Map<String, double[]> out = new TreeMap<>();
        merged.forEach((k, v) -> out.put(k, v.toArray()));
        return compress(out);
    }

    private static byte[] compress(Map<String, double[]> table) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new java.util.zip.DeflaterOutputStream(bos))) {
                out.writeInt(table.size());
                for (Map.Entry<String, double[]> e : table.entrySet()) {
                    out.writeUTF(e.getKey());
                    for (double v : e.getValue()) out.writeDouble(v);
                }
            }
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final long MAX_TABLE_BYTES = 16L << 20;

    private static Map<String, double[]> decompress(byte[] data) throws IOException {
        Map<String, double[]> out = new TreeMap<>();
        // bounded inflate: a small forged message must not expand into gigabytes
        java.io.InputStream inflated = new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(data));
        java.io.InputStream bounded = new java.io.FilterInputStream(inflated) {
            private long left = MAX_TABLE_BYTES;

            @Override
            public int read() throws IOException {
                if (left <= 0) throw new IOException("baseline table too large");
                int b = super.read();
                if (b >= 0) left--;
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) throw new IOException("baseline table too large");
                int r = super.read(b, off, (int) Math.min(len, left));
                if (r > 0) left -= r;
                return r;
            }
        };
        try (DataInputStream in = new DataInputStream(bounded)) {
            int n = in.readInt();
            if (n < 0 || n > 100_000) throw new IOException("corrupt baseline table");
            for (int i = 0; i < n; i++) {
                String key = in.readUTF();
                double[] a = new double[7];
                for (int j = 0; j < 7; j++) a[j] = in.readDouble();
                if (RunningStats.valid(a)) out.put(key, a);
            }
        }
        return out;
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
            if (RunningStats.valid(a)) loaded.put(key, RunningStats.fromArray(a));
        }
        stats.clear();
        stats.putAll(loaded);
    }
}
