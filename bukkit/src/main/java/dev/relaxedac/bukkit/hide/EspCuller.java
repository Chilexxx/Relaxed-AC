package dev.relaxedac.bukkit.hide;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.nms.Nms;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Anti-ESP: a player that another player cannot possibly see (every line from the viewer's eye, and from where
 * its third-person camera can be, to the other's body runs into solid blocks) is not sent to that viewer at all.
 * ESP, tracers, nametags through walls and radar mods then have nothing to draw; the tab list is untouched.
 * <p>
 * The other's body is taken a block wider than it is, so someone stepping around a corner is sent a moment
 * before the first pixel of it could show. Within 4 blocks nobody is hidden (a fight around a pillar), nor is a
 * glowing player (the outline is meant to show through walls), nor anyone riding with the viewer.
 * <p>
 * Hiding sends the client a removal; showing again sends what the server sends when it starts tracking an
 * entity (from the server's own tracker, so equipment, effects and passengers are all there). The packet filter
 * drops the server's own spawn packets for a hidden player.
 */
public final class EspCuller {
    private static final double NEVER_WITHIN = 4.0, RANGE = 160.0;

    private final RelaxedAC plugin;
    private static Method trackedOf;
    private static Field entityMap, serverEntity, seenBy;
    private static boolean reflectionFailed;

    EspCuller(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    /** Every other server tick, on the main thread. */
    void tick(boolean enabled) {
        for (RacPlayer rp : plugin.players()) {
            Player v = rp.bukkit;
            if (!v.isOnline()) continue;
            ServerPlayer sv;
            try {
                sv = Nms.handle(v);
            } catch (RuntimeException e) {
                continue;
            }
            Set<Integer> culled = rp.culled;
            boolean active = enabled && !reflectionFailed && v.getGameMode() != GameMode.SPECTATOR
                    && !v.hasPermission("relaxedac.see-underground");
            if (!active) {
                if (!culled.isEmpty()) revealAll(sv, culled);
                continue;
            }
            ServerLevel level = sv.level();
            Vec3 eye = sv.getEyePosition(), look = sv.getLookAngle();
            Vec3[] cams = {eye, eye.subtract(look.scale(4.0)), eye.add(look.scale(4.0))};
            Set<Integer> seen = new HashSet<>();
            for (ServerPlayer t : level.players()) {
                if (t == sv || t.isSpectator()) continue;
                double d2 = t.distanceToSqr(sv);
                if (d2 > RANGE * RANGE) continue;
                int id = t.getId();
                seen.add(id);
                boolean hide = d2 > NEVER_WITHIN * NEVER_WITHIN && !t.isCurrentlyGlowing()
                        && t.getRootVehicle() != sv.getRootVehicle() && !visible(level, cams, t.getBoundingBox().inflate(1.0, 0.5, 1.0));
                boolean was = culled.contains(id);
                if (hide && !was) {
                    culled.add(id);
                    sv.connection.send(new ClientboundRemoveEntitiesPacket(id));
                } else if (!hide && was) {
                    culled.remove(id);
                    reveal(sv, t);
                }
            }
            // gone out of range, another world, logged out: shown again if the server still tracks it
            for (Iterator<Integer> it = culled.iterator(); it.hasNext(); ) {
                int id = it.next();
                if (seen.contains(id)) continue;
                it.remove();
                Entity e = level.getEntity(id);
                if (e != null) reveal(sv, e);
            }
        }
    }

    private void revealAll(ServerPlayer sv, Set<Integer> culled) {
        List<Integer> ids = new ArrayList<>(culled);
        culled.clear();
        for (int id : ids) {
            Entity e = sv.level().getEntity(id);
            if (e != null) reveal(sv, e);
        }
    }

    /** True when a straight line from one of the cameras reaches a corner or the middle of {@code box}. */
    private static boolean visible(ServerLevel level, Vec3[] cams, AABB box) {
        double[] xs = {box.minX, box.maxX}, ys = {box.minY, box.maxY}, zs = {box.minZ, box.maxZ};
        Vec3 mid = box.getCenter();
        for (Vec3 c : cams) {
            if (!blocked(level, c.x, c.y, c.z, mid.x, mid.y, mid.z)) return true;
            for (double x : xs) for (double y : ys) for (double z : zs) if (!blocked(level, c.x, c.y, c.z, x, y, z)) return true;
        }
        return false;
    }

    /**
     * Walks the blocks the line passes (not the one it starts in: an eye in a block still sees out, nor the one
     * it ends in) and stops at the first full opaque block. Unloaded chunks count as open.
     */
    private static boolean blocked(ServerLevel level, double x0, double y0, double z0, double x1, double y1, double z1) {
        int x = floor(x0), y = floor(y0), z = floor(z0);
        int ex = floor(x1), ey = floor(y1), ez = floor(z1);
        double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
        int sx = Integer.signum(ex - x), sy = Integer.signum(ey - y), sz = Integer.signum(ez - z);
        double tdx = dx == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dx), tdy = dy == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dy),
                tdz = dz == 0 ? Double.MAX_VALUE : Math.abs(1.0 / dz);
        double tx = dx == 0 ? Double.MAX_VALUE : (sx > 0 ? x + 1 - x0 : x0 - x) * tdx;
        double ty = dy == 0 ? Double.MAX_VALUE : (sy > 0 ? y + 1 - y0 : y0 - y) * tdy;
        double tz = dz == 0 ? Double.MAX_VALUE : (sz > 0 ? z + 1 - z0 : z0 - z) * tdz;
        int steps = Math.abs(ex - x) + Math.abs(ey - y) + Math.abs(ez - z);
        int minY = level.getMinY(), maxY = level.getMaxY();
        LevelChunk chunk = null;
        int ccx = Integer.MIN_VALUE, ccz = Integer.MIN_VALUE;
        for (int i = 0; i < steps - 1; i++) {
            if (tx < ty && tx < tz) {
                x += sx;
                tx += tdx;
            } else if (ty < tz) {
                y += sy;
                ty += tdy;
            } else {
                z += sz;
                tz += tdz;
            }
            if (y < minY || y > maxY) continue;
            if ((x >> 4) != ccx || (z >> 4) != ccz) {
                ccx = x >> 4;
                ccz = z >> 4;
                chunk = level.getChunkSource().getChunkNow(ccx, ccz);
            }
            if (chunk == null) continue;
            LevelChunkSection s = chunk.getSection(chunk.getSectionIndex(y));
            if (s.hasOnlyAir()) continue;
            if (s.getBlockState(x & 15, y & 15, z & 15).canOcclude()) return true;
        }
        return false;
    }

    private static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    /** Sends {@code e} to {@code viewer} again the way the tracker does when it starts tracking it. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void reveal(ServerPlayer viewer, Entity e) {
        try {
            Object tracked = tracked(e);
            if (tracked == null) return;
            if (!((Set<?>) seenBy.get(tracked)).contains(viewer.connection)) return; // the server does not send it now
            ServerEntity se = (ServerEntity) serverEntity.get(tracked);
            List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
            se.sendPairingData(viewer, (java.util.function.Consumer) (Object p) -> out.add((Packet<? super ClientGamePacketListener>) p));
            if (!out.isEmpty()) viewer.connection.send(new ClientboundBundlePacket(out));
        } catch (ReflectiveOperationException | RuntimeException ex) {
            reflectionFailed = true;
            plugin.getLogger().warning("Anti-ESP is off: this server's entity tracker is not the vanilla one (" + ex + ")");
        }
    }

    private static Object tracked(Entity e) throws ReflectiveOperationException {
        if (trackedOf == null && entityMap == null) {
            try {
                trackedOf = Entity.class.getMethod("moonrise$getTrackedEntity"); // Paper
            } catch (NoSuchMethodException none) {
                entityMap = net.minecraft.server.level.ChunkMap.class.getDeclaredField("entityMap");
                entityMap.setAccessible(true);
            }
            Class<?> te = Class.forName("net.minecraft.server.level.ChunkMap$TrackedEntity");
            serverEntity = te.getDeclaredField("serverEntity");
            serverEntity.setAccessible(true);
            seenBy = te.getDeclaredField("seenBy");
            seenBy.setAccessible(true);
        }
        if (trackedOf != null) return trackedOf.invoke(e);
        Map<?, ?> map = (Map<?, ?>) entityMap.get(((ServerLevel) e.level()).getChunkSource().chunkMap);
        return map.get(e.getId());
    }
}
