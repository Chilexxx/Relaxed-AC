package dev.relaxedac.bukkit.platform;

import net.minecraft.SharedConstants;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Who is on the other end of a connection: Bedrock (Geyser / Floodgate) players and Java clients
 * that join through a protocol translator (ViaVersion) cannot be predicted 1:1 and get lenient checks.
 * Every lookup is reflective, so none of these plugins is required.
 */
public final class ClientDetector {
    private Object floodgateApi;
    private Method floodgateIs;
    private Object geyserApi;
    private Method geyserIs;
    private Object viaApi;
    private Method viaVersion;

    public ClientDetector() {
        try {
            Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            floodgateApi = c.getMethod("getInstance").invoke(null);
            floodgateIs = c.getMethod("isFloodgatePlayer", UUID.class);
        } catch (Throwable ignored) {
        }
        try {
            Class<?> c = Class.forName("org.geysermc.geyser.api.GeyserApi");
            geyserApi = c.getMethod("api").invoke(null);
            geyserIs = geyserApi.getClass().getMethod("isBedrockPlayer", UUID.class);
        } catch (Throwable ignored) {
        }
        try {
            if (Bukkit.getPluginManager().getPlugin("ViaVersion") != null) {
                Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
                viaApi = via.getMethod("getAPI").invoke(null);
                viaVersion = viaApi.getClass().getMethod("getPlayerVersion", UUID.class);
            }
        } catch (Throwable ignored) {
        }
    }

    public boolean isBedrock(Player p) {
        UUID id = p.getUniqueId();
        try {
            if (floodgateIs != null && (boolean) floodgateIs.invoke(floodgateApi, id)) return true;
        } catch (Throwable ignored) {
        }
        try {
            if (geyserIs != null && (boolean) geyserIs.invoke(geyserApi, id)) return true;
        } catch (Throwable ignored) {
        }
        // Floodgate's linked/unlinked Bedrock UUIDs start with 16 zero bytes
        return id.getMostSignificantBits() == 0L;
    }

    /** Protocol version the client really speaks (differs from the server's behind ViaVersion). */
    public int protocol(Player p) {
        try {
            if (viaVersion != null) return (int) viaVersion.invoke(viaApi, p.getUniqueId());
        } catch (Throwable ignored) {
        }
        return SharedConstants.getProtocolVersion();
    }

    public boolean isNative(Player p) {
        return protocol(p) == SharedConstants.getProtocolVersion();
    }
}
