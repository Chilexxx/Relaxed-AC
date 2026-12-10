package dev.relaxedac.velocity.profile;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Latest profile a zone synced for a player. Values are stored raw; {@link #decayed} applies the
 * exponential half-life from {@code updatedAt}, so reading never mutates the store.
 *
 * @param sourceTime the backend's timestamp of the sync (used to ignore out-of-order syncs)
 * @param updatedAt  proxy time the sync was received (decay and expiry are based on this)
 */
public record StoredProfile(UUID uuid, String name, String server, double suspicion, Map<String, Double> checkVl,
                            double xrayChiSquare, int xrayTrials, double combatScore, boolean bedrock,
                            String brand, int protocol, long sourceTime, long updatedAt) {

    public StoredProfile {
        checkVl = Map.copyOf(checkVl);
    }

    /** Copy with suspicion, VLs and combat score decayed to {@code now}. X-ray statistics are evidence, not decayed. */
    public StoredProfile decayed(long now, long halfLifeMillis) {
        double f = factor(now - updatedAt, halfLifeMillis);
        if (f >= 1) return this;
        Map<String, Double> vls = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : checkVl.entrySet()) {
            double v = e.getValue() * f;
            if (v >= 0.01) vls.put(e.getKey(), v);
        }
        return new StoredProfile(uuid, name, server, suspicion * f, vls, xrayChiSquare, xrayTrials, combatScore * f,
                bedrock, brand, protocol, sourceTime, updatedAt);
    }

    public List<Map.Entry<String, Double>> topVls(int n) {
        return checkVl.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(n).toList();
    }

    static double factor(long elapsed, long halfLife) {
        if (elapsed <= 0 || halfLife <= 0) return 1;
        return Math.pow(0.5, (double) elapsed / halfLife);
    }
}
