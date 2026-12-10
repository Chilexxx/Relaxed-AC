package dev.relaxedac.velocity.check;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;

/**
 * Informational: a player who was flagged recently and then switches servers rapidly, as if
 * trying to shake off violation levels. Profiles already carry VLs across zones, so this only
 * alerts staff.
 */
public final class ServerHopCheck {
    private final RelaxedVelocity plugin;
    private final SessionManager sessions;
    private final AlertService alerts;

    public ServerHopCheck(RelaxedVelocity plugin, SessionManager sessions, AlertService alerts) {
        this.plugin = plugin;
        this.sessions = sessions;
        this.alerts = alerts;
    }

    @Subscribe
    public void onSwitch(ServerPostConnectEvent event) {
        try {
            if (event.getPreviousServer() == null) return; // initial join, not a switch
            RelaxedConfig.ServerHop cfg = plugin.config().hop();
            Player player = event.getPlayer();
            PlayerSession s = sessions.of(player);
            long now = System.currentTimeMillis();
            int switches = s.recordSwitch(now, cfg.windowMillis());
            if (!cfg.enabled() || switches < cfg.switches()) return;
            if (dev.relaxedac.velocity.perm.ProxyAllowances.allowed(player, "ServerHop")) return;
            if (now - s.lastAlertAt() > cfg.recentAlertMillis()) return;
            if (now - s.lastHopAlertAt() < cfg.recentAlertMillis()) return;
            s.lastHopAlertAt(now);
            String to = player.getCurrentServer().map(c -> c.getServerInfo().getName()).orElse("?");
            alerts.proxyAlert(player, AlertService.HOP_CHECK, "Evasion", switches, cfg.switches() * 2.0,
                    switches + " switches in " + cfg.windowMillis() / 1000 + "s after an alert on '"
                            + s.lastAlertZone() + "', now on '" + to + "'", false);
        } catch (RuntimeException e) {
            plugin.logger().error("ServerHop check failed", e);
        }
    }
}
