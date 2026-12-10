package dev.relaxedac.velocity.check;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.PlayerChannelRegisterEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.config.CheckAction;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.punish.PunishmentService;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.Text;

/**
 * Flags plugin channels registered by known cheat mods. Terms in {@code alert-only} (Baritone by
 * default) never escalate beyond an alert. Bedrock players are never checked.
 */
public final class ModChannelCheck {
    private final RelaxedVelocity plugin;
    private final SessionManager sessions;
    private final AlertService alerts;
    private final PunishmentService punishments;

    public ModChannelCheck(RelaxedVelocity plugin, SessionManager sessions, AlertService alerts,
                           PunishmentService punishments) {
        this.plugin = plugin;
        this.sessions = sessions;
        this.alerts = alerts;
        this.punishments = punishments;
    }

    @Subscribe
    public void onRegister(PlayerChannelRegisterEvent event) {
        try {
            RelaxedConfig.ChannelCheck cfg = plugin.config().channels();
            Player player = event.getPlayer();
            if (!cfg.enabled() || plugin.bedrock().isBedrock(player.getUniqueId())) return;
            if (dev.relaxedac.velocity.perm.ProxyAllowances.allowed(player, "ModChannels")) return;
            PlayerSession session = sessions.of(player);
            int seen = 0;
            for (ChannelIdentifier id : event.getChannels()) {
                if (++seen > 512) break; // a client registering thousands of channels gains nothing
                String channel = Text.lower(Text.clean(id.getId(), 128));
                for (String term : cfg.blocklist()) {
                    if (!channel.contains(term) || !session.flagOnce("channel:" + term)) continue;
                    CheckAction action = cfg.alertOnly().contains(term) ? CheckAction.ALERT : cfg.action();
                    alerts.proxyAlert(player, "ModChannels", "Blocklist", 1, 1,
                            "channel=" + channel + " matched '" + term + "'", action != CheckAction.ALERT);
                    if (action != CheckAction.ALERT) {
                        punishments.applyCheckAction(player, action, cfg.kickReason(), cfg.banMillis(), "ModChannels");
                        return;
                    }
                }
            }
        } catch (RuntimeException e) {
            plugin.logger().error("ModChannels check failed", e);
        }
    }
}
