package dev.relaxedac.bukkit.replay;

import com.mojang.datafixers.util.Pair;
import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.nms.Nms;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Plays a saved clip to one staff member: a mannequin with the player's skin walks, looks, sneaks, swings and holds
 * what the player did, at the place it happened. It exists only as packets to that staff member: no entity in the
 * world, nobody else sees it, it cannot be hit and costs the server nothing but a few packets a tick. The action bar
 * shows where in the clip it is; at each flag the ghost glows and the alert is shown in chat.
 */
public final class ReplayViewer {
    private final RelaxedAC plugin;
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "RelaxedAC-replay-play");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Show> shows = new ConcurrentHashMap<>();
    private static Field profileField;

    public ReplayViewer(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    /** Starts {@code clip} for {@code staff} (main / its region thread). {@code speed}: 0.25 to 4. */
    public void play(Player staff, ReplayStore.Clip clip, double speed) {
        stop(staff.getUniqueId(), false);
        World w = Bukkit.getWorld(clip.world());
        if (w == null) {
            staff.sendMessage("§8[§bRAC§8] §cThe world " + clip.world() + " is not loaded.");
            return;
        }
        ReplayRecorder.Frames f = clip.frames();
        int fi = Math.max(0, Math.min(f.n - 1, clip.marks().get(0).frame()));
        Location at = new Location(w, f.x[fi], f.y[fi], f.z[fi]);
        // watch the moment of the flag from a few blocks to its side, in free air (never inside blocks); a staff
        // member already close by stays where it is
        if (!staff.getWorld().equals(w) || staff.getLocation().distanceSquared(at) > 40 * 40) {
            Location eye = watchSpot(at, f.yaw[fi]);
            eye.setDirection(at.toVector().add(new org.bukkit.util.Vector(0, 1, 0)).subtract(eye.toVector()));
            plugin.scheduler().teleport(staff, eye);
        }
        Show s = new Show(staff, clip, Math.max(0.25, Math.min(4.0, speed)));
        // the blocks the player placed and broke: shown to the viewer as they were at the start, then changed at their tick
        for (ReplayRecorder.Event ev : f.events) {
            if (ev.kind() == ReplayRecorder.EV_DROP) continue;
            org.bukkit.block.data.BlockData now = blockData(ev.now()), before = blockData(ev.before());
            if (now == null || before == null) continue;
            Location loc = new Location(w, ev.x(), ev.y(), ev.z());
            s.startBlocks.putIfAbsent(ev.x() + "," + ev.y() + "," + ev.z(), Map.entry(loc, before));
            s.blockSteps.add(new BlockStep(ev.frame(), loc, now));
        }
        s.create(f); // the entity object is made here, on the server thread; only packets go out from the clock
        shows.put(staff.getUniqueId(), s);
        long period = Math.round(50 / s.speed);
        s.task = clock.scheduleAtFixedRate(() -> {
            try {
                s.step();
            } catch (Throwable t) {
                plugin.debugError(staff.getName(), t);
                stop(staff.getUniqueId(), false);
            }
        }, 600, period, TimeUnit.MILLISECONDS); // a moment for the teleport (and the chunks there) first
    }

    /** Reads {@code file} off the server thread and plays it to {@code staff}. */
    public void playFile(Player staff, java.nio.file.Path file, double speed) {
        plugin.replays().async(() -> {
            try {
                ReplayStore.Clip clip = ReplayStore.read(file);
                plugin.scheduler().runAtEntity(staff, () -> play(staff, clip, speed));
            } catch (java.io.IOException e) {
                staff.sendMessage("§8[§bRAC§8] §cThat replay could not be read: " + e.getMessage());
            }
        });
    }

    public boolean stop(UUID staff, boolean say) {
        Show s = shows.remove(staff);
        if (s == null) return false;
        if (s.task != null) s.task.cancel(false);
        s.remove();
        // the world as it really is again, where the replay showed other blocks
        for (Map.Entry<Location, org.bukkit.block.data.BlockData> e : s.startBlocks.values()) {
            Location loc = e.getKey();
            plugin.scheduler().runAtLocation(loc, () -> {
                if (s.staff.isOnline() && s.staff.getWorld().equals(loc.getWorld())) s.staff.sendBlockChange(loc, loc.getBlock().getBlockData());
            });
        }
        if (say) s.chat("§8[§bRAC§8] §7Replay stopped.");
        return true;
    }

    public void shutdown() {
        for (UUID u : List.copyOf(shows.keySet())) stop(u, false);
        clock.shutdownNow();
    }

    private record BlockStep(int frame, Location loc, org.bukkit.block.data.BlockData data) {}

    private record DropStep(int frame, ItemEntity item, Vec3 pos, Vec3 motion) {}

    private static org.bukkit.block.data.BlockData blockData(String s) {
        try {
            return Bukkit.createBlockData(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private final class Show {
        final Map<String, Map.Entry<Location, org.bukkit.block.data.BlockData>> startBlocks = new java.util.LinkedHashMap<>();
        final List<BlockStep> blockSteps = new java.util.ArrayList<>();
        final List<DropStep> drops = new java.util.ArrayList<>();
        final List<Integer> dropped = new java.util.ArrayList<>();
        final Player staff;
        final ReplayStore.Clip clip;
        final double speed;
        ScheduledFuture<?> task;
        Mannequin ghost;
        boolean spawned;
        int frame = -1;
        String heldNow = "";
        boolean sneakNow, glowNow;

        Show(Player staff, ReplayStore.Clip clip, double speed) {
            this.staff = staff;
            this.clip = clip;
            this.speed = speed;
        }

        void send(Packet<?> p) {
            ServerPlayer sp = Nms.handle(staff);
            sp.connection.send(p);
        }

        void chat(String text) { send(new ClientboundSystemChatPacket(Component.literal(text), false)); }

        void step() {
            if (!staff.isOnline()) {
                stop(staff.getUniqueId(), false);
                return;
            }
            ReplayRecorder.Frames f = clip.frames();
            frame++;
            if (frame >= f.n) {
                stop(staff.getUniqueId(), false);
                chat("§8[§bRAC§8] §7Replay of §f" + clip.name() + "§7 ended. §8(/rac replay " + clip.name() + " to list, again: click it there)");
                return;
            }
            int i = frame;
            if (!spawned) spawn(f);
            boolean sneak = (f.bits[i] & ReplayRecorder.SNEAK) != 0;
            ReplayStore.Mark near = null;
            for (ReplayStore.Mark m : clip.marks()) {
                if (Math.abs(m.frame() - i) <= 8) near = m;
                if (m.frame() == i) {
                    chat("§8[§bRAC§8] §c✖ §f" + clip.name() + " §c" + cap(m.check()) + " (" + m.type() + ")§7 here: §f"
                            + dev.relaxedac.common.style.PlainReason.of(m.check(), m.type(), m.details()));
                }
            }
            boolean glow = near != null;
            if (sneak != sneakNow || glow != glowNow) {
                sneakNow = sneak;
                glowNow = glow;
                ghost.setShiftKeyDown(sneak);
                ghost.setPose(sneak ? Pose.CROUCHING : Pose.STANDING);
                ghost.setGlowingTag(glow);
                List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> dirty = ghost.getEntityData().packDirty();
                if (dirty != null && !dirty.isEmpty()) send(new ClientboundSetEntityDataPacket(ghost.getId(), dirty));
            }
            if (!heldNow.equals(f.held[i])) {
                heldNow = f.held[i];
                send(new ClientboundSetEquipmentPacket(ghost.getId(), List.of(Pair.of(EquipmentSlot.MAINHAND, item(heldNow)))));
            }
            ghost.setPos(f.x[i], f.y[i], f.z[i]);
            send(ClientboundTeleportEntityPacket.teleport(ghost.getId(),
                    new PositionMoveRotation(new Vec3(f.x[i], f.y[i], f.z[i]), Vec3.ZERO, f.yaw[i], f.pitch[i]), Set.of(),
                    (f.bits[i] & ReplayRecorder.GROUND) != 0));
            send(new ClientboundRotateHeadPacket(ghost, Mth.packDegrees(f.yaw[i])));
            if ((f.bits[i] & (ReplayRecorder.SWING | ReplayRecorder.ATTACK)) != 0) send(new ClientboundAnimatePacket(ghost, 0));
            for (BlockStep b : blockSteps) if (b.frame() == i) staff.sendBlockChange(b.loc(), b.data());
            for (DropStep d : drops) {
                if (d.frame() != i) continue;
                send(new ClientboundAddEntityPacket(d.item().getId(), UUID.randomUUID(), d.pos().x, d.pos().y, d.pos().z, 0, 0,
                        EntityTypes.ITEM, 0, d.motion(), 0));
                List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> data = d.item().getEntityData().getNonDefaultValues();
                if (data != null && !data.isEmpty()) send(new ClientboundSetEntityDataPacket(d.item().getId(), data));
                send(new ClientboundAnimatePacket(ghost, 0));
                dropped.add(d.item().getId());
            }
            double t = (f.time[i] - flagTime()) / 1000.0;
            StringBuilder bar = new StringBuilder("§cReplay §f").append(clip.name()).append(" §8· §7")
                    .append(cap(clip.marks().get(0).check())).append(" (").append(clip.marks().get(0).type()).append(")")
                    .append(" §8· ").append(t < 0 ? "§f" : "§c").append(String.format(Locale.ROOT, "%+.1f s", t));
            if (speed != 1.0) bar.append(" §8· §7").append(String.format(Locale.ROOT, "%.2gx", speed));
            if ((f.bits[i] & ReplayRecorder.ATTACK) != 0) bar.append(" §c⚔");
            if ((f.bits[i] & ReplayRecorder.DIG) != 0) bar.append(" §e⛏");
            if ((f.bits[i] & ReplayRecorder.PLACE) != 0) bar.append(" §a▣");
            send(new ClientboundSetActionBarTextPacket(Component.literal(bar.toString())));
        }

        long flagTime() {
            int m = clip.marks().get(0).frame();
            return clip.frames().time[Math.max(0, Math.min(clip.frames().n - 1, m))];
        }

        void create(ReplayRecorder.Frames f) {
            ServerPlayer sp = Nms.handle(staff);
            ghost = Mannequin.create(EntityTypes.MANNEQUIN, sp.level());
            ghost.setPos(f.x[0], f.y[0], f.z[0]);
            ghost.setCustomName(Component.literal("§c" + clip.name() + " §7(replay)"));
            ghost.setCustomNameVisible(true);
            ghost.setNoGravity(true);
            profile(ghost, clip.uuid(), clip.name());
            // dropped items fly out of the ghost's hand the way the game throws them (minus the random spread)
            for (ReplayRecorder.Event ev : f.events) {
                if (ev.kind() != ReplayRecorder.EV_DROP || ev.frame() < 0 || ev.frame() >= f.n) continue;
                int k = ev.frame();
                double eye = f.y[k] + ((f.bits[k] & ReplayRecorder.SNEAK) != 0 ? 1.27 : 1.62) - 0.3;
                float yr = f.yaw[k] * Mth.DEG_TO_RAD, pr = f.pitch[k] * Mth.DEG_TO_RAD;
                Vec3 motion = new Vec3(-Mth.sin(yr) * Mth.cos(pr) * 0.3, -Mth.sin(pr) * 0.3 + 0.1, Mth.cos(yr) * Mth.cos(pr) * 0.3);
                ItemEntity it = new ItemEntity(sp.level(), f.x[k], eye, f.z[k], item(ev.now()));
                drops.add(new DropStep(k, it, new Vec3(f.x[k], eye, f.z[k]), motion));
            }
        }

        void spawn(ReplayRecorder.Frames f) {
            spawned = true;
            for (Map.Entry<Location, org.bukkit.block.data.BlockData> e : startBlocks.values()) staff.sendBlockChange(e.getKey(), e.getValue());
            send(new ClientboundAddEntityPacket(ghost.getId(), UUID.randomUUID(), f.x[0], f.y[0], f.z[0], f.pitch[0], f.yaw[0],
                    EntityTypes.MANNEQUIN, 0, Vec3.ZERO, f.yaw[0]));
            List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> all = ghost.getEntityData().getNonDefaultValues();
            if (all != null && !all.isEmpty()) send(new ClientboundSetEntityDataPacket(ghost.getId(), all));
            ghost.getEntityData().packDirty();
        }

        void remove() {
            if (!spawned || !staff.isOnline()) return;
            send(new ClientboundRemoveEntitiesPacket(ghost.getId()));
            if (!dropped.isEmpty()) send(new ClientboundRemoveEntitiesPacket(dropped.stream().mapToInt(Integer::intValue).toArray()));
            send(new ClientboundSetActionBarTextPacket(Component.literal("")));
        }
    }

    /** Beside {@code at} (to the right of where the player looked), 2 blocks up, moved up until there is room to stand. */
    private static Location watchSpot(Location at, float yaw) {
        double r = Math.toRadians(yaw + 90);
        Location c = at.clone().add(-Math.sin(r) * 5, 2, Math.cos(r) * 5);
        World w = at.getWorld();
        for (int up = 0; up < 40; up++) {
            int x = c.getBlockX(), y = c.getBlockY() + up, z = c.getBlockZ();
            if (y >= w.getMaxHeight() - 2) break;
            if (w.getBlockAt(x, y, z).isPassable() && w.getBlockAt(x, y + 1, z).isPassable()) {
                return new Location(w, c.getX(), y, c.getZ());
            }
        }
        return at.clone().add(0, 3, 0);
    }

    /** The skin: of the player itself when it is online (no lookup), else looked up by the client from its UUID. */
    @SuppressWarnings("unchecked")
    private static void profile(Mannequin m, UUID uuid, String name) {
        try {
            if (profileField == null) {
                Field f = Mannequin.class.getDeclaredField("DATA_PROFILE");
                f.setAccessible(true);
                profileField = f;
            }
            Player online = Bukkit.getPlayer(uuid);
            ResolvableProfile p = online != null ? ResolvableProfile.createResolved(Nms.handle(online).getGameProfile())
                    : ResolvableProfile.createUnresolved(uuid);
            m.getEntityData().set((EntityDataAccessor<ResolvableProfile>) profileField.get(null), p);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // the default mannequin skin: still shows every move
        }
    }

    private static ItemStack item(String id) {
        try {
            var item = BuiltInRegistries.ITEM.getValue(Identifier.parse(id));
            return item == null ? ItemStack.EMPTY : new ItemStack(item);
        } catch (RuntimeException e) {
            return ItemStack.EMPTY;
        }
    }

    private static String cap(String s) {
        return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
