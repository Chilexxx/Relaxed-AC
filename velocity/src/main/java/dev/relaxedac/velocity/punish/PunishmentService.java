package dev.relaxedac.velocity.punish;

import com.velocitypowered.api.event.ResultedEvent;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.config.CheckAction;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.util.Durations;
import dev.relaxedac.velocity.util.Priority;
import dev.relaxedac.velocity.util.Text;
import net.kyori.adventure.text.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Network kicks (zones, proxy checks, commands) and bans (staff commands only: nothing bans automatically). */
public final class PunishmentService {
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.ROOT).withZone(ZoneId.systemDefault());

    private final RelaxedVelocity plugin;
    private final ProxyServer proxy;
    private final BanStore bans;
    private final AlertService alerts;

    public PunishmentService(RelaxedVelocity plugin, BanStore bans, AlertService alerts) {
        this.plugin = plugin;
        this.proxy = plugin.proxy();
        this.bans = bans;
        this.alerts = alerts;
    }

    public BanStore bans() {
        return bans;
    }

    // ------------------------------------------------------------------ actions

    public void kick(Player player, String reason, String by) {
        String r = Text.clean(reason, 200);
        player.disconnect(screen(plugin.config().messages().kickScreen(),
                Map.of("reason", r, "player", player.getUsername(), "by", by)));
        announce(Text.S + "c⚑ " + Text.S + "f" + player.getUsername() + Text.S + "7 was " + Text.S + "ckicked"
                + Text.S + "7 from the network by " + Text.S + "f" + by + Text.S + "7: " + Text.S + "f" + r);
    }

    /** Bans a player network-wide ({@code durationMillis <= 0} = permanent) and disconnects them if online. */
    public Ban ban(UUID uuid, String name, String reason, long durationMillis, String by) {
        long now = System.currentTimeMillis();
        String r = Text.clean(reason, 200);
        Ban ban = new Ban(String.format(Locale.ROOT, "%08X", ThreadLocalRandom.current().nextInt()), uuid,
                Text.name(name), r.isEmpty() ? "Unfair advantage" : r,
                durationMillis <= 0 ? 0 : now + durationMillis, Text.clean(by, 48), now);
        bans.put(ban);
        saveAsync();
        proxy.getPlayer(uuid).ifPresent(p -> p.disconnect(banScreen(ban, now)));
        String length = ban.permanent() ? "permanently" : "for " + Durations.format(durationMillis);
        announce(Text.S + "c⚑ " + Text.S + "f" + ban.name() + Text.S + "7 was " + Text.S + "4banned" + Text.S + "7 "
                + length + " by " + Text.S + "f" + ban.by() + Text.S + "7: " + Text.S + "f" + ban.reason()
                + Text.S + "8 (#" + ban.id() + ")");
        return ban;
    }

    public Optional<Ban> unban(UUID uuid) {
        Optional<Ban> removed = bans.remove(uuid);
        if (removed.isPresent()) saveAsync();
        return removed;
    }

    /** Applies the configured action of a proxy check. */
    public void applyCheckAction(Player player, CheckAction action, String reason, String check) {
        switch (action) {
            case ALERT -> {
            }
            case KICK -> kick(player, reason, "RelaxedAC (" + check + ")");
        }
    }

    // ------------------------------------------------------------------ zone requests

    public void onZonePunish(String zone, NetMessage.Punish p) {
        RelaxedConfig cfg = plugin.config();
        String action = Text.lower(p.action()).trim();
        String by = "zone " + zone;
        Optional<Player> online = proxy.getPlayer(p.player());
        String name = online.map(Player::getUsername).orElse(Text.name(p.name()));
        switch (action) {
            case "kick" -> {
                if (!cfg.punish().zoneKicks()) {
                    plugin.logger().info("Ignored a network kick of {} requested by zone '{}' (punishments.zone-kicks is off).", name, zone);
                    return;
                }
                if (online.isEmpty()) return;
                Player player = online.get();
                // a zone speaks only for its own players: one on another server is not its to kick
                String current = player.getCurrentServer().map(c -> c.getServerInfo().getName()).orElse("");
                if (!current.equalsIgnoreCase(zone)) {
                    plugin.logger().warn("Ignored a network kick of {} requested by zone '{}': the player is on '{}'.", name, zone, current);
                    return;
                }
                if (plugin.bedrock().isBedrock(player.getUniqueId())) {
                    plugin.logger().info("Ignored a network kick of Bedrock player {} requested by zone '{}'.", name, zone);
                    return;
                }
                kick(player, p.reason(), by);
            }
            // bans are a staff decision (/racn ban): a zone can ask for a kick at most
            case "ban" -> plugin.logger().info("Ignored a network ban of {} requested by zone '{}': Relaxed AC never bans on its own.", name, zone);
            default -> plugin.logger().warn("Zone '{}' requested unknown punishment '{}' for {}; ignored.",
                    zone, Text.token(p.action(), 24), name);
        }
    }

    // ------------------------------------------------------------------ login gate

    @Subscribe(priority = Priority.EARLY)
    public void onLogin(LoginEvent event) {
        try {
            if (!event.getResult().isAllowed()) return;
            long now = System.currentTimeMillis();
            bans.active(event.getPlayer().getUniqueId(), now)
                    .ifPresent(b -> event.setResult(ResultedEvent.ComponentResult.denied(banScreen(b, now))));
        } catch (RuntimeException e) {
            plugin.logger().error("Error checking network bans", e);
        }
    }

    // ------------------------------------------------------------------ formatting

    public Component banScreen(Ban b, long now) {
        RelaxedConfig cfg = plugin.config();
        String expires = b.permanent() ? Text.color(cfg.messages().permanent())
                : "in " + Durations.format(b.remaining(now)) + " (" + DATE.format(Instant.ofEpochMilli(b.until())) + ")";
        return screen(cfg.messages().banScreen(), Map.of("reason", b.reason(), "player", b.name(), "by", b.by(),
                "expires", expires, "id", b.id(), "date", DATE.format(Instant.ofEpochMilli(b.time()))));
    }

    /** Values must already be sanitised (untrusted text is cleaned when the kick/ban is created). */
    private static Component screen(List<String> lines, Map<String, String> values) {
        String text = Text.color(String.join("\n", lines));
        for (Map.Entry<String, String> e : values.entrySet()) text = text.replace("{" + e.getKey() + "}", e.getValue());
        return Text.legacy(text);
    }

    private void announce(String line) {
        if (plugin.config().punish().announce()) alerts.announce(Text.BRAND + Text.S + "8 » " + line);
    }

    private void saveAsync() {
        proxy.getScheduler().buildTask(plugin, bans::saveIfDirty).schedule();
    }
}
