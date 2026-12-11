package dev.relaxedac.velocity.profile;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.net.NetworkBridge;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.RateLimitedLog;
import dev.relaxedac.velocity.util.Text;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * When a player lands on a zone, sends that zone its network name ({@link NetMessage.Identity})
 * and the player's stored, decayed profile ({@link NetMessage.ProfileLoad}) after a short delay,
 * retrying while the player is still on that zone.
 */
public final class ProfileTransfer {
    private final RelaxedVelocity plugin;
    private final NetworkBridge bridge;
    private final ProfileStore profiles;
    private final SessionManager sessions;
    private final RateLimitedLog warn;

    public ProfileTransfer(RelaxedVelocity plugin, NetworkBridge bridge, ProfileStore profiles, SessionManager sessions,
                           RateLimitedLog warn) {
        this.plugin = plugin;
        this.bridge = bridge;
        this.profiles = profiles;
        this.sessions = sessions;
        this.warn = warn;
    }

    @Subscribe
    public void onPostConnect(ServerPostConnectEvent event) {
        try {
            Player player = event.getPlayer();
            Optional<ServerConnection> current = player.getCurrentServer();
            if (current.isEmpty()) return;
            RegisteredServer previous = event.getPreviousServer();
            String from = previous == null ? "" : previous.getServerInfo().getName();
            sessions.of(player).previousServer(from);
            schedule(player, current.get().getServerInfo().getName(), from, 0);
        } catch (RuntimeException e) {
            plugin.logger().error("Error scheduling a profile transfer", e);
        }
    }

    /**
     * The server the player left sent its last sync after the player's profile went to the new one: send the
     * new server the updated profile (it merges, so a second load does no harm).
     */
    public void resend(Player player, String zone, String from) {
        schedule(player, zone, from, 0);
    }

    private void schedule(Player player, String zone, String from, int attempt) {
        long delay = plugin.config().profiles().loadDelayMillis();
        if (attempt > 0) delay = Math.max(delay, 1000);
        plugin.proxy().getScheduler()
                .buildTask(plugin, () -> attempt(player, zone, from, attempt))
                .delay(delay, TimeUnit.MILLISECONDS)
                .schedule();
    }

    private void attempt(Player player, String zone, String from, int attempt) {
        try {
            if (!player.isActive() || !bridge.ready()) return;
            ServerConnection conn = player.getCurrentServer().orElse(null);
            // Moved on already: the connect event for the new zone takes over.
            if (conn == null || !conn.getServerInfo().getName().equals(zone)) return;
            boolean sent = bridge.send(conn, new NetMessage.Identity(zone, RelaxedInfo.VERSION))
                    && bridge.send(conn, load(player, from));
            if (sent) return;
            RelaxedConfig cfg = plugin.config();
            if (attempt < cfg.profiles().loadRetries()) {
                schedule(player, zone, from, attempt + 1);
            } else {
                warn.warn("load:" + zone, "Could not deliver the profile of " + player.getUsername() + " to zone '"
                        + zone + "' after " + (attempt + 1) + " attempts.");
            }
        } catch (RuntimeException e) {
            plugin.logger().error("Error sending a profile to zone '{}'", zone, e);
        }
    }

    private NetMessage.ProfileLoad load(Player player, String from) {
        long now = System.currentTimeMillis();
        UUID id = player.getUniqueId();
        Optional<StoredProfile> stored = profiles.get(id, now, plugin.config().profiles().halfLifeMillis());
        boolean bedrock = plugin.bedrock().isBedrock(id) || stored.map(StoredProfile::bedrock).orElse(false);
        String brand = player.getClientBrand();
        if (brand == null || brand.isEmpty()) brand = sessions.peek(id).map(PlayerSession::brand).orElse("");
        brand = Text.clean(brand, 64);
        int protocol = player.getProtocolVersion().getProtocol();
        if (stored.isEmpty()) {
            return new NetMessage.ProfileLoad(id, player.getUsername(), from, 0, Map.of(), 0, 0, 0, bedrock, brand,
                    protocol, now);
        }
        StoredProfile p = stored.get();
        return new NetMessage.ProfileLoad(id, player.getUsername(), from, p.suspicion(), p.checkVl(),
                p.xrayChiSquare(), p.xrayTrials(), p.combatScore(), bedrock, brand, protocol, now);
    }
}
