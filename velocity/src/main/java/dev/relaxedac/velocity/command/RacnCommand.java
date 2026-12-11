package dev.relaxedac.velocity.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.style.AlertFormat;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertEvent;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.net.NetworkBridge;
import dev.relaxedac.velocity.net.ZoneRegistry;
import dev.relaxedac.velocity.profile.ProfileStore;
import dev.relaxedac.velocity.profile.StoredProfile;
import dev.relaxedac.velocity.punish.Ban;
import dev.relaxedac.velocity.punish.PunishmentService;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.Durations;
import dev.relaxedac.velocity.util.Text;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** {@code /racn} (alias {@code /relaxednet}): network-level staff tools. */
public final class RacnCommand implements SimpleCommand {
    public static final String ADMIN = "relaxedac.admin";
    private static final String S = String.valueOf(Text.S);
    private static final List<String> SUBCOMMANDS = List.of("alerts", "profile", "history", "status", "ban", "unban", "reload");
    private static final List<String> DURATIONS = List.of("perm", "1h", "12h", "1d", "3d", "7d", "14d", "30d");

    /** Resolved command target: a UUID and the best known name. */
    private record Target(UUID uuid, String name) {
    }

    private final RelaxedVelocity plugin;
    private final AlertService alerts;
    private final ProfileStore profiles;
    private final PunishmentService punishments;
    private final ZoneRegistry zones;
    private final NetworkBridge bridge;
    private final SessionManager sessions;

