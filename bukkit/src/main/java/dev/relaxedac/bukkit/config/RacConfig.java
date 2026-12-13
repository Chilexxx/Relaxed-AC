package dev.relaxedac.bukkit.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Immutable snapshot of config.yml; swapped atomically on /rac reload. */
public final class RacConfig {
    public enum BedrockPolicy { OFF, LENIENT, FULL }

    /** Whether there are rules for Bedrock players in this check at all. */
    public static boolean forBedrock(String check) {
        return !check.equals("vehicle") && !check.equals("wallhit") && !check.equals("noswing");
    }

    /** The check whose Bedrock rules find what this one finds for Java players; null: it has its own. */
    public static String bedrockCoveredBy(String check) {
        return switch (check) {
            case "simulation", "groundspoof" -> "envelope";
            case "hitbox" -> "multiaura";
            case "place" -> "interact";
            default -> null;
        };
    }

    public record CheckConfig(boolean enabled, double setbackVl, double punishVl, List<String> punishCommands,
                              double decayPerMinute, double alertVl, BedrockPolicy bedrock, double threshold,
                              Map<String, Object> extra) {
        public double num(String key, double def) {
            Object o = extra.get(key);
            return o instanceof Number n ? n.doubleValue() : def;
        }

        /** True when this one kind of flag is switched off ({@code off-types} in the check's section). */
        public boolean typeOff(String type) {
            return extra.get("off-types") instanceof List<?> l && l.contains(type);
        }

        public boolean bool(String key, boolean def) {
            Object o = extra.get(key);
            return o instanceof Boolean b ? b : def;
        }

        /** A list of strings, or {@code def} when the key is absent. */
        public List<String> strings(String key, List<String> def) {
            Object o = extra.get(key);
            if (!(o instanceof List<?> l)) return def;
            List<String> out = new java.util.ArrayList<>(l.size());
            for (Object e : l) out.add(String.valueOf(e));
            return out;
        }
    }

    /** How strict the anticheat is with Bedrock players, on top of each check's own policy. */
    public enum BedrockStrictness {
        OFF, CAREFUL, NORMAL, STRICT;

        public static BedrockStrictness of(String s) {
            try {
                return valueOf(String.valueOf(s).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return NORMAL;
            }
        }
    }

    /** Wider limits for {@link BedrockStrictness#CAREFUL}; a value set by hand in the check wins. */
    private static final Map<String, Map<String, Object>> CAREFUL = Map.of(
            "reach", Map.of("bedrock-margin", 1.0, "bedrock-buffer", 4.0),
            "envelope", Map.of("bedrock-speed-margin", 1.1, "bedrock-speed-buffer", 0.8, "bedrock-jump-slack", 0.3),
            "timer", Map.of("bedrock-catch-up-ticks", 200.0),
            "nuker", Map.of("bedrock-blocks", 5),
            "multiaura", Map.of("bedrock-targets", 4),
            "fastbreak", Map.of("bedrock-min-progress", 0.45));

    private static final CheckConfig DEFAULT = new CheckConfig(true, 0, 100, List.of(), 6, 0,
            BedrockPolicy.OFF, 0, Map.of());

    public final String serverName;
    public final boolean consoleAlerts;
    public final boolean alertsToStaffByDefault;
    public final boolean logFlags;
    public final boolean networkEnabled;
    public final String networkSecret;
    public final int maxSetbacksPerMinute;
    public final boolean punishmentsEnabled;
    public final boolean debug;
    public final int workerThreads;
    /** Shortest time between two of our lag-compensation pings to one player (one per server tick by default). */
    public final long pingGapNanos;
    public final int floodPacketsPerSecond;
    public final int floodSeconds;
    public final boolean cortexEnabled;
    public final List<String> exemptWorlds;
    public final BedrockStrictness bedrockStrictness;
    /** Whether what a Bedrock player does wrong is undone (or only reported). */
    public final boolean bedrockStop;
    private final Map<String, CheckConfig> checks = new HashMap<>();

    /** VL from which staff see a flag of this check. */
    public double alertVl(CheckConfig c, boolean bedrock) {
        if (!bedrock) return c.alertVl();
        return switch (bedrockStrictness) {
            case CAREFUL -> c.alertVl() + 3;
            case STRICT -> 0;
            default -> c.alertVl();
        };
    }

    public RacConfig(FileConfiguration c) {
        serverName = c.getString("server-name", "server");
        consoleAlerts = c.getBoolean("alerts.console", true);
        alertsToStaffByDefault = c.getBoolean("alerts.staff-default-on", true);
        logFlags = c.getBoolean("alerts.log-file", true);
        networkEnabled = c.getBoolean("network.enabled", true);
        networkSecret = c.getString("network.secret", "");
        maxSetbacksPerMinute = c.getInt("setbacks.max-per-minute", 120);
        punishmentsEnabled = c.getBoolean("punishments.enabled", false);
        debug = c.getBoolean("debug", false);
        workerThreads = Math.max(1, c.getInt("performance.worker-threads", Math.max(2, Runtime.getRuntime().availableProcessors() / 4)));
        pingGapNanos = Math.max(0, c.getLong("performance.ping-interval-ms", 50)) * 1_000_000L;
        floodPacketsPerSecond = c.getInt("flood-guard.packets-per-second", 1500);
        floodSeconds = Math.max(1, c.getInt("flood-guard.seconds", 3));
        cortexEnabled = c.getBoolean("cortex.enabled", true);
        exemptWorlds = c.getStringList("exempt-worlds");
        bedrockStrictness = BedrockStrictness.of(c.getString("bedrock.strictness", "normal"));
        bedrockStop = c.getBoolean("bedrock.stop-cheats", true);
        ConfigurationSection cs = c.getConfigurationSection("checks");
        if (cs != null) {
            for (String name : cs.getKeys(false)) {
                ConfigurationSection s = cs.getConfigurationSection(name);
                if (s == null) continue;
                Map<String, Object> extra = new HashMap<>();
                for (String k : s.getKeys(false)) extra.put(k, s.get(k));
                BedrockPolicy bp;
                try {
                    bp = BedrockPolicy.valueOf(s.getString("bedrock", "off").toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    bp = BedrockPolicy.OFF;
                }
                if (bedrockStrictness == BedrockStrictness.OFF || !forBedrock(name)) bp = BedrockPolicy.OFF;
                // the exact Java rules are wrong about Bedrock players; Cortex has rules of its own for both
                else if (bp == BedrockPolicy.FULL && !name.equals("cortex")) bp = BedrockPolicy.LENIENT;
                if (bedrockStrictness == BedrockStrictness.CAREFUL) CAREFUL.getOrDefault(name.toLowerCase(Locale.ROOT), Map.of()).forEach(extra::putIfAbsent);
                if (!bedrockStop) extra.put("bedrock-setback", false);
                checks.put(name.toLowerCase(Locale.ROOT), new CheckConfig(
                        s.getBoolean("enabled", true),
                        s.getDouble("setback-vl", 0),
                        s.getDouble("punish-vl", 0),
                        s.getStringList("punish-commands"),
                        s.getDouble("decay-per-minute", 6),
                        s.getDouble("alert-vl", 0),
                        bp,
                        s.getDouble("threshold", 0),
                        extra));
            }
        }
    }

    public CheckConfig check(String name) {
        return checks.getOrDefault(name.toLowerCase(Locale.ROOT), DEFAULT);
    }
}
