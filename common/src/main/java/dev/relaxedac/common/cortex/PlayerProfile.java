package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.RunningStats;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Everything Cortex remembers about one player across sessions: accumulated evidence per sub-test,
 * x-ray Fisher statistics, per-player feature aggregates, VLs and activity. Serialises to a compact
 * binary blob ({@link #toBytes()}, ~1-3 KB). Not thread-safe; owned by its {@link PlayerCortex}. Use
 * {@link PlayerCortex#exportProfile()} to get a detached copy for async saving.
 */
public final class PlayerProfile {
    static final int MAGIC = 0x52435831; // "RCX1"
    static final int VERSION = 2;
    private static final int ACTIVITY_LONGS = 4;

    final UUID player;
    long createdMillis;
    long updatedMillis;
    /** Staff verdict: confirmed cheater. Never feeds population baselines again. */
    boolean confirmedCheater;
    /** Number of staff "not cheating" verdicts. */
    int clears;

    final Map<String, BernoulliEvidence> bernoulli = new TreeMap<>();
    final Map<String, DiffEvidence> diffs = new TreeMap<>();
    final Map<String, RunningStats> features = new TreeMap<>();

    // x-ray: Fisher statistic over all tested sessions (same semantics as NetMessage xrayChiSquare/xrayTrials)
    double xrayFisherSum;
    int xrayTrials;
    /** Upper bound on stored/imported x-ray session counts (far beyond any real player). */
    static final int MAX_XRAY_TRIALS = 100_000;
    /** e-CUSUM log-wealth (ln), floored at 0. */
    double xrayWealth;
    int xrayValuableVeins;
    /** Blind veins of any ore, each counted by its worth against a valuable one (at most 1). */
    double xrayValueVeins;
    int xrayVisibleValuable;
    long xrayBlindBlocks;
    int xraySignificantSessions;
    double xrayMinP = 1;

    final double[] vl = new double[Detector.COUNT];
    final long[] lastFlagMillis = new long[Detector.COUNT];
    final double[] lastFlagP = new double[Detector.COUNT];

    long activityHour0 = -1;
    final long[] activityBits = new long[ACTIVITY_LONGS];

    /** Values imported from the network profile (proxy, already decayed there). */
    double externalSuspicion;
    double externalCombatScore;

    public PlayerProfile(UUID player) {
        this.player = player;
        Arrays.fill(lastFlagP, 1.0);
    }

    public UUID player() {
        return player;
    }

    public boolean confirmedCheater() {
        return confirmedCheater;
    }

    public double xrayChiSquare() {
        return xrayFisherSum;
    }

    public int xrayTrials() {
        return xrayTrials;
    }

    public double vl(Detector d) {
        return vl[d.ordinal()];
    }

    public long updatedMillis() {
        return updatedMillis;
    }

    BernoulliEvidence bern(String key) {
        return bernoulli.computeIfAbsent(key, k -> new BernoulliEvidence());
    }

    DiffEvidence diff(String key) {
        return diffs.computeIfAbsent(key, k -> new DiffEvidence());
    }

    RunningStats feature(String key) {
        return features.computeIfAbsent(key, k -> new RunningStats());
    }

    /** Read-only view of a sub-test counter (null if never used). */
    public BernoulliEvidence bernoulli(String key) {
        return bernoulli.get(key);
    }

    public DiffEvidence differential(String key) {
        return diffs.get(key);
    }

    /** Mean of a per-player feature aggregate, or NaN. */
    public double featureMean(String key) {
        RunningStats s = features.get(key);
        return s == null || s.count() == 0 ? Double.NaN : s.mean();
    }

    // ------------------------------------------------------------------ activity

    void markActive(long wallMillis) {
        long hour = Math.floorDiv(wallMillis, 3_600_000L);
        if (activityHour0 < 0) activityHour0 = hour - 64L * (ACTIVITY_LONGS - 1);
        if (hour < activityHour0) return;
        while (hour >= activityHour0 + 64L * ACTIVITY_LONGS) {
            System.arraycopy(activityBits, 1, activityBits, 0, ACTIVITY_LONGS - 1);
            activityBits[ACTIVITY_LONGS - 1] = 0;
            activityHour0 += 64;
        }
        long off = hour - activityHour0;
        activityBits[(int) (off >>> 6)] |= 1L << (off & 63);
    }

    private boolean activeAt(long hour) {
        if (activityHour0 < 0 || hour < activityHour0 || hour >= activityHour0 + 64L * ACTIVITY_LONGS) return false;
        long off = hour - activityHour0;
        return (activityBits[(int) (off >>> 6)] & (1L << (off & 63))) != 0;
    }

    /** Most active hours in any 24-hour window during the last 72 hours (0..24). */
    public int maxActiveHours24(long nowMillis) {
        long now = Math.floorDiv(nowMillis, 3_600_000L);
        int best = 0;
        for (long end = now; end > now - 48; end--) {
            int c = 0;
            for (long h = end - 23; h <= end; h++) if (activeAt(h)) c++;
            if (c > best) best = c;
        }
        return best;
    }

    // ------------------------------------------------------------------ copy / reset

    public PlayerProfile copy() {
        PlayerProfile p = new PlayerProfile(player);
        p.createdMillis = createdMillis;
        p.updatedMillis = updatedMillis;
        p.confirmedCheater = confirmedCheater;
        p.clears = clears;
        bernoulli.forEach((k, v) -> p.bernoulli.put(k, v.copy()));
        diffs.forEach((k, v) -> p.diffs.put(k, v.copy()));
        features.forEach((k, v) -> p.features.put(k, RunningStats.fromArray(v.toArray())));
        p.xrayFisherSum = xrayFisherSum;
        p.xrayTrials = xrayTrials;
        p.xrayWealth = xrayWealth;
        p.xrayValuableVeins = xrayValuableVeins;
        p.xrayValueVeins = xrayValueVeins;
        p.xrayVisibleValuable = xrayVisibleValuable;
        p.xrayBlindBlocks = xrayBlindBlocks;
        p.xraySignificantSessions = xraySignificantSessions;
        p.xrayMinP = xrayMinP;
        System.arraycopy(vl, 0, p.vl, 0, vl.length);
        System.arraycopy(lastFlagMillis, 0, p.lastFlagMillis, 0, lastFlagMillis.length);
        System.arraycopy(lastFlagP, 0, p.lastFlagP, 0, lastFlagP.length);
        p.activityHour0 = activityHour0;
        System.arraycopy(activityBits, 0, p.activityBits, 0, activityBits.length);
        p.externalSuspicion = externalSuspicion;
        p.externalCombatScore = externalCombatScore;
        return p;
    }

    /**
     * Staff cleared the player: drop accumulated evidence. X-ray trials are kept (their Fisher sum is
     * zeroed) so an older, larger network profile is not re-imported over the cleared one.
     */
    void clearEvidence() {
        bernoulli.values().forEach(BernoulliEvidence::reset);
        diffs.values().forEach(DiffEvidence::reset);
        xrayFisherSum = 0;
        xrayWealth = 0;
        xrayValuableVeins = 0;
        xrayValueVeins = 0;
        xraySignificantSessions = 0;
        xrayMinP = 1;
        Arrays.fill(vl, 0);
        Arrays.fill(lastFlagP, 1.0);
        Arrays.fill(lastFlagMillis, 0);
        externalSuspicion = 0;
        externalCombatScore = 0;
    }

    // ------------------------------------------------------------------ serialisation

    public byte[] toBytes() {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeLong(player.getMostSignificantBits());
            out.writeLong(player.getLeastSignificantBits());
            out.writeLong(createdMillis);
            out.writeLong(updatedMillis);
            out.writeBoolean(confirmedCheater);
            out.writeInt(clears);
            out.writeInt(bernoulli.size());
            for (Map.Entry<String, BernoulliEvidence> e : bernoulli.entrySet()) {
                out.writeUTF(e.getKey());
                out.writeLong(e.getValue().trials);
                out.writeLong(e.getValue().hits);
            }
            out.writeInt(diffs.size());
            for (Map.Entry<String, DiffEvidence> e : diffs.entrySet()) {
                DiffEvidence d = e.getValue();
                out.writeUTF(e.getKey());
                out.writeLong(d.trials1);
                out.writeLong(d.hits1);
                out.writeLong(d.trials0);
                out.writeLong(d.hits0);
            }
            out.writeInt(features.size());
            for (Map.Entry<String, RunningStats> e : features.entrySet()) {
                out.writeUTF(e.getKey());
                for (double v : e.getValue().toArray()) out.writeDouble(v);
            }
            out.writeDouble(xrayFisherSum);
            out.writeInt(xrayTrials);
            out.writeDouble(xrayWealth);
            out.writeInt(xrayValuableVeins);
            out.writeInt(xrayVisibleValuable);
            out.writeLong(xrayBlindBlocks);
            out.writeInt(xraySignificantSessions);
            out.writeDouble(xrayMinP);
            out.writeInt(Detector.COUNT);
            for (int i = 0; i < Detector.COUNT; i++) {
                out.writeDouble(vl[i]);
                out.writeLong(lastFlagMillis[i]);
                out.writeDouble(lastFlagP[i]);
            }
            out.writeLong(activityHour0);
            for (long b : activityBits) out.writeLong(b);
            out.writeDouble(externalSuspicion);
            out.writeDouble(externalCombatScore);
            out.writeDouble(xrayValueVeins);
            out.flush();
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static PlayerProfile fromBytes(byte[] data) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        if (in.readInt() != MAGIC) throw new IOException("not a Cortex profile");
        int version = in.readInt();
        if (version != VERSION && version != 1) throw new IOException("unsupported Cortex profile version " + version);
        PlayerProfile p = new PlayerProfile(new UUID(in.readLong(), in.readLong()));
        p.createdMillis = in.readLong();
        p.updatedMillis = in.readLong();
        p.confirmedCheater = in.readBoolean();
        p.clears = in.readInt();
        int n = checkCount(in.readInt());
        for (int i = 0; i < n; i++) {
            BernoulliEvidence b = new BernoulliEvidence();
            String key = in.readUTF();
            b.trials = Math.max(0, in.readLong());
            b.hits = Math.max(0, Math.min(b.trials, in.readLong()));
            p.bernoulli.put(key, b);
        }
        n = checkCount(in.readInt());
        for (int i = 0; i < n; i++) {
            DiffEvidence d = new DiffEvidence();
            String key = in.readUTF();
            d.trials1 = Math.max(0, in.readLong());
            d.hits1 = Math.max(0, Math.min(d.trials1, in.readLong()));
            d.trials0 = Math.max(0, in.readLong());
            d.hits0 = Math.max(0, Math.min(d.trials0, in.readLong()));
            p.diffs.put(key, d);
        }
        n = checkCount(in.readInt());
        for (int i = 0; i < n; i++) {
            String key = in.readUTF();
            double[] a = new double[7];
            for (int j = 0; j < 7; j++) a[j] = in.readDouble();
            if (RunningStats.valid(a)) p.features.put(key, RunningStats.fromArray(a));
        }
        p.xrayFisherSum = finite(in.readDouble(), 0);
        p.xrayTrials = Math.min(MAX_XRAY_TRIALS, Math.max(0, in.readInt()));
        p.xrayFisherSum = Math.min(p.xrayFisherSum, 16.0 * p.xrayTrials);
        p.xrayWealth = finite(in.readDouble(), 0);
        p.xrayValuableVeins = Math.max(0, in.readInt());
        p.xrayVisibleValuable = Math.max(0, in.readInt());
        p.xrayBlindBlocks = Math.max(0, in.readLong());
        p.xraySignificantSessions = Math.min(p.xrayTrials, Math.max(0, in.readInt()));
        double minP = in.readDouble();
        p.xrayMinP = Double.isFinite(minP) && minP >= 0 && minP <= 1 ? minP : 1;
        int detectors = checkCount(in.readInt());
        for (int i = 0; i < detectors; i++) {
            double v = in.readDouble();
            long t = in.readLong();
            double lp = in.readDouble();
            if (i < Detector.COUNT) {
                p.vl[i] = finite(v, 0);
                p.lastFlagMillis[i] = t;
                p.lastFlagP[i] = Double.isFinite(lp) && lp >= 0 && lp <= 1 ? lp : 1;
            }
        }
        p.activityHour0 = in.readLong();
        for (int i = 0; i < ACTIVITY_LONGS; i++) p.activityBits[i] = in.readLong();
        p.externalSuspicion = Math.min(1, finite(in.readDouble(), 0));
        p.externalCombatScore = finite(in.readDouble(), 0);
        p.xrayValueVeins = version >= 2 ? Math.max(0, finite(in.readDouble(), 0)) : p.xrayValuableVeins;
        return p;
    }

    /** Non-negative finite value, or {@code fallback} for NaN, infinities and negatives. */
    private static double finite(double v, double fallback) {
        return Double.isFinite(v) && v >= 0 ? v : fallback;
    }

    private static int checkCount(int n) throws IOException {
        if (n < 0 || n > 4096) throw new IOException("corrupt Cortex profile (count " + n + ")");
        return n;
    }
}
