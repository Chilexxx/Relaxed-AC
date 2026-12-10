package dev.relaxedac.velocity.net;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.profile.ProfileStore;
import dev.relaxedac.velocity.punish.PunishmentService;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.RateLimitedLog;

import java.util.Optional;

/** Dispatches authenticated zone messages to the services. */
public final class ZoneMessageRouter implements NetworkBridge.MessageHandler {
    private final RelaxedVelocity plugin;
    private final NetworkBridge bridge;
    private final ZoneRegistry zones;
    private final AlertService alerts;
    private final ProfileStore profiles;
    private final PunishmentService punishments;
    private final SessionManager sessions;
    private final RateLimitedLog warn;

    public ZoneMessageRouter(RelaxedVelocity plugin, NetworkBridge bridge, ZoneRegistry zones, AlertService alerts,
                             ProfileStore profiles, PunishmentService punishments, SessionManager sessions,
                             RateLimitedLog warn) {
        this.plugin = plugin;
        this.bridge = bridge;
        this.zones = zones;
        this.alerts = alerts;
        this.profiles = profiles;
        this.punishments = punishments;
        this.sessions = sessions;
        this.warn = warn;
    }

    @Override
    public void handle(ServerConnection source, String zone, NetMessage message) {
        switch (message) {
            case NetMessage.Alert a -> alerts.onZoneAlert(zone, a);
            case NetMessage.ProfileSync p -> onProfileSync(zone, p);
            case NetMessage.Punish p -> punishments.onZonePunish(zone, p);
            case NetMessage.Hello h -> onHello(source, zone, h);
            case NetMessage.Baselines b -> onBaselines(zone, b);
            case NetMessage.Identity i -> warn.warn("unexpected:" + zone, "Zone '" + zone
                    + "' sent an Identity message, which only the proxy sends; ignored.");
            case NetMessage.ProfileLoad l -> warn.warn("unexpected:" + zone, "Zone '" + zone
                    + "' sent a ProfileLoad message, which only the proxy sends; ignored.");
        }
    }

    /** Latest heuristic calibration table of every zone; the merged table goes back to all zones. */
    private final java.util.Map<String, byte[]> baselineTables = new java.util.concurrent.ConcurrentHashMap<>();

    private void onBaselines(String zone, NetMessage.Baselines b) {
        baselineTables.put(zone, b.data());
        byte[] merged;
        try {
            merged = dev.relaxedac.common.cortex.PopulationBaselines.mergeTables(baselineTables.values());
        } catch (java.io.IOException e) {
            warn.warn("baselines:" + zone, "Zone '" + zone + "' sent an unreadable calibration table; ignored.");
            baselineTables.remove(zone);
            return;
        }
        NetMessage.Baselines out = new NetMessage.Baselines("network", merged);
        for (com.velocitypowered.api.proxy.server.RegisteredServer server : plugin.proxy().getAllServers()) {
            for (Player p : server.getPlayersConnected()) {
                if (p.getCurrentServer().map(c -> bridge.send(c, out)).orElse(false)) break;
            }
        }
    }

    private void onProfileSync(String zone, NetMessage.ProfileSync sync) {
        Optional<Player> online = plugin.proxy().getPlayer(sync.player());
        String brand = online.map(Player::getClientBrand)
                .or(() -> sessions.peek(sync.player()).map(PlayerSession::brand))
                .orElse("");
        int protocol = online.map(p -> p.getProtocolVersion().getProtocol()).orElse(0);
        boolean bedrock = plugin.bedrock().isBedrock(sync.player());
        profiles.accept(zone, sync, bedrock, brand, protocol);
    }

    private void onHello(ServerConnection source, String zone, NetMessage.Hello hello) {
        Optional<ZoneRegistry.Zone> before = zones.zone(zone);
        ZoneRegistry.Zone now = zones.hello(zone, hello);
        boolean changed = before.map(b -> !b.version().equals(now.version()) || !b.platform().equals(now.platform()))
                .orElse(true);
        if (changed) {
            plugin.logger().info("Zone '{}' runs Relaxed AC {} on {} (Minecraft {}).", zone, now.version(),
                    now.platform(), now.minecraftVersion());
            if (!now.version().equals(RelaxedInfo.VERSION)) {
                plugin.logger().warn("Zone '{}' runs Relaxed AC {} but the proxy runs {}; keep versions in sync.",
                        zone, now.version(), RelaxedInfo.VERSION);
            }
        }
        bridge.send(source, new NetMessage.Identity(zone, RelaxedInfo.VERSION));
    }
}
