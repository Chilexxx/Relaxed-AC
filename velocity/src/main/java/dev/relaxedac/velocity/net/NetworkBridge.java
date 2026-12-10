package dev.relaxedac.velocity.net;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.net.NetCodec;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.util.Priority;
import dev.relaxedac.velocity.util.RateLimitedLog;
import org.slf4j.Logger;

/**
 * The {@code relaxedac:net} plugin channel. Messages on it are never forwarded: messages from
 * clients are forgery attempts and dropped; messages from zones must carry a valid HMAC.
 */
public final class NetworkBridge {
    public static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(RelaxedInfo.CHANNEL);
    private static final int MAX_BYTES = 256 * 1024;

    /** Receives authenticated zone messages; {@code zone} is the sender's server name. */
    @FunctionalInterface
    public interface MessageHandler {
        void handle(ServerConnection source, String zone, NetMessage message);
    }

    private final ProxyServer proxy;
    private final Logger logger;
    private final RateLimitedLog warn;
    private final ZoneRegistry zones;
    private volatile NetCodec codec;
    private volatile MessageHandler handler = (source, zone, message) -> {
    };

    public NetworkBridge(ProxyServer proxy, Logger logger, RateLimitedLog warn, ZoneRegistry zones) {
        this.proxy = proxy;
        this.logger = logger;
        this.warn = warn;
        this.zones = zones;
    }

    public void register(MessageHandler handler) {
        this.handler = handler;
        proxy.getChannelRegistrar().register(CHANNEL);
    }

    public void unregister() {
        proxy.getChannelRegistrar().unregister(CHANNEL);
    }

    /** Installs the network secret; returns false (and disables zone messaging) if it is invalid. */
    public boolean setSecret(String secret) {
        try {
            codec = new NetCodec(secret);
            return true;
        } catch (IllegalArgumentException e) {
            codec = null;
            return false;
        }
    }

    public boolean ready() {
        return codec != null;
    }

    @Subscribe(priority = Priority.FIRST)
    public void onPluginMessage(PluginMessageEvent event) {
        if (!RelaxedInfo.CHANNEL.equals(event.getIdentifier().getId())) return;
        // Whatever happens below, this channel is never forwarded to the other side.
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        try {
            if (event.getSource() instanceof Player p) {
                warn.warn("forgery:" + p.getUniqueId(), "Dropped a " + RelaxedInfo.CHANNEL + " message sent by the client of "
                        + p.getUsername() + " (" + p.getRemoteAddress() + "). Only zones may use this channel: "
                        + "possible forgery attempt.");
                return;
            }
            if (!(event.getSource() instanceof ServerConnection conn)) return;
            String zone = conn.getServerInfo().getName();
            NetCodec c = codec;
            if (c == null) {
                warn.warn("nosecret", "Ignoring a Relaxed AC message from zone '" + zone
                        + "': the proxy has no valid network.secret (see config.yml).");
                return;
            }
            byte[] data = event.getData();
            if (data == null || data.length > MAX_BYTES) {
                warn.warn("size:" + zone, "Dropped an oversized Relaxed AC message from zone '" + zone + "'.");
                return;
            }
            NetMessage message;
            try {
                message = c.decode(data);
            } catch (SecurityException e) {
                warn.warn("reject:" + zone, "Rejected a Relaxed AC message from zone '" + zone + "' (" + e.getMessage()
                        + "). Make sure its network.secret matches the proxy's and its clock is in sync.");
                return;
            }
            zones.seen(zone);
            handler.handle(conn, zone, message);
        } catch (RuntimeException e) {
            logger.error("Error while handling a Relaxed AC network message", e);
        }
    }

    /** Signs and sends a message to the zone behind {@code connection}. */
    public boolean send(ServerConnection connection, NetMessage message) {
        NetCodec c = codec;
        if (c == null) return false;
        try {
            return connection.sendPluginMessage(CHANNEL, c.encode(message));
        } catch (RuntimeException e) {
            warn.warn("send", "Could not send a Relaxed AC message to zone '"
                    + connection.getServerInfo().getName() + "': " + e);
            return false;
        }
    }
}
