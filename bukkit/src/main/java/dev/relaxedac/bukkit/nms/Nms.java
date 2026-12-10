package dev.relaxedac.bukkit.nms;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Bridges from the Bukkit API to vanilla classes. Minecraft 26.x ships unobfuscated and both Paper and
 * Spigot use Mojang names at runtime with an unversioned CraftBukkit package, so a handful of
 * reflective lookups (done once) are all that is needed.
 */
public final class Nms {
    private static final MethodHandle GET_HANDLE;
    private static final MethodHandle CONNECTION_FIELD;
    private static final MethodHandle CHANNEL_FIELD;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> craftPlayer = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer");
            Method getHandle = craftPlayer.getMethod("getHandle");
            GET_HANDLE = lookup.unreflect(getHandle);
            Field conn = ServerCommonPacketListenerImpl.class.getDeclaredField("connection");
            conn.setAccessible(true);
            CONNECTION_FIELD = lookup.unreflectGetter(conn);
            Field ch = Connection.class.getDeclaredField("channel");
            ch.setAccessible(true);
            CHANNEL_FIELD = lookup.unreflectGetter(ch);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private Nms() {
    }

    public static ServerPlayer handle(Player player) {
        try {
            return (ServerPlayer) GET_HANDLE.invoke(player);
        } catch (Throwable t) {
            throw new IllegalStateException("CraftPlayer.getHandle failed", t);
        }
    }

    public static Connection connection(ServerPlayer player) {
        try {
            return (Connection) CONNECTION_FIELD.invoke(player.connection);
        } catch (Throwable t) {
            throw new IllegalStateException("connection lookup failed", t);
        }
    }

    public static Channel channel(Player player) {
        try {
            return (Channel) CHANNEL_FIELD.invoke(connection(handle(player)));
        } catch (Throwable t) {
            throw new IllegalStateException("channel lookup failed", t);
        }
    }

    public static int stateId(BlockState state) {
        return Block.getId(state);
    }
}
