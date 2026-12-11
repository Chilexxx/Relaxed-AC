package dev.relaxedac.bukkit.net;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.alert.AlertManager;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.net.NetCodec;
import dev.relaxedac.common.net.NetMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zone side of the Velocity link: signed messages on {@code relaxedac:net}. Alerts and profiles go to
 * the proxy (which relays alerts to staff in every zone and carries profiles between zones); the
 * proxy sends back the zone's name and the profile a joining player built up elsewhere.
 */
public final class NetworkBridge implements PluginMessageListener {
    private final RelaxedAC plugin;
    private volatile NetCodec codec;
    private volatile String networkName;
    private volatile boolean helloSent;
    /** Profiles that arrived before the player's join was handled, with their arrival time. */
    private final Map<UUID, Held> loads = new ConcurrentHashMap<>();

    private record Held(NetMessage.ProfileLoad load, long at) {}

    /** How long a profile waits for its player's join: it is sent about a second after the proxy connects them. */
    private static final long HOLD_MS = 30_000L;

    public NetworkBridge(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        String secret = plugin.config().networkSecret;
        if (!plugin.config().networkEnabled || secret == null || secret.isBlank()) {
            codec = null;
            return;
        }
        codec = new NetCodec(secret);
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, RelaxedInfo.CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, RelaxedInfo.CHANNEL, this);
    }

    public void disable() {
        try {
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, RelaxedInfo.CHANNEL);
            Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, RelaxedInfo.CHANNEL, this);
        } catch (Throwable ignored) {
        }
    }

    public boolean active() { return codec != null; }

    /** The name the proxy knows this zone by (falls back to server-name from the config). */
    public String zoneName() { return networkName != null ? networkName : plugin.config().serverName; }

    private void send(NetMessage msg) {
        NetCodec c = codec;
        if (c == null || !plugin.isEnabled()) return;
        byte[] data = c.encode(msg);
        // plugin messages travel through a player's connection: any online player will do
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                p.sendPluginMessage(plugin, RelaxedInfo.CHANNEL, data);
            } catch (IllegalArgumentException | IllegalStateException e) {
                // shutting down or the player is leaving: nothing to deliver through
            }
            return;
        }
    }

    public void onJoin(Player p) {
        if (codec != null && !helloSent) {
            helloSent = true;
            plugin.scheduler().runAtEntity(p, () -> send(new NetMessage.Hello(Bukkit.getName(), RelaxedInfo.VERSION, Bukkit.getBukkitVersion())));
        }
    }

    public void sendAlert(AlertManager.Flag f, int count) {
        if (codec == null) return;
        send(new NetMessage.Alert(f.uuid(), f.name(), zoneName(), f.check(), f.type(), f.category(), f.vl(), count,
                f.details(), f.bedrock(), f.ping(), f.time(), f.punish()));
    }

    public void sendProfile(RacPlayer p) {
        if (codec == null) return;
        var snap = p.cortex().cortex() == null ? null : p.cortex().cortex().networkSnapshot();
        Map<String, Double> vls = new java.util.HashMap<>();
        p.checks().all().forEach(c -> {
            if (c.vl > 0) vls.put(c.name, c.vl);
        });
        double suspicion = snap == null ? 0 : snap.suspicion();
        send(new NetMessage.ProfileSync(p.uuid, p.name, zoneName(), suspicion, vls,
                snap == null ? 0 : snap.xrayChiSquare(), snap == null ? 0 : snap.xrayTrials(),
                snap == null ? 0 : snap.combatScore(), p.bedrock(), System.currentTimeMillis()));
    }

    /** Shares this zone's heuristic calibration so the whole network calibrates together. */
    public void sendBaselines(byte[] table) {
        if (codec == null) return;
        send(new NetMessage.Baselines(zoneName(), table));
    }

    /** Profile the player built up in other zones (null if none arrived). */
    public NetMessage.ProfileLoad takeLoad(UUID uuid) {
        Held h = loads.remove(uuid);
        return h == null || System.currentTimeMillis() - h.at() > HOLD_MS ? null : h.load();
    }

    /** The player left: a profile still waiting for them is stale by their next join. */
    public void forget(UUID uuid) { loads.remove(uuid); }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!RelaxedInfo.CHANNEL.equals(channel) || codec == null) return;
        NetMessage msg;
        try {
            msg = codec.decode(message);
        } catch (Throwable t) {
            return; // unsigned, forged or stale: ignored
        }
        if (msg instanceof NetMessage.Identity id) {
            networkName = id.serverName();
        } else if (msg instanceof NetMessage.Baselines b) {
            try {
                plugin.cortexEngine().baselines().setNetwork(b.data());
            } catch (java.io.IOException ignored) {
                // unreadable: keep using local calibration
            }
        } else if (msg instanceof NetMessage.ProfileLoad load) {
            RacPlayer rp = plugin.player(load.player());
            if (rp != null) {
                rp.execute(() -> plugin.applyProfile(rp, load)); // already joined: applied now, never kept
            } else {
                long now = System.currentTimeMillis();
                loads.values().removeIf(h -> now - h.at() > HOLD_MS);
                loads.put(load.player(), new Held(load, now));
            }
        }
    }
}
