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
        try {
            codec = new NetCodec(secret);
        } catch (RuntimeException e) {
            // a bad secret (too short, say) turns the network link off, not the anticheat
            codec = null;
            plugin.getLogger().warning("Network link disabled: " + e.getMessage()
                    + " (network.secret must be the same 16+ character secret as on the proxy).");
            return;
        }
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, RelaxedInfo.CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, RelaxedInfo.CHANNEL, this);
    }

    public void disable() {
        codec = null;
        try {
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, RelaxedInfo.CHANNEL);
            Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, RelaxedInfo.CHANNEL, this);
        } catch (Throwable ignored) {
        }
    }

    public boolean active() { return codec != null; }

    /** The name the proxy knows this zone by (falls back to server-name from the config). */
    public String zoneName() { return networkName != null ? networkName : plugin.config().serverName; }

    private void send(NetMessage msg) { send(msg, null); }

    /** Messages about a player who left while nobody else was online to carry them (oldest dropped first). */
    private final java.util.ArrayDeque<Pending> undelivered = new java.util.ArrayDeque<>();
    private static final int UNDELIVERED_MAX = 256;
    /** Past this a held message is dropped: a newer profile from another server may be at the proxy by then. */
    private static final long UNDELIVERED_TTL_MS = 120_000;

    private record Pending(byte[] data, long at) {
    }

    /**
     * Plugin messages travel through a player's connection: any other online player will do. The player who is
     * leaving cannot carry one (the proxy has closed that connection already); with nobody else online it waits
     * for the next player to join.
     */
    private void send(NetMessage msg, UUID leaving) {
        NetCodec c = codec;
        if (c == null || !plugin.isEnabled()) return;
        byte[] data = c.encode(msg);
        if (deliver(data, leaving)) return;
        if (leaving != null) {
            synchronized (undelivered) {
                if (undelivered.size() >= UNDELIVERED_MAX) undelivered.pollFirst();
                undelivered.addLast(new Pending(data, System.currentTimeMillis()));
            }
        }
    }

    private boolean deliver(byte[] data, UUID leaving) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (leaving != null && p.getUniqueId().equals(leaving)) continue;
            try {
                p.sendPluginMessage(plugin, RelaxedInfo.CHANNEL, data);
                return true;
            } catch (IllegalArgumentException | IllegalStateException e) {
                // shutting down or this player is leaving too: try the next
            }
        }
        return false;
    }

    private void flushUndelivered(Player carrier) {
        while (true) {
            Pending next;
            synchronized (undelivered) {
                next = undelivered.pollFirst();
            }
            if (next == null) return;
            if (System.currentTimeMillis() - next.at() > UNDELIVERED_TTL_MS) continue;
            try {
                carrier.sendPluginMessage(plugin, RelaxedInfo.CHANNEL, next.data());
            } catch (IllegalArgumentException | IllegalStateException e) {
                synchronized (undelivered) {
                    undelivered.addFirst(next);
                }
                return;
            }
        }
    }

    public void onJoin(Player p) {
        boolean waiting;
        synchronized (undelivered) {
            waiting = !undelivered.isEmpty();
        }
        if (codec != null && waiting) plugin.scheduler().runAtEntity(p, () -> flushUndelivered(p));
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

    public void sendProfile(RacPlayer p) { sendProfile(p, false); }

    /** {@code leaving}: the player is quitting this server, so their own connection cannot carry it. */
    public void sendProfile(RacPlayer p, boolean leaving) {
        if (codec == null) return;
        var snap = p.cortex().cortex() == null ? null : p.cortex().cortex().networkSnapshot();
        Map<String, Double> vls = new java.util.HashMap<>();
        p.checks().all().forEach(c -> {
            if (c.vl > 0) vls.put(c.name, c.vl);
        });
        // the Cortex detectors' own VLs ("Cortex.<type>"), which the next server's importNetwork reads back
        if (snap != null && snap.checkVl() != null) {
            snap.checkVl().forEach((k, v) -> {
                if (v != null && Double.isFinite(v) && v > 0) vls.merge(k, v, Math::max);
            });
        }
        double suspicion = snap == null ? 0 : snap.suspicion();
        send(new NetMessage.ProfileSync(p.uuid, p.name, zoneName(), suspicion, vls,
                snap == null ? 0 : snap.xrayChiSquare(), snap == null ? 0 : snap.xrayTrials(),
                snap == null ? 0 : snap.combatScore(), p.bedrock(), System.currentTimeMillis()), leaving ? p.uuid : null);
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
