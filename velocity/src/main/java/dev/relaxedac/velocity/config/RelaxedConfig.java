package dev.relaxedac.velocity.config;

import dev.relaxedac.velocity.util.Durations;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Immutable snapshot of {@code config.yml}. Replaced atomically on {@code /racn reload}. */
public record RelaxedConfig(String secret, Alerts alerts, Profiles profiles, BrandCheck brand, ChannelCheck channels,
                            Throttle throttle, ServerHop hop, Punishments punish, Messages messages) {

    public static final int MIN_SECRET_LENGTH = 16;

    public static final List<String> DEFAULT_BRANDS = List.of(
            "wurst", "meteor", "aristois", "liquidbounce", "impact", "future", "rusherhack", "inertia", "sigma",
            "vape", "novoline", "raven", "kami", "salhack", "konas", "phobos", "thunderhack", "boze", "prestige",
            "lambda");
    public static final List<String> DEFAULT_CHANNELS = List.of("wurst", "meteor", "liquidbounce", "aristois", "baritone");
    public static final List<String> DEFAULT_ALERT_ONLY_CHANNELS = List.of("baritone");

    public record Alerts(boolean relay, String permission, boolean console, boolean proxyChecksToStaff,
                         boolean logFile, long cooldownMillis, double barMaxVl, int historySize) {
    }

    public record Profiles(double halfLifeMinutes, double expireHours, long loadDelayMillis, int loadRetries,
                           long saveIntervalSeconds) {
        public long halfLifeMillis() {
            return (long) (halfLifeMinutes * 60_000);
        }

        public long expireMillis() {
            return (long) (expireHours * 3_600_000);
        }
    }

    public record BrandCheck(boolean enabled, CheckAction action, long banMillis, String kickReason,
                             List<String> blocklist) {
    }

    public record ChannelCheck(boolean enabled, CheckAction action, long banMillis, String kickReason,
                               List<String> blocklist, List<String> alertOnly) {
    }

    public record Throttle(boolean enabled, int perIpLogins, long perIpWindowMillis, int globalPerSecond,
                           boolean exemptLoopback, Set<String> exemptIps) {
    }

    public record ServerHop(boolean enabled, int switches, long windowMillis, long recentAlertMillis) {
    }

    public record Punishments(boolean zoneKicks, boolean zoneBans, boolean announce) {
    }

    public record Messages(List<String> kickScreen, List<String> banScreen, String throttleIp, String throttleGlobal,
                           String permanent) {
    }

    public boolean hasValidSecret() {
        return secret != null && secret.length() >= MIN_SECRET_LENGTH;
    }

    public static RelaxedConfig from(ConfigView v, String secret) {
        Alerts alerts = new Alerts(
                v.bool("alerts.relay", true),
                nonEmpty(v.string("alerts.permission", "relaxedac.alerts"), "relaxedac.alerts"),
                v.bool("alerts.console", true),
                v.bool("alerts.proxy-checks-to-staff", true),
                v.bool("alerts.log-file", true),
                v.integer("alerts.cooldown-ms", 1500, 0, 600_000),
                v.decimal("alerts.bar-max-vl", 20, 0.1, 1_000_000),
                (int) v.integer("alerts.history-size", 50, 1, 1000));

        Profiles profiles = new Profiles(
                v.decimal("profiles.half-life-minutes", 30, 0.5, 100_000),
                v.decimal("profiles.expire-hours", 24, 0.1, 100_000),
                v.integer("profiles.load-delay-ticks", 20, 0, 20 * 60) * 50L,
                (int) v.integer("profiles.load-retries", 3, 0, 20),
                v.integer("profiles.save-interval-seconds", 120, 10, 86_400));

        BrandCheck brand = new BrandCheck(
                v.bool("checks.client-brand.enabled", true),
                action(v, "checks.client-brand.action", CheckAction.KICK),
                duration(v, "checks.client-brand.ban-duration", "7d"),
                v.string("checks.client-brand.kick-reason", "Disallowed client modification"),
                normalize(v.list("checks.client-brand.blocklist", DEFAULT_BRANDS)));

        ChannelCheck channels = new ChannelCheck(
                v.bool("checks.mod-channels.enabled", true),
                action(v, "checks.mod-channels.action", CheckAction.ALERT),
                duration(v, "checks.mod-channels.ban-duration", "7d"),
                v.string("checks.mod-channels.kick-reason", "Disallowed client modification"),
                normalize(v.list("checks.mod-channels.blocklist", DEFAULT_CHANNELS)),
                normalize(v.list("checks.mod-channels.alert-only", DEFAULT_ALERT_ONLY_CHANNELS)));

        Throttle throttle = new Throttle(
                v.bool("checks.connection-throttle.enabled", true),
                (int) v.integer("checks.connection-throttle.per-ip-logins", 4, 1, 10_000),
                v.integer("checks.connection-throttle.per-ip-window-seconds", 10, 1, 3600) * 1000L,
                (int) v.integer("checks.connection-throttle.global-logins-per-second", 15, 1, 100_000),
                v.bool("checks.connection-throttle.exempt-loopback", true),
                Set.copyOf(new LinkedHashSet<>(v.list("checks.connection-throttle.exempt-ips", List.of()))));

        ServerHop hop = new ServerHop(
                v.bool("checks.server-hop.enabled", true),
                (int) v.integer("checks.server-hop.switches", 3, 2, 100),
                v.integer("checks.server-hop.window-seconds", 30, 1, 3600) * 1000L,
                v.integer("checks.server-hop.recent-alert-seconds", 60, 1, 3600) * 1000L);

        Punishments punish = new Punishments(
                v.bool("punishments.zone-kicks", true),
                v.bool("punishments.zone-bans", true),
                v.bool("punishments.announce", true));

        Messages messages = new Messages(
                v.lines("messages.kick-screen", List.of(
                        "&b&lRelaxed&3&lAC", "", "&cYou were removed from the network.", "&7Reason: &f{reason}")),
                v.lines("messages.ban-screen", List.of(
                        "&b&lRelaxed&3&lAC", "", "&cYou are banned from this network.", "&7Reason: &f{reason}",
                        "&7Expires: &f{expires}", "", "&8Ban ID: {id}")),
                v.string("messages.throttle-ip",
                        "&cToo many connections from your address.\n&7Please wait a few seconds and try again."),
                v.string("messages.throttle-global",
                        "&cThe network is receiving too many connections right now.\n&7Please try again in a moment."),
                v.string("messages.permanent", "never (permanent)"));

        return new RelaxedConfig(secret == null ? "" : secret.trim(), alerts, profiles, brand, channels, throttle, hop,
                punish, messages);
    }

    private static CheckAction action(ConfigView v, String path, CheckAction def) {
        String raw = v.string(path, def.id());
        CheckAction a = CheckAction.parse(raw, null);
        if (a == null) {
            v.warnings().add(path + " = '" + raw + "' must be alert, kick or ban; using " + def.id());
            return def;
        }
        return a;
    }

    private static long duration(ConfigView v, String path, String def) {
        String raw = v.string(path, def);
        long d = Durations.parse(raw);
        if (d == Durations.INVALID) {
            v.warnings().add(path + " = '" + raw + "' is not a duration (e.g. 7d, 12h, perm); using " + def);
            return Durations.parse(def);
        }
        return d;
    }

    private static List<String> normalize(List<String> in) {
        return in.stream().map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).distinct().toList();
    }

    private static String nonEmpty(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }
}