    public RacnCommand(RelaxedVelocity plugin, AlertService alerts, ProfileStore profiles, PunishmentService punishments,
                       ZoneRegistry zones, NetworkBridge bridge, SessionManager sessions) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.profiles = profiles;
        this.punishments = punishments;
        this.zones = zones;
        this.bridge = bridge;
        this.sessions = sessions;
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        CommandSource src = invocation.source();
        return src.hasPermission(ADMIN) || src.hasPermission(plugin.config().alerts().permission());
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource src = invocation.source();
        String[] args = invocation.arguments();
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        try {
            if (!sub.equals("alerts") && !sub.equals("help") && !src.hasPermission(ADMIN)) {
                send(src, S + "cYou need " + S + "f" + ADMIN + S + "c for that.");
                return;
            }
            switch (sub) {
                case "alerts" -> alerts(src);
                case "profile" -> profile(src, args);
                case "history" -> history(src, args);
                case "status" -> status(src);
                case "ban" -> ban(src, args);
                case "unban" -> unban(src, args);
                case "reload" -> plugin.reload(src);
                default -> help(src, invocation.alias());
            }
        } catch (RuntimeException e) {
            send(src, S + "cSomething went wrong; see the proxy console.");
            plugin.logger().error("Error running /racn {}", String.join(" ", args), e);
        }
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        CommandSource src = invocation.source();
        String[] args = invocation.arguments();
        boolean admin = src.hasPermission(ADMIN);
        if (args.length <= 1) {
            String prefix = args.length == 0 ? "" : args[0];
            return filter(admin ? SUBCOMMANDS : List.of("alerts"), prefix);
        }
        if (!admin) return List.of();
        String sub = args[0].toLowerCase(Locale.ROOT);
        String last = args[args.length - 1];
        if (args.length == 2) {
            return switch (sub) {
                case "profile", "history", "ban" -> filter(knownNames(), last);
                case "unban" -> filter(punishments.bans().all().stream().map(Ban::name).toList(), last);
                default -> List.of();
            };
        }
        if (args.length == 3 && sub.equals("ban")) return filter(DURATIONS, last);
        return List.of();
    }

    // ------------------------------------------------------------------ subcommands

    private void help(CommandSource src, String alias) {
        boolean admin = src.hasPermission(ADMIN);
        header(src, "Network commands " + S + "8(v" + RelaxedInfo.VERSION + ")");
        line(src, "/" + alias + " alerts", "toggle relayed alerts for yourself");
        if (!admin) return;
        line(src, "/" + alias + " status", "zones, Relaxed AC versions and stores");
        line(src, "/" + alias + " profile <player>", "cross-zone violation profile");
        line(src, "/" + alias + " history <player>", "last 15 alerts with zone and age");
        line(src, "/" + alias + " ban <player> [7d|12h|perm] [reason]", "network ban");
        line(src, "/" + alias + " unban <player|uuid>", "lift a network ban");
        line(src, "/" + alias + " reload", "reload config.yml");
    }

    private void alerts(CommandSource src) {
        if (src instanceof Player p) {
            if (!p.hasPermission(plugin.config().alerts().permission()) && !p.hasPermission(ADMIN)) {
                send(src, S + "cYou need " + S + "f" + plugin.config().alerts().permission() + S + "c for that.");
                return;
            }
            boolean on = alerts.toggle(p.getUniqueId());
            send(src, Text.BRAND + S + "8 » " + S + "7Network alerts " + (on ? S + "a" + S + "lON" : S + "c" + S + "lOFF")
                    + S + "8 (relayed from other zones and proxy checks)");
        } else if (src instanceof ConsoleCommandSource) {
            boolean on = alerts.toggleConsole();
            send(src, Text.BRAND + S + "8 » " + S + "7Console alerts " + (on ? S + "aON" : S + "cOFF")
                    + S + "8 (until restart; alerts.log is unaffected)");
        } else {
            send(src, S + "cOnly players and the console can toggle alerts.");
        }
    }

    private void profile(CommandSource src, String[] args) {
        if (args.length < 2) {
            send(src, S + "cUsage: /racn profile <player>");
            return;
        }
        Optional<Target> target = resolve(args[1]);
        if (target.isEmpty()) {
            send(src, S + "cNo player or stored profile named " + S + "f" + Text.name(args[1]) + S + "c.");
            return;
        }
        UUID id = target.get().uuid();
        RelaxedConfig cfg = plugin.config();
        long now = System.currentTimeMillis();
        Optional<StoredProfile> stored = profiles.get(id, now, cfg.profiles().halfLifeMillis());
        Optional<Player> online = plugin.proxy().getPlayer(id);
        String name = online.map(Player::getUsername).orElse(stored.map(StoredProfile::name).orElse(target.get().name()));
        boolean bedrock = plugin.bedrock().isBedrock(id) || stored.map(StoredProfile::bedrock).orElse(false);

        header(src, "Profile " + S + "f" + name + (bedrock ? " " + S + "2[BE]" : ""));
        kv(src, "UUID", S + "7" + id);
        kv(src, "Status", online.map(p -> S + "aonline " + S + "7on " + S + "f"
                + p.getCurrentServer().map(c -> c.getServerInfo().getName()).orElse("(connecting)")
                + S + "8 │ " + S + "7ping " + AlertFormat.pingColor((int) p.getPing()) + p.getPing() + "ms")
                .orElse(S + "7offline"));

        String brand = online.map(Player::getClientBrand)
                .or(() -> sessions.peek(id).map(PlayerSession::brand))
                .or(() -> stored.map(StoredProfile::brand))
                .filter(b -> !b.isEmpty()).orElse("unknown");
        int protocol = online.map(p -> p.getProtocolVersion().getProtocol())
                .orElse(stored.map(StoredProfile::protocol).orElse(0));
        kv(src, "Client", S + "f" + Text.clean(brand, 48) + S + "8 │ " + S + "7protocol " + S + "f"
                + (protocol > 0 ? protocol + S + "8 (" + versionName(protocol) + ")" : "unknown"));

        if (stored.isEmpty()) {
            kv(src, "Profile", S + "7none stored " + S + "8(no zone synced one in the last "
                    + Text.fmt(cfg.profiles().expireHours()) + "h)");
        } else {
            StoredProfile p = stored.get();
            kv(src, "Synced", S + "f" + p.server() + S + "8 (" + Durations.ago(p.updatedAt(), now)
                    + ", half-life " + Text.fmt(cfg.profiles().halfLifeMinutes()) + "m)");
            kv(src, "Suspicion", severity(p.suspicion()) + Text.fmt2(p.suspicion()));
            List<Map.Entry<String, Double>> top = p.topVls(6);
            if (top.isEmpty()) {
                kv(src, "Top VLs", S + "7none");
            } else {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, Double> e : top) {
                    if (!sb.isEmpty()) sb.append(S).append("8, ");
                    sb.append(S).append("f").append(e.getKey()).append(' ').append(severity(e.getValue()))
                            .append(Text.fmt(e.getValue()));
                }
                kv(src, "Top VLs", sb.toString());
            }
            kv(src, "X-ray", S + "f" + p.xrayTrials() + S + "7 trials" + S + "8 │ " + S + "7χ² " + S + "f"
                    + Text.fmt2(p.xrayChiSquare()));
            kv(src, "Combat", S + "f" + Text.fmt2(p.combatScore()));
        }
        Optional<Ban> ban = punishments.bans().active(id, now);
        kv(src, "Network ban", ban.map(b -> S + "c" + (b.permanent() ? "permanent" : Durations.format(b.remaining(now)) + " left")
                + S + "8 (#" + b.id() + ", " + b.reason() + ")").orElse(S + "anone"));
    }

    private void history(CommandSource src, String[] args) {
        if (args.length < 2) {
            send(src, S + "cUsage: /racn history <player>");
            return;
        }
        Optional<Target> target = resolve(args[1]);
        if (target.isEmpty()) {
            send(src, S + "cNo alerts recorded for " + S + "f" + Text.name(args[1]) + S + "c.");
            return;
        }
        List<AlertEvent> list = alerts.history().recent(target.get().uuid(), 15);
        header(src, "History " + S + "f" + target.get().name() + S + "8 (latest " + list.size() + ")");
        if (list.isEmpty()) {
            send(src, "  " + S + "7No alerts recorded since the proxy started.");
            return;
        }
        long now = System.currentTimeMillis();
        for (AlertEvent e : list) {
            StringBuilder sb = new StringBuilder("  ");
            sb.append(S).append("8").append(pad(Durations.ago(e.time(), now), 11)).append(' ')
                    .append(S).append("7").append(e.zone()).append(S).append("8 ▸ ")
                    .append(AlertFormat.categoryColor(e.category())).append(e.check());
            if (!e.type().isEmpty()) sb.append(S).append("7 (").append(e.type()).append(')');
            if (e.count() > 1) sb.append(S).append("8 x").append(S).append("f").append(e.count());
            sb.append(S).append("7 VL ").append(S).append("f").append(Text.fmt(e.vl()));
            if (!e.details().isEmpty()) sb.append(S).append("8 │ ").append(S).append("7").append(e.details());
            if (e.punished()) sb.append(' ').append(S).append("4⚠");
            send(src, sb.toString());
        }
    }

    private void status(CommandSource src) {
        RelaxedConfig cfg = plugin.config();
        long now = System.currentTimeMillis();
        header(src, "Network status " + S + "8(v" + RelaxedInfo.VERSION + ")");
        kv(src, "Secret", bridge.ready() ? S + "a✔ configured" : S + "c✘ missing or too short (zone messages are dropped)");
        kv(src, "Relay", onOff(cfg.alerts().relay()) + S + "8 │ " + S + "7console " + onOff(cfg.alerts().console())
                + S + "8 │ " + S + "7proxy checks to staff " + onOff(cfg.alerts().proxyChecksToStaff()));
        kv(src, "Stores", S + "f" + profiles.size() + S + "7 profiles" + S + "8 │ " + S + "f"
                + punishments.bans().size() + S + "7 bans" + S + "8 │ " + S + "7profiles saved "
                + S + "f" + (profiles.lastSave() == 0 ? "not yet" : Durations.ago(profiles.lastSave(), now)));
        kv(src, "Bedrock", S + "7Geyser " + Text.mark(plugin.bedrock().geyserPresent()) + S + "7 Floodgate "
                + Text.mark(plugin.bedrock().floodgatePresent()));
        send(src, "  " + S + "7Zones:");

        Map<String, RegisteredServer> servers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (RegisteredServer rs : plugin.proxy().getAllServers()) servers.put(rs.getServerInfo().getName(), rs);
        Set<String> names = new LinkedHashSet<>(servers.keySet());
        zones.all().stream().map(ZoneRegistry.Zone::name).sorted().forEach(names::add);
        if (names.isEmpty()) send(src, "    " + S + "8(no servers registered)");
        for (String name : names) {
            RegisteredServer rs = servers.get(name);
            StringBuilder sb = new StringBuilder("    ").append(S).append("8▪ ").append(S).append("f").append(name);
            sb.append(S).append("8 (").append(rs == null ? "unregistered" : rs.getPlayersConnected().size() + " online")
                    .append(") ");
            Optional<ZoneRegistry.Zone> zone = zones.zone(name);
            if (zone.isPresent()) {
                ZoneRegistry.Zone z = zone.get();
                sb.append(S).append("a✔ Relaxed AC ").append(S).append("f").append(z.version())
                        .append(S).append("7 on ").append(S).append("f").append(z.platform())
                        .append(S).append("8 (mc ").append(z.minecraftVersion()).append(", hello ")
                        .append(Durations.ago(z.helloAt(), now));
                zones.lastMessage(name).ifPresent(t -> sb.append(", last message ").append(Durations.ago(t, now)));
                sb.append(')');
            } else {
                sb.append(S).append("c✘ ").append(S).append("7no Relaxed AC hello yet");
                zones.lastMessage(name).ifPresent(t -> sb.append(S).append("8 (last message ").append(Durations.ago(t, now)).append(')'));
            }
            send(src, sb.toString());
        }
    }

    private void ban(CommandSource src, String[] args) {
        if (args.length < 2) {
            send(src, S + "cUsage: /racn ban <player> [7d|12h|perm] [reason]");
            return;
        }
        Optional<Target> target = resolve(args[1]);
        if (target.isEmpty()) {
            send(src, S + "cUnknown player " + S + "f" + Text.name(args[1]) + S + "c (not online and never seen). Use their UUID.");
            return;
        }
        long duration = Durations.PERMANENT;
        int reasonStart = 2;
        if (args.length >= 3) {
            long d = Durations.parse(args[2]);
            if (d != Durations.INVALID) {
                duration = d;
                reasonStart = 3;
            } else if (Character.isDigit(args[2].charAt(0))) {
                // a mistyped duration ("7days") must not turn into a permanent ban
                send(src, S + "cUnknown duration " + S + "f" + Text.name(args[2]) + S + "c. Use e.g. 30m, 12h, 7d, 4w, or leave it out for permanent.");
                return;
            }
        }
        String reason = args.length > reasonStart
                ? String.join(" ", Arrays.copyOfRange(args, reasonStart, args.length)) : "Unfair advantage";
        Ban b = punishments.ban(target.get().uuid(), target.get().name(), reason, duration, sourceName(src));
        send(src, Text.BRAND + S + "8 » " + S + "7Banned " + S + "f" + b.name() + S + "7 "
                + (b.permanent() ? "permanently" : "for " + S + "f" + Durations.format(duration)) + S + "8 (#" + b.id() + ")");
    }

    private void unban(CommandSource src, String[] args) {
        if (args.length < 2) {
            send(src, S + "cUsage: /racn unban <player|uuid>");
            return;
        }
        Optional<UUID> id = parseUuid(args[1])
                .or(() -> punishments.bans().findByName(args[1]).map(Ban::uuid))
                .or(() -> resolve(args[1]).map(Target::uuid));
        Optional<Ban> removed = id.flatMap(punishments::unban);
        if (removed.isEmpty()) {
            send(src, S + "c" + Text.name(args[1]) + " is not network-banned.");
            return;
        }
        Ban b = removed.get();
        send(src, Text.BRAND + S + "8 » " + S + "7Unbanned " + S + "f" + b.name() + S + "8 (#" + b.id() + ")");
        plugin.logger().info("{} lifted the network ban of {} ({}).", sourceName(src), b.name(), b.uuid());
    }

    // ------------------------------------------------------------------ helpers

    private Optional<Target> resolve(String arg) {
        Optional<Player> online = plugin.proxy().getPlayer(arg);
        if (online.isPresent()) return Optional.of(new Target(online.get().getUniqueId(), online.get().getUsername()));
        Optional<StoredProfile> stored = profiles.findByName(arg);
        if (stored.isPresent()) return Optional.of(new Target(stored.get().uuid(), stored.get().name()));
        Optional<UUID> fromHistory = alerts.findByName(arg);
        if (fromHistory.isPresent()) return Optional.of(new Target(fromHistory.get(), Text.name(arg)));
        Optional<Ban> banned = punishments.bans().findByName(arg);
        if (banned.isPresent()) return Optional.of(new Target(banned.get().uuid(), banned.get().name()));
        return parseUuid(arg).map(u -> new Target(u, plugin.proxy().getPlayer(u).map(Player::getUsername).orElse(u.toString())));
    }

    private List<String> knownNames() {
        Set<String> names = new LinkedHashSet<>();
        for (Player p : plugin.proxy().getAllPlayers()) names.add(p.getUsername());
        names.addAll(profiles.names());
        return new ArrayList<>(names);
    }

    private static Optional<UUID> parseUuid(String s) {
        try {
            if (s.length() == 32) {
                s = s.substring(0, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12, 16) + "-"
                        + s.substring(16, 20) + "-" + s.substring(20);
            }
            return s.length() == 36 ? Optional.of(UUID.fromString(s)) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static List<String> filter(List<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(o -> o.toLowerCase(Locale.ROOT).startsWith(p))
                .sorted(Comparator.comparing(o -> o.toLowerCase(Locale.ROOT))).limit(100).toList();
    }

    private static String sourceName(CommandSource src) {
        return src instanceof Player p ? p.getUsername() : "CONSOLE";
    }

    private static String versionName(int protocol) {
        ProtocolVersion v = ProtocolVersion.getProtocolVersion(protocol);
        return v == null || v.isUnknown() ? "unknown version" : v.getMostRecentSupportedVersion();
    }

    private static String severity(double v) {
        return v >= 20 ? S + "4" : v >= 10 ? S + "c" : v >= 5 ? S + "6" : v >= 1 ? S + "e" : S + "a";
    }

    private static String onOff(boolean b) {
        return b ? S + "aon" : S + "coff";
    }

    private static String pad(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    private static void header(CommandSource src, String title) {
        send(src, Text.BRAND + S + "8 » " + S + "f" + S + "l" + title);
    }

    private static void kv(CommandSource src, String key, String value) {
        send(src, "  " + S + "7" + key + S + "8: " + value);
    }

    private static void line(CommandSource src, String usage, String description) {
        send(src, "  " + S + "b" + usage + S + "8 - " + S + "7" + description);
    }

    private static void send(CommandSource src, String legacy) {
        src.sendMessage(Text.legacy(legacy));
    }
}
