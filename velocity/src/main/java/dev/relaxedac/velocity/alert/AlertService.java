package dev.relaxedac.velocity.alert;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.common.style.AlertFormat;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Network alert hub. Every alert (from a zone or a proxy check) is recorded in the history and
 * {@code alerts.log}; display (console + staff chat) goes through the per-(player, check)
 * throttle. Zone alerts are relayed to staff on the OTHER zones only.
 */
public final class AlertService {
    private static final DateTimeFormatter LOG_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    public static final String HOP_CHECK = "ServerHop";
    private static final Set<String> CATEGORIES = Set.of("movement", "combat", "world", "cortex", "network", "other");

    private final RelaxedVelocity plugin;
    private final ProxyServer proxy;
    private final SessionManager sessions;
    private final AsyncLineWriter log;
    private final AlertHistory history = new AlertHistory();
    private final RelayThrottle throttle = new RelayThrottle();
    private final Set<UUID> muted = ConcurrentHashMap.newKeySet();
    private volatile boolean consoleMuted;

    public AlertService(RelaxedVelocity plugin, SessionManager sessions, AsyncLineWriter log) {
        this.plugin = plugin;
        this.proxy = plugin.proxy();
        this.sessions = sessions;
        this.log = log;
    }

    public AlertHistory history() {
        return history;
    }

    /** Alert sent by a zone. {@code zone} is the authenticated sender's server name. */
    public void onZoneAlert(String zone, NetMessage.Alert a) {
        RelaxedConfig cfg = plugin.config();
        UUID id = a.player();
        String name = proxy.getPlayer(id).map(Player::getUsername).orElse(Text.name(a.name()));
        String category = Text.lower(Text.token(a.category(), 16));
        if (!CATEGORIES.contains(category)) category = "other";
        AlertEvent e = new AlertEvent(id, name, zone, false,
                nonEmpty(Text.token(a.check(), 40), "Unknown"), Text.token(a.type(), 40), category,
                finite(a.vl()), cfg.alerts().barMaxVl(), clamp(a.count(), 1, 1_000_000),
                Text.clean(a.details(), 160), a.bedrock() || plugin.bedrock().isBedrock(id),
                clamp(a.ping(), 0, 99_999), a.punished(), System.currentTimeMillis());
        record(e, cfg);
    }

    /** Alert raised by a proxy-side check (category "network"). Shown to staff on every zone. */
    public void proxyAlert(Player p, String check, String type, double vl, double maxVl, String details, boolean punished) {
        RelaxedConfig cfg = plugin.config();
        AlertEvent e = new AlertEvent(p.getUniqueId(), p.getUsername(), AlertEvent.PROXY_ZONE, true, check, type,
                "network", vl, maxVl, 1, Text.clean(details, 160), plugin.bedrock().isBedrock(p.getUniqueId()),
                (int) Math.min(99_999, Math.max(0, p.getPing())), punished, System.currentTimeMillis());
        record(e, cfg);
    }

    private void record(AlertEvent e, RelaxedConfig cfg) {
        history.add(e, cfg.alerts().historySize());
        // The hop check's own alert must not count as "recently flagged", or it would re-trigger itself.
        if (!(e.fromProxy() && HOP_CHECK.equals(e.check()))) {
            sessions.peek(e.player()).ifPresent(s -> s.markAlert(e.zone(), e.time()));
        }
        if (cfg.alerts().logFile()) log.append(LOG_TIME.format(Instant.ofEpochMilli(e.time())) + " " + e.plain());
        AlertEvent now = throttle.offer(e, e.time(), cfg.alerts().cooldownMillis());
        if (now != null) display(now, cfg);
    }

    /** Shows merged alerts whose cooldown has passed. Runs on a scheduler thread. */
    public void flushThrottled() {
        RelaxedConfig cfg = plugin.config();
        for (AlertEvent e : throttle.drain(System.currentTimeMillis(), cfg.alerts().cooldownMillis())) display(e, cfg);
    }

    public void flushLog() {
        log.flush();
    }

