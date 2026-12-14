package dev.relaxedac.bukkit.replay;

import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.datafixers.util.Pair;
import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.nms.Nms;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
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
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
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
 * Plays a saved clip to one staff member: mannequins with the players' skins walk, look, sneak, swing, eat, dig and
 * wear what the players did, at the place it happened: the flagged player and the players that were near it. They
 * exist only as packets to that staff member: no entity in the world, nobody else sees them, they cannot be hit and
 * cost the server nothing but a few packets a tick. Blocks the player placed and broke change on the viewer's screen
 * only, and its dropped items fly. The action bar shows where in the clip it is; at each flag the ghost glows and the
 * alert is shown in chat.
 * <p>
 * The free camera: the viewer's client becomes a spectator on its own screen only, so it flies through everything
 * (or looks through the flagged player's eyes, {@link #pov}). Its movements are kept back by the anticheat, so on the
 * server, for everyone else, it keeps standing where it was; at the end its client is put back there.
 */
public final class ReplayViewer {
    private final RelaxedAC plugin;
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "RelaxedAC-replay-play");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Show> shows = new ConcurrentHashMap<>();
    /** Ghosts show within this many blocks of the viewer's body: always inside the area its client simulates. */
    private static final double SHOW_RANGE = 48;
    private static Field profileField, flagsField, descriptionField;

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
        Show s = new Show(staff, clip, Math.max(0.25, Math.min(4.0, speed)));
        RacPlayer rp = plugin.player(staff.getUniqueId());
        s.camera = plugin.replays().freeCamera() && rp != null;
        s.rp = rp;
        s.origin = staff.getLocation().clone();
        int fi = 0;
        Location at = new Location(w, f.x[fi], f.y[fi], f.z[fi]);
        // the viewer starts a few blocks to the side of where the player is when the replay starts, in free air
        // (never inside blocks), unless it already stands that close. With the free camera its body waits on the
        // ground there.
        if (!staff.getWorld().equals(w) || staff.getLocation().distanceSquared(at) > 8 * 8) {
            Location eye = watchSpot(at, f.yaw[fi]);
            if (s.camera) eye = ground(eye);
            eye.setDirection(at.toVector().add(new org.bukkit.util.Vector(0, 1, 0)).subtract(eye.toVector()));
            plugin.scheduler().teleport(staff, eye);
            s.moved = true;
            s.waitSteps = (int) Math.round(20 * s.speed); // one second
        }
        if (s.camera) {
            s.wasInvulnerable = staff.isInvulnerable();
            staff.setInvulnerable(true);
        }
        // the blocks the player placed and broke: shown to the viewer as they were at the start, then changed at their tick
        List<ReplayRecorder.Event> ev = f.events;
        for (int k = 0; k < ev.size(); k++) {
            ReplayRecorder.Event e = ev.get(k);
            if (e.kind() == ReplayRecorder.EV_DIG) {
                int end = -1;
                boolean broke = false;
                for (int j = k + 1; j < ev.size(); j++) {
                    ReplayRecorder.Event e2 = ev.get(j);
                    boolean same = e2.x() == e.x() && e2.y() == e.y() && e2.z() == e.z();
                    if (same && (e2.kind() == ReplayRecorder.EV_BREAK || e2.kind() == ReplayRecorder.EV_ABORT)) {
                        end = e2.frame();
                        broke = e2.kind() == ReplayRecorder.EV_BREAK;
                        break;
                    }
                    if (e2.kind() == ReplayRecorder.EV_DIG) {
                        end = e2.frame();
                        break;
                    }
                }
                if (end < 0) end = Math.min(f.n - 1, e.frame() + 40);
                if (end - e.frame() >= 2) s.digs.add(new Dig(e.frame(), end, new BlockPos(e.x(), e.y(), e.z()), broke));
                continue;
            }
            if (e.kind() != ReplayRecorder.EV_PLACE && e.kind() != ReplayRecorder.EV_BREAK) continue;
            BlockData now = blockData(e.now()), before = blockData(e.before());
            if (now == null || before == null) continue;
            Location loc = new Location(w, e.x(), e.y(), e.z());
            s.startBlocks.putIfAbsent(e.x() + "," + e.y() + "," + e.z(), Map.entry(loc, before));
            s.blockSteps.add(new BlockStep(e.frame(), loc, now));
        }
        s.create(f); // the entity objects are made here, on the server thread; only packets go out from the clock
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

    /** First person (through the flagged player's eyes) on or off; false when {@code staff} watches nothing. */
    public boolean pov(UUID staff) {
        Show s = shows.get(staff);
        if (s == null) return false;
        if (!s.camera) {
            s.staff.sendMessage("§8[§bRAC§8] §7First person needs the free camera (replay.free-camera in config.yml).");
            return true;
        }
        s.pov = !s.pov;
        s.povChanged = true;
        return true;
    }

    public boolean stop(UUID staff, boolean say) {
        Show s = shows.remove(staff);
        if (s == null) return false;
        if (s.task != null) s.task.cancel(false);
        s.remove();
        if (s.camera) s.endCamera();
        // the world as it really is again, where the replay showed other blocks
        for (Map.Entry<Location, BlockData> e : s.startBlocks.values()) {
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

    private record BlockStep(int frame, Location loc, BlockData data) {}

    private record DropStep(int frame, ItemEntity item, Vec3 pos, Vec3 motion) {}

    private static final class Dig {
        final int from, to;
        final BlockPos pos;
        final boolean broke;
        int stage = -1;

        Dig(int from, int to, BlockPos pos, boolean broke) {
            this.from = from;
            this.to = to;
            this.pos = pos;
            this.broke = broke;
        }
    }

    private static BlockData blockData(String s) {
        try {
            return Bukkit.createBlockData(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** One replayed player: a mannequin and what the viewer was last told about it. */
    private final class Ghost {
        final ReplayRecorder.Frames f;
        final boolean flagged;
        Mannequin m;
        boolean spawned, sneakNow, glowNow, usingNow;
        String heldNow = "";
        String[] gearNow;
        int at;

        Ghost(ReplayRecorder.Frames f, boolean flagged) {
            this.f = f;
            this.flagged = flagged;
        }

        void create(ServerLevel level, UUID uuid, String name, String skin, String signature) {
            m = Mannequin.create(EntityTypes.MANNEQUIN, level);
            m.setPos(f.x[0], f.y[0], f.z[0]);
            m.setCustomName(Component.literal(flagged ? "§c" + name + " §7(replay)" : "§f" + name + " §8(replay)"));
            m.setCustomNameVisible(true);
            m.setNoGravity(true);
            profile(m, uuid, name, skin, signature);
            noDescription(m);
        }

        /** Frame {@code i} of this ghost on {@code s}'s screen. */
        void show(Show s, int i, boolean glow) {
            if (!spawned) {
                spawned = true;
                heldNow = "";
                gearNow = null;
                s.send(new ClientboundAddEntityPacket(m.getId(), UUID.randomUUID(), f.x[i], f.y[i], f.z[i], f.pitch[i], f.yaw[i],
                        EntityTypes.MANNEQUIN, 0, Vec3.ZERO, f.yaw[i]));
                // a new entity on the client (also when it comes back into range): it starts plain, the flags follow below
                sneakNow = glowNow = usingNow = false;
                m.setShiftKeyDown(false);
                pose(m, Pose.STANDING);
                m.setGlowingTag(false);
                usingFlag(m, false, null, null);
                List<SynchedEntityData.DataValue<?>> all = m.getEntityData().getNonDefaultValues();
                if (all != null && !all.isEmpty()) s.send(new ClientboundSetEntityDataPacket(m.getId(), all));
                m.getEntityData().packDirty();
                if (flagged && s.pov && s.cameraOn) s.send(new ClientboundSetCameraPacket(m)); // first person follows it back
            }
            boolean sneak = (f.bits[i] & ReplayRecorder.SNEAK) != 0;
            boolean using = (f.bits[i] & ReplayRecorder.USING) != 0;
            if (sneak != sneakNow || glow != glowNow || using != usingNow) {
                sneakNow = sneak;
                glowNow = glow;
                usingNow = using;
                m.setShiftKeyDown(sneak);
                pose(m, sneak ? Pose.CROUCHING : Pose.STANDING);
                m.setGlowingTag(glow);
                usingFlag(m, using, f.held[i], f.equip[i]);
                List<SynchedEntityData.DataValue<?>> dirty = m.getEntityData().packDirty();
                if (dirty != null && !dirty.isEmpty()) s.send(new ClientboundSetEntityDataPacket(m.getId(), dirty));
            }
            String held = f.held[i] == null ? "minecraft:air" : f.held[i];
            String[] gear = f.equip[i];
            boolean gearChanged = gear != null && (gearNow == null || !Arrays.equals(gear, gearNow));
            if (!heldNow.equals(held) || gearChanged) {
                List<Pair<EquipmentSlot, ItemStack>> slots = new ArrayList<>();
                slots.add(Pair.of(EquipmentSlot.MAINHAND, item(held)));
                if (gear != null) {
                    slots.add(Pair.of(EquipmentSlot.OFFHAND, item(gear[0])));
                    slots.add(Pair.of(EquipmentSlot.HEAD, item(gear[1])));
                    slots.add(Pair.of(EquipmentSlot.CHEST, item(gear[2])));
                    slots.add(Pair.of(EquipmentSlot.LEGS, item(gear[3])));
                    slots.add(Pair.of(EquipmentSlot.FEET, item(gear[4])));
                    gearNow = gear;
                }
                heldNow = held;
                s.send(new ClientboundSetEquipmentPacket(m.getId(), slots));
            }
            m.setPos(f.x[i], f.y[i], f.z[i]);
            s.send(ClientboundTeleportEntityPacket.teleport(m.getId(),
                    new PositionMoveRotation(new Vec3(f.x[i], f.y[i], f.z[i]), Vec3.ZERO, f.yaw[i], f.pitch[i]), Set.of(),
                    (f.bits[i] & ReplayRecorder.GROUND) != 0));
            s.send(new ClientboundRotateHeadPacket(m, Mth.packDegrees(f.yaw[i])));
            if ((f.bits[i] & (ReplayRecorder.SWING | ReplayRecorder.ATTACK)) != 0) s.send(new ClientboundAnimatePacket(m, 0));
        }

        boolean near(Vec3 body, int i) {
            double dx = f.x[i] - body.x, dz = f.z[i] - body.z;
            return dx * dx + dz * dz <= SHOW_RANGE * SHOW_RANGE;
        }

        void hide(Show s) {
            if (!spawned) return;
            spawned = false;
            s.send(new ClientboundRemoveEntitiesPacket(m.getId()));
        }
    }

    private final class Show {
        final Map<String, Map.Entry<Location, BlockData>> startBlocks = new LinkedHashMap<>();
        final List<BlockStep> blockSteps = new ArrayList<>();
        final List<DropStep> drops = new ArrayList<>();
        final List<Integer> dropped = new ArrayList<>();
        final List<Dig> digs = new ArrayList<>();
        final List<Ghost> others = new ArrayList<>();
        final Player staff;
        final ReplayStore.Clip clip;
        final double speed;
        ScheduledFuture<?> task;
        Ghost ghost;
        int frame = -1;
        boolean camera, cameraOn, pov, povChanged, moved, wasInvulnerable;
        int waitSteps;
        Location origin;
        RacPlayer rp;

        Show(Player staff, ReplayStore.Clip clip, double speed) {
            this.staff = staff;
            this.clip = clip;
            this.speed = speed;
        }

        void send(Packet<?> p) {
            ServerPlayer sp = Nms.handle(staff);
            if (cameraOn && rp != null) rp.replayOwnPackets.add(p);
            sp.connection.send(p);
        }

        void chat(String text) { send(new ClientboundSystemChatPacket(Component.literal(text), false)); }

        void step() {
            if (!staff.isOnline()) {
                stop(staff.getUniqueId(), false);
                return;
            }
            if (waitSteps > 0) { // after a long teleport: the chunks there reach the client first
                waitSteps--;
                return;
            }
            ReplayRecorder.Frames f = clip.frames();
            frame++;
            if (frame >= f.n) {
                stop(staff.getUniqueId(), false);
                chat("§8[§bRAC§8] §7Replay of §f" + clip.name() + "§7 ended" + (camera ? ", you are back where you stood" : "")
                        + ". §8(/rac replay " + clip.name() + " to list, again: click it there)");
                if (plugin.history() != null && plugin.history().enabled()) {
                    // mark the flags of this clip right away
                    String span = "/rac review " + clip.uuid() + " " + (f.time[0] - 1000) + " " + (f.time[f.n - 1] + 1000) + " ";
                    TextComponent line = new TextComponent("§8[§bRAC§8] §7Mark these flags: ");
                    line.addExtra(button("§e[Looking into]", span + "looking"));
                    line.addExtra(new TextComponent(" "));
                    line.addExtra(button("§a[Handled]", span + "handled"));
                    staff.spigot().sendMessage(line);
                }
                return;
            }
            int i = frame;
            if (i == 0) {
                for (Map.Entry<Location, BlockData> e : startBlocks.values()) staff.sendBlockChange(e.getKey(), e.getValue());
                if (camera) startCamera();
                faceGhost();
            }
            ReplayStore.Mark near = null;
            for (ReplayStore.Mark m : clip.marks()) {
                if (Math.abs(m.frame() - i) <= 8) near = m;
                if (m.frame() == i) {
                    chat("§8[§bRAC§8] §c✖ §f" + clip.name() + " §c" + cap(m.check()) + " (" + m.type() + ")§7 here: §f"
                            + dev.relaxedac.common.style.PlainReason.of(m.check(), m.type(), m.details()));
                }
            }
            // A client only moves the entities it simulates, near the viewer's own body: a ghost spawned farther away
            // (where the clip starts, or before the chunks arrived) would freeze there. So each ghost is shown only
            // within SHOW_RANGE of the body, and spawned again when it comes back into it.
            Vec3 body = Nms.handle(staff).position();
            if (ghost.near(body, i)) ghost.show(this, i, near != null && !pov);
            else ghost.hide(this);
            // the others by time: each shows its frame of the same moment, and is gone where it has none
            long t = f.time[i];
            for (Ghost o : others) {
                ReplayRecorder.Frames of = o.f;
                while (o.at + 1 < of.n && of.time[o.at + 1] <= t) o.at++;
                // (gone, too, where its frames have a gap: it was not near the player then)
                if (t < of.time[0] - 60 || t > of.time[of.n - 1] + 60 || t - of.time[o.at] > 250 || !o.near(body, o.at)) o.hide(this);
                else o.show(this, o.at, false);
            }
            if (povChanged) {
                povChanged = false;
                send(new ClientboundSetCameraPacket(pov ? ghost.m : Nms.handle(staff)));
                chat(pov ? "§8[§bRAC§8] §7First person: you see what §f" + clip.name() + "§7 saw. §8(/rac replay pov again for the free camera)"
                        : "§8[§bRAC§8] §7Free camera: fly around, only you see it.");
            }
            for (BlockStep b : blockSteps) if (b.frame() == i) staff.sendBlockChange(b.loc(), b.data());
            for (Dig d : digs) {
                int stage = i >= d.from && i < d.to ? (int) Math.min(9, (long) (i - d.from) * (d.broke ? 10 : 6) / (d.to - d.from)) : -1;
                if (stage != d.stage) {
                    d.stage = stage;
                    send(new ClientboundBlockDestructionPacket(ghost.m.getId(), d.pos, stage));
                }
            }
            for (DropStep d : drops) {
                if (d.frame() != i) continue;
                send(new ClientboundAddEntityPacket(d.item().getId(), UUID.randomUUID(), d.pos().x, d.pos().y, d.pos().z, 0, 0,
                        EntityTypes.ITEM, 0, d.motion(), 0));
                List<SynchedEntityData.DataValue<?>> data = d.item().getEntityData().getNonDefaultValues();
                if (data != null && !data.isEmpty()) send(new ClientboundSetEntityDataPacket(d.item().getId(), data));
                send(new ClientboundAnimatePacket(ghost.m, 0));
                dropped.add(d.item().getId());
            }
            double sec = (f.time[i] - flagTime()) / 1000.0;
            StringBuilder bar = new StringBuilder("§cReplay §f").append(clip.name()).append(" §8· §7")
                    .append(cap(clip.marks().get(0).check())).append(" (").append(clip.marks().get(0).type()).append(")")
                    .append(" §8· ").append(sec < 0 ? "§f" : "§c").append(String.format(Locale.ROOT, "%+.1f s", sec));
            if (speed != 1.0) bar.append(" §8· §7").append(String.format(Locale.ROOT, "%.2gx", speed));
            if (pov) bar.append(" §8· §bfirst person");
            if ((f.bits[i] & ReplayRecorder.ATTACK) != 0) bar.append(" §c⚔");
            if ((f.bits[i] & ReplayRecorder.DIG) != 0) bar.append(" §e⛏");
            if ((f.bits[i] & ReplayRecorder.PLACE) != 0) bar.append(" §a▣");
            send(new ClientboundSetActionBarTextPacket(Component.literal(bar.toString())));
        }

        /** The viewer starts out looking at the replayed player (its head), wherever it is. */
        void faceGhost() {
            ReplayRecorder.Frames f = clip.frames();
            Vec3 eye = Nms.handle(staff).getEyePosition();
            double dx = f.x[0] - eye.x, dy = f.y[0] + 1.5 - eye.y, dz = f.z[0] - eye.z;
            double flat = Math.sqrt(dx * dx + dz * dz);
            if (flat + Math.abs(dy) < 0.5) return; // standing in it: any direction will do
            float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float pitch = (float) Math.max(-90, Math.min(90, -Math.toDegrees(Math.atan2(dy, flat))));
            send(new net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket(yaw, false, pitch, false));
        }

        /** The viewer's client becomes a spectator on its own screen; the anticheat keeps its movements back from now on. */
        void startCamera() {
            rp.apiGrant("relaxedac:replay-camera", true, 0, Long.MAX_VALUE); // no checks on a body that does not move
            rp.replayCamera = true;
            cameraOn = true;
            send(new ClientboundGameEventPacket(ClientboundGameEventPacket.CHANGE_GAME_MODE, 3));
            // the client flies through blocks only when its own tab entry says spectator, not on the game mode alone
            send(ownGameMode(Nms.handle(staff), net.minecraft.world.level.GameType.SPECTATOR));
            TextComponent line = new TextComponent("§8[§bRAC§8] §7Free camera: fly around, only you see it. ");
            line.addExtra(button("§b[First person]", "/rac replay pov"));
            line.addExtra(new TextComponent(" "));
            line.addExtra(button("§c[Stop]", "/rac replay stop"));
            staff.spigot().sendMessage(line);
        }

        /** The client back to its own game mode, flying state and body (where it stood, or where it was before the replay). */
        void endCamera() {
            if (!cameraOn || rp == null) {
                restoreBody();
                return;
            }
            cameraOn = false;
            rp.replayCamera = false;
            rp.replayOwnPackets.clear();
            ServerPlayer sp = Nms.handle(staff);
            if (staff.isOnline()) {
                sp.connection.send(new ClientboundSetCameraPacket(sp));
                sp.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.CHANGE_GAME_MODE, sp.gameMode.getGameModeForPlayer().getId()));
                sp.connection.send(ownGameMode(sp, sp.gameMode.getGameModeForPlayer()));
                sp.connection.send(new ClientboundPlayerAbilitiesPacket(sp.getAbilities()));
            }
            rp.apiGrant("relaxedac:replay-camera", true, 0, System.currentTimeMillis() + 3000); // the snap back
            restoreBody();
        }

        /** The viewer's own tab entry with game mode {@code mode} (the server's own entry for it, only the mode changed). */
        static net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket ownGameMode(ServerPlayer sp, net.minecraft.world.level.GameType mode) {
            var pk = new net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket(
                    net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE, sp);
            try {
                var e = pk.entries().get(0);
                var entry = new net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket.Entry(e.profileId(), e.profile(),
                        e.listed(), e.latency(), mode, e.displayName(), e.showHat(), e.listOrder(), e.chatSession());
                java.lang.reflect.Field f = pk.getClass().getDeclaredField("entries");
                f.setAccessible(true);
                f.set(pk, List.of(entry));
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // the client keeps its own entry: it flies, but not through blocks
            }
            return pk;
        }

        void restoreBody() {
            if (!camera) return;
            plugin.scheduler().runAtEntity(staff, () -> {
                staff.setInvulnerable(wasInvulnerable);
                staff.teleport(moved ? origin : staff.getLocation(), org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.PLUGIN);
            });
        }

        long flagTime() {
            int m = clip.marks().get(0).frame();
            return clip.frames().time[Math.max(0, Math.min(clip.frames().n - 1, m))];
        }

        void create(ReplayRecorder.Frames f) {
            ServerPlayer sp = Nms.handle(staff);
            ServerLevel level = sp.level();
            ghost = new Ghost(f, true);
            ghost.create(level, clip.uuid(), clip.name(), clip.skin(), clip.skinSignature());
            for (ReplayStore.Other o : clip.others()) {
                if (o.frames().n < 2) continue;
                Ghost g = new Ghost(o.frames(), false);
                g.create(level, o.uuid(), o.name(), o.skin(), o.skinSignature());
                others.add(g);
            }
            // dropped items fly out of the ghost's hand the way the game throws them (minus the random spread)
            for (ReplayRecorder.Event ev : f.events) {
                if (ev.kind() != ReplayRecorder.EV_DROP || ev.frame() < 0 || ev.frame() >= f.n) continue;
                int k = ev.frame();
                double eye = f.y[k] + ((f.bits[k] & ReplayRecorder.SNEAK) != 0 ? 1.27 : 1.62) - 0.3;
                float yr = f.yaw[k] * Mth.DEG_TO_RAD, pr = f.pitch[k] * Mth.DEG_TO_RAD;
                Vec3 motion = new Vec3(-Mth.sin(yr) * Mth.cos(pr) * 0.3, -Mth.sin(pr) * 0.3 + 0.1, Mth.cos(yr) * Mth.cos(pr) * 0.3);
                ItemEntity it = new ItemEntity(level, f.x[k], eye, f.z[k], item(ev.now()));
                drops.add(new DropStep(k, it, new Vec3(f.x[k], eye, f.z[k]), motion));
            }
        }

        void remove() {
            if (!staff.isOnline()) return;
            if (pov && cameraOn) send(new ClientboundSetCameraPacket(Nms.handle(staff)));
            List<Integer> ids = new ArrayList<>(dropped);
            if (ghost != null && ghost.spawned) ids.add(ghost.m.getId());
            for (Ghost o : others) if (o.spawned) ids.add(o.m.getId());
            for (Dig d : digs) if (d.stage >= 0) send(new ClientboundBlockDestructionPacket(ghost.m.getId(), d.pos, -1));
            if (!ids.isEmpty()) send(new ClientboundRemoveEntitiesPacket(ids.stream().mapToInt(Integer::intValue).toArray()));
            send(new ClientboundSetActionBarTextPacket(Component.literal("")));
        }
    }

    private static BaseComponent button(String text, String command) {
        TextComponent b = new TextComponent(text);
        b.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        return b;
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

    /** Down from {@code c} to where a player can stand (the body waits there while the camera flies). */
    private static Location ground(Location c) {
        World w = c.getWorld();
        for (int down = 0; down < 64; down++) {
            int y = c.getBlockY() - down;
            if (y <= w.getMinHeight()) break;
            if (!w.getBlockAt(c.getBlockX(), y - 1, c.getBlockZ()).isPassable()) return new Location(w, c.getX(), y, c.getZ());
        }
        return c;
    }

    /** The skin: stored in the clip, else of the player online now, else looked up by the client from the uuid. */
    @SuppressWarnings("unchecked")
    private static void profile(Mannequin m, UUID uuid, String name, String skin, String signature) {
        try {
            if (profileField == null) {
                Field f = Mannequin.class.getDeclaredField("DATA_PROFILE");
                f.setAccessible(true);
                profileField = f;
            }
            ResolvableProfile p;
            if (skin != null && !skin.isEmpty()) {
                Property textures = new Property("textures", skin, signature == null || signature.isEmpty() ? null : signature);
                p = ResolvableProfile.createResolved(new GameProfile(uuid, name, new PropertyMap(ImmutableMultimap.of("textures", textures))));
            } else {
                Player online = Bukkit.getPlayer(uuid);
                p = online != null ? ResolvableProfile.createResolved(Nms.handle(online).getGameProfile()) : ResolvableProfile.createUnresolved(uuid);
            }
            m.getEntityData().set((EntityDataAccessor<ResolvableProfile>) profileField.get(null), p);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // the default mannequin skin: still shows every move
        }
    }

    private static Field poseField;

    /**
     * The ghost's pose, set in its data only: Entity.setPose would fire Paper's EntityPoseChangeEvent, which may
     * only be called on the main thread (a replay runs on its own), and stopped the replay at the first sneak.
     */
    @SuppressWarnings("unchecked")
    private static void pose(Mannequin m, Pose pose) {
        try {
            if (poseField == null) {
                Field f = net.minecraft.world.entity.Entity.class.getDeclaredField("DATA_POSE");
                f.setAccessible(true);
                poseField = f;
            }
            m.getEntityData().set((EntityDataAccessor<Pose>) poseField.get(null), pose);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // it stays standing
        }
    }

    /** No "NPC" line under the name: only the player's name shows. */
    @SuppressWarnings("unchecked")
    private static void noDescription(Mannequin m) {
        try {
            if (descriptionField == null) {
                Field f = Mannequin.class.getDeclaredField("DATA_DESCRIPTION");
                f.setAccessible(true);
                descriptionField = f;
            }
            m.getEntityData().set((EntityDataAccessor<java.util.Optional<Component>>) descriptionField.get(null), java.util.Optional.empty());
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // the default line stays
        }
    }

    /** Eating, drinking, blocking, drawing a bow: the "using an item" flag, in the hand that holds something usable. */
    @SuppressWarnings("unchecked")
    private static void usingFlag(Mannequin m, boolean using, String held, String[] gear) {
        try {
            if (flagsField == null) {
                Field f = LivingEntity.class.getDeclaredField("DATA_LIVING_ENTITY_FLAGS");
                f.setAccessible(true);
                flagsField = f;
            }
            boolean offhand = (held == null || held.equals("minecraft:air")) && gear != null && !gear[0].equals("minecraft:air");
            byte flags = (byte) (using ? (offhand ? 3 : 1) : 0);
            m.getEntityData().set((EntityDataAccessor<Byte>) flagsField.get(null), flags);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // no use animation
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