    private void display(AlertEvent e, RelaxedConfig cfg) {
        String line = e.staffLine();
        if (cfg.alerts().console() && !consoleMuted) proxy.getConsoleCommandSource().sendMessage(Text.legacy(line));
        boolean toStaff = e.fromProxy() ? cfg.alerts().proxyChecksToStaff() : cfg.alerts().relay();
        if (!toStaff) return;

        Component message = null;
        for (Player staff : proxy.getAllPlayers()) {
            if (!receives(staff, cfg)) continue;
            if (!e.fromProxy() && e.zone().equals(currentZone(staff))) continue; // that backend already told them
            if (message == null) message = decorate(e, line);
            staff.sendMessage(message);
        }
    }

    private Component decorate(AlertEvent e, String line) {
        String s = String.valueOf(Text.S);
        String brand = sessions.peek(e.player()).map(PlayerSession::brand).filter(b -> !b.isEmpty()).orElse("unknown");
        StringBuilder hover = new StringBuilder()
                .append(Text.BRAND).append(s).append("8 » ").append(s).append("fAlert details\n")
                .append(s).append("7Player: ").append(s).append("f").append(e.name())
                .append(e.bedrock() ? " " + s + "2[BE]" : "").append('\n')
                .append(s).append("7Zone: ").append(s).append("f").append(e.zone()).append('\n')
                .append(s).append("7Check: ").append(AlertFormat.categoryColor(e.category())).append(e.check())
                .append(e.type().isEmpty() ? "" : s + "7 (" + e.type() + ")").append('\n')
                .append(s).append("7Sure: ").append(dev.relaxedac.common.style.Certainty.label(e.check(), e.type(), e.vl()))
                .append(s).append("8 │ ").append(s).append("7Count: ").append(s).append("f").append(e.count()).append('\n')
                .append(s).append("7Ping: ").append(AlertFormat.pingColor(e.ping())).append(e.ping()).append("ms").append('\n')
                .append(s).append("7Client: ").append(s).append("f").append(Text.clean(brand, 40)).append('\n');
        if (!e.details().isEmpty()) hover.append(s).append("7What: ").append(s).append("f").append(dev.relaxedac.common.style.PlainReason.of(e.check(), e.type(), e.details())).append('\n');
        hover.append(s).append("7Time: ").append(s).append("f").append(CLOCK.format(Instant.ofEpochMilli(e.time())));

        ClickEvent<?> click;
        if (e.fromProxy()) {
            hover.append("\n\n").append(s).append("eClick to view the profile");
            click = ClickEvent.runCommand("/racn profile " + e.name());
        } else {
            hover.append("\n\n").append(s).append("eClick to join ").append(e.zone());
            click = ClickEvent.runCommand("/server " + e.zone());
        }
        return Text.legacy(line).hoverEvent(HoverEvent.showText(Text.legacy(hover.toString()))).clickEvent(click);
    }

    /** Sends a notice to the console and to every staff member with alerts on, on all zones. */
    public void announce(String legacyLine) {
        RelaxedConfig cfg = plugin.config();
        Component c = Text.legacy(legacyLine);
        proxy.getConsoleCommandSource().sendMessage(c);
        for (Player staff : proxy.getAllPlayers()) if (receives(staff, cfg)) staff.sendMessage(c);
    }

    public boolean receives(Player p, RelaxedConfig cfg) {
        return !muted.contains(p.getUniqueId()) && p.hasPermission(cfg.alerts().permission());
    }

    /** Toggles relayed alerts for a staff member; returns true if they are now enabled. */
    public boolean toggle(UUID staff) {
        if (muted.remove(staff)) return true;
        muted.add(staff);
        return false;
    }

    /** Toggles console alert output for this session; returns true if now enabled. */
    public boolean toggleConsole() {
        consoleMuted = !consoleMuted;
        return !consoleMuted;
    }

    public void prune(long cutoff) {
        history.prune(cutoff);
    }

    private static String currentZone(Player p) {
        return p.getCurrentServer().map(c -> c.getServerInfo().getName()).orElse("");
    }

    private static double finite(double v) {
        return Double.isFinite(v) ? Math.max(-1e9, Math.min(1e9, v)) : 0;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String nonEmpty(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }

    public Optional<UUID> findByName(String name) {
        return history.findByName(name);
    }
}
