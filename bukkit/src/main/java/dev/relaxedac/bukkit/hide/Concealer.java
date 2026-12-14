package dev.relaxedac.bukkit.hide;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.engine.world.ChunkParser;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hides what a cheat could otherwise read out of the packets the server sends.
 * <ul>
 * <li><b>Seed:</b> the hashed world seed in the join and respawn packets is replaced by a fake one. The client only
 * uses it for the fuzziness of biome borders, so nothing a player can see changes.</li>
 * <li><b>Underground:</b> while a player is well above {@code below-y}, every section under it is sent as solid
 * deepslate: no caves, ores, bases or chests, no light, and no entities there. Freecam, x-ray and ESP then have
 * nothing to show. Once the player itself goes down, the real chunks are sent again.</li>
 * <li><b>Under the ground:</b> while a player stands on the surface, each chunk is also hidden from
 * {@code below-ground} blocks under its own ground (in whole sections of 16): the caves between y 0 and the
 * surface too. Ravines and cave mouths stay, as a chunk's ground is its lowest open columns. Inside a cave or a
 * hole the player is back to the {@code below-y} line.</li>
 * </ul>
 * Runs on the Netty threads; every packet is rebuilt, never changed in place (one packet object can be shared by
 * several players).
 */
public final class Concealer implements Listener {
    public static final int OFF = Integer.MIN_VALUE;
    /** Columns of a chunk that may lie lower than its ground (a dug shaft): the 8th lowest counts. */
    private static final int GROUND_RANK = 8;
    private static volatile boolean[] solid;
    private volatile int belowGround = 8, nearChunks = 2;
    private volatile boolean esp = true, health = true, gear = true, ores = true;
    /** Worlds where Paper's own anti-xray is on: ours stays out of its way there. */
    private final java.util.Map<String, Boolean> paperXray = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean[] open;
    private final EspCuller culler;
    /** Entity ids of the players online (health is spoofed for players only). */
    private final Set<Integer> playerIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static int healthId = -1, absorptionId = -1;

    private final RelaxedAC plugin;
    private final long seedSalt = new SecureRandom().nextLong();
    private volatile boolean fakeSeed = true, underground = true;
    private volatile int belowY = 0, revealWithin = 16;
    private volatile Set<String> worlds = Set.of();
    private volatile RegistryAccess registries;

    private static final int FILL = Block.getId(Blocks.DEEPSLATE.defaultBlockState());
    private static final StreamCodec<RegistryFriendlyByteBuf, Object> HEIGHTMAPS;
    private static final StreamCodec<RegistryFriendlyByteBuf, Object> BLOCK_ENTITIES;
    private static final Field BLOCK_ENTITY_LIST, BLOCK_ENTITY_Y;

    static {
        StreamCodec<RegistryFriendlyByteBuf, Object> hm = null, be = null;
        Field list = null, y = null;
        try {
            Field f = ClientboundLevelChunkPacketData.class.getDeclaredField("HEIGHTMAPS_STREAM_CODEC");
            f.setAccessible(true);
            hm = cast(f.get(null));
            Class<?> info = Class.forName(ClientboundLevelChunkPacketData.class.getName() + "$BlockEntityInfo");
            Field lf = info.getDeclaredField("LIST_STREAM_CODEC");
            lf.setAccessible(true);
            be = cast(lf.get(null));
            list = ClientboundLevelChunkPacketData.class.getDeclaredField("blockEntitiesData");
            list.setAccessible(true);
            y = info.getDeclaredField("y");
            y.setAccessible(true);
        } catch (Throwable ignored) {
            hm = null; // chunks are then passed through unchanged
        }
        HEIGHTMAPS = hm;
        BLOCK_ENTITIES = be;
        BLOCK_ENTITY_LIST = list;
        BLOCK_ENTITY_Y = y;
    }

    @SuppressWarnings("unchecked")
    private static StreamCodec<RegistryFriendlyByteBuf, Object> cast(Object o) {
        return (StreamCodec<RegistryFriendlyByteBuf, Object>) o;
    }

    public Concealer(RelaxedAC plugin) {
        this.plugin = plugin;
        this.culler = new EspCuller(plugin);
        for (Player pl : Bukkit.getOnlinePlayers()) playerIds.add(pl.getEntityId());
    }

    public void load(FileConfiguration c) {
        fakeSeed = c.getBoolean("hiding.fake-seed", true);
        underground = c.getBoolean("hiding.underground.enabled", true) && HEIGHTMAPS != null;
        belowY = Math.floorDiv(c.getInt("hiding.underground.below-y", 0), 16) * 16; // whole sections only
        revealWithin = Math.max(8, c.getInt("hiding.underground.reveal-within", 16));
        belowGround = Math.max(0, c.getInt("hiding.underground.below-ground", 8)); // 0: off
        nearChunks = Math.max(1, c.getInt("hiding.underground.near-chunks", 2));
        esp = c.getBoolean("hiding.players.behind-walls", true);
        health = c.getBoolean("hiding.players.health", true);
        gear = c.getBoolean("hiding.players.gear", true);
        ores = c.getBoolean("hiding.ores.enabled", true) && HEIGHTMAPS != null;
        OreHider.caveWalls = c.getBoolean("hiding.ores.cave-walls", true);
        paperXray.clear();
        worlds = new HashSet<>(c.getStringList("hiding.underground.worlds"));
    }

    // ------------------------------------------------------------------------------------------
    // who sees what
    // ------------------------------------------------------------------------------------------

    private boolean hidesIn(World w) {
        if (!underground || w == null) return false;
        Set<String> names = worlds;
        return names.isEmpty() ? w.getEnvironment() == World.Environment.NORMAL : names.contains(w.getName());
    }

    /** The height under which this player should see nothing at {@code at}, or {@link #OFF}. */
    private int decide(RacPlayer rp, Location at) {
        return decide(rp, at, 0);
    }

    /** {@code ahead}: how far down the player will be soon (falling), so the real chunks are there in time. */
    private int decide(RacPlayer rp, Location at, double ahead) {
        // spectators see everything: they fly through the ground anyway
        boolean sees = rp.bukkit.getGameMode() == org.bukkit.GameMode.SPECTATOR || rp.bukkit.hasPermission("relaxedac.see-underground");
        rp.oresActive = ores && !sees && at.getWorld() != null && !paperXray(at.getWorld());
        boolean active = hidesIn(at.getWorld()) && !sees;
        rp.concealActive = active;
        if (!active) return OFF;
        double y = at.getY(), yf = y + ahead;
        int now = rp.hideBelow;
        int next;
        if (now == OFF) next = clock - rp.concealShownAt < 30 ? OFF : line(y);
        else if (yf < now + 8) next = line(yf); // within 8 blocks of the line: show more at once
        // Coming up: hidden more only 8 blocks above where it was shown (walking a slope resends nothing), and
        // not within 3 s of showing more (diving and pulling up again and again would resend everything twice).
        else if (line(y - 8) > now && clock - rp.concealShownAt >= 30) next = line(y - 8);
        else next = now;
        return next <= at.getWorld().getMinHeight() ? OFF : next;
    }

    /** Whether Paper's anti-xray is switched on for this world (paper-world-defaults.yml or the world's own file). */
    private boolean paperXray(World w) {
        return paperXray.computeIfAbsent(w.getName(), n -> {
            try {
                java.io.File defaults = new java.io.File(Bukkit.getWorldContainer(), "config/paper-world-defaults.yml");
                if (!defaults.isFile()) return false;
                boolean on = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(defaults).getBoolean("anticheat.anti-xray.enabled", false);
                java.io.File own = new java.io.File(w.getWorldFolder(), "paper-world.yml");
                if (own.isFile()) {
                    org.bukkit.configuration.file.YamlConfiguration y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(own);
                    if (y.contains("anticheat.anti-xray.enabled")) on = y.getBoolean("anticheat.anti-xray.enabled");
                }
                return on;
            } catch (Throwable t) {
                return false;
            }
        });
    }

    /** The line for a player at {@code y}: the section border at least 12 blocks under the feet. */
    private int line(double y) {
        return Math.min(floor16(y - 12), belowGround == 0 ? belowY : Integer.MAX_VALUE);
    }

    private static int floor16(double y) {
        return Math.floorDiv((int) Math.floor(y), 16) * 16;
    }

    /** How hidden a state is: higher lines hide more. */
    private static boolean lessHidden(int next, int old) {
        return old != OFF && (next == OFF || next < old);
    }

    /** The line chunk {@code key} is hidden under in state {@code state} (OFF: nothing): never above its ground. */
    private int limitFor(RacPlayer rp, int state, long key) {
        if (state == OFF) return OFF;
        if (belowGround == 0) return state;
        Integer g = rp.chunkGround.get(key);
        int ground = g == null ? belowY : floor16(g - belowGround);
        // Further than near-chunks away the line does not follow the player down: a cave or a mine shows its
        // real blocks only around the player, freecam a few chunks away finds rock.
        int dx = Math.abs((int) key - rp.concealCx), dz = Math.abs((int) (key >> 32) - rp.concealCz);
        return Math.max(dx, dz) > nearChunks ? ground : Math.min(state, ground);
    }

    /** What the client got for the chunk at block x/z (unknown: the line the current state gives). */
    private int sentAt(RacPlayer rp, int x, int z) {
        long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(x >> 4, z >> 4);
        Integer l = rp.sentLimit.get(key);
        return l != null ? l : limitFor(rp, rp.hideBelow, key);
    }

    /** Every other tick: players who went down (or came back up) get their chunks sent again. */
    public void tick() {
        clock++;
        if (!plugin.scheduler().isFolia()) {
            try {
                culler.tick(esp);
            } catch (Throwable t) {
                plugin.debugError("esp", t);
            }
        }
        for (RacPlayer rp : plugin.players()) {
            Player b = rp.bukkit;
            if (!b.isOnline()) continue;
            Location at;
            try {
                at = b.getLocation();
            } catch (Throwable t) {
                continue;
            }
            // falling: look half a second ahead (terminal speed is ~4 blocks a tick; the chunks take a moment)
            double y = at.getY(), prev = rp.concealY;
            rp.concealY = y;
            double ahead = Double.isNaN(prev) ? 0 : Math.min(0, (y - prev) * 5);
            int cx = at.getBlockX() >> 4, cz = at.getBlockZ() >> 4;
            boolean moved = cx != rp.concealCx || cz != rp.concealCz;
            rp.concealCx = cx;
            rp.concealCz = cz;
            int next = decide(rp, at, ahead);
            // ores on cave walls the player now sees (every 8 ticks, on its own network thread)
            if (clock % 4 == 0 && rp.oresActive && !rp.oreChunks.isEmpty()) {
                double ex = at.getX(), ey = at.getY() + (b.isSneaking() ? 1.27 : 1.62), ez = at.getZ();
                rp.execute(() -> {
                    List<Packet<?>> seen = OreHider.sightPass(rp, ex, ey, ez);
                    if (!seen.isEmpty()) rp.sendAfter(seen);
                });
            }
            if (next != rp.hideBelow) change(rp, next);
            // another chunk: the ring of near chunks moved along (only chunks whose line changes are sent again)
            else if (moved && next != OFF && belowGround > 0) plugin.scheduler().runAtEntity(b, () -> resend(rp, next, next, null));
        }
    }

    private static void at(RacPlayer rp, Location l) {
        rp.concealCx = l.getBlockX() >> 4;
        rp.concealCz = l.getBlockZ() >> 4;
    }

    /** Counts {@link #tick} calls (every 2 server ticks). */
    private volatile int clock;

    private void change(RacPlayer rp, int next) {
        int old = rp.hideBelow;
        rp.hideBelow = next;
        if (lessHidden(next, old)) rp.concealShownAt = clock;
        plugin.scheduler().runAtEntity(rp.bukkit, () -> resend(rp, old, next, null));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null || e.getTo() == null) return;
        int old = rp.hideBelow;
        rp.concealY = Double.NaN; // a teleport is no fall
        at(rp, e.getTo());
        rp.hideBelow = OFF; // decided fresh for the destination, without the gap
        int next = decide(rp, e.getTo());
        rp.hideBelow = next;
        if (lessHidden(next, old)) rp.concealShownAt = clock;
        Location to = e.getTo().clone();
        if (next != old) plugin.scheduler().runAtEntity(e.getPlayer(), () -> resend(rp, old, next, to));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null) return;
        rp.hideBelow = OFF;
        at(rp, e.getRespawnLocation());
        rp.hideBelow = decide(rp, e.getRespawnLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        playerIds.remove(e.getPlayer().getEntityId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        playerIds.add(e.getPlayer().getEntityId());
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null) return;
        // the chunks around the player are sent in the ticks after this
        at(rp, e.getPlayer().getLocation());
        rp.hideBelow = decide(rp, e.getPlayer().getLocation());
    }

    /** Sends the chunks around the player again, now filtered for {@code next}, and fixes the entities. */
    @SuppressWarnings("deprecation") // refreshChunk: deprecated in the API, it resends the chunk on Paper
    private void resend(RacPlayer rp, int old, int next, Location to) {
        Player b = rp.bukkit;
        if (!b.isOnline() || rp.hideBelow != next) return; // changed again meanwhile: that change resends
        Location at = to != null && to.getWorld() == b.getWorld() ? to : b.getLocation(); // a teleport may not be done yet
        if (rp.traced() && old != next) plugin.getLogger().info("[trace-hide] " + rp.name + " at y " + (int) at.getY() + ": "
                + (next == OFF ? "real underground sent" : "hidden under y " + next + " (and " + belowGround + " under each chunk's ground)") + ", " + rp.hiddenChunks + " chunks were hidden so far");
        World w = b.getWorld();
        int r = Math.min(w.getViewDistance(), Math.max(2, b.getClientViewDistance())) + 1;
        int cx = at.getBlockX() >> 4, cz = at.getBlockZ() >> 4;
        // nearest first, ring by ring: the ground under the player arrives before the far chunks. Only chunks
        // whose line changes (the client keeps the rest; the filter goes by what each chunk got).
        for (int d = 0; d <= r; d++) {
            for (int x = cx - d; x <= cx + d; x++) {
                for (int z = cz - d; z <= cz + d; z++) {
                    if (Math.max(Math.abs(x - cx), Math.abs(z - cz)) != d) continue;
                    long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(x, z);
                    Integer sent = rp.sentLimit.get(key);
                    if (sent != null && sent == limitFor(rp, next, key)) continue;
                    if (w.isChunkLoaded(x, z)) w.refreshChunk(x, z);
                }
            }
        }
        // Entities down there: hide and show them again so the server sends them anew, through the filter
        // (dropped while hidden, delivered once the player is down there).
        if (plugin.scheduler().isFolia()) return;
        double range = r * 16.0;
        for (Entity e : w.getNearbyEntities(at, range, 512, range)) {
            if (e == b) continue;
            long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(e.getLocation().getBlockX() >> 4, e.getLocation().getBlockZ() >> 4);
            int limit = Math.max(limitFor(rp, old, key), limitFor(rp, next, key));
            if (e.getLocation().getY() >= limit && !rp.hiddenEntities.contains(e.getEntityId())) continue;
            b.hideEntity(plugin, e);
            b.showEntity(plugin, e);
        }
    }

    // ------------------------------------------------------------------------------------------
    // packets (Netty threads)
    // ------------------------------------------------------------------------------------------

    /** The packet to send instead of {@code msg}; null: send nothing. */
    @SuppressWarnings({"unchecked", "rawtypes", "deprecation"})
    public Object filter(RacPlayer rp, Object msg) {
        try {
            if (msg instanceof ClientboundBundlePacket bundle) {
                List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
                boolean changed = false;
                for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                    Packet<?> f = one(rp, sub);
                    if (f != sub) changed = true;
                    if (f != null) out.add((Packet) f);
                }
                if (!changed) return msg;
                return out.isEmpty() ? null : new ClientboundBundlePacket(out);
            }
            if (msg instanceof Packet<?> p) return one(rp, p);
        } catch (Throwable t) {
            plugin.debugError(rp.name, t);
        }
        return msg;
    }

    private Packet<?> one(RacPlayer rp, Packet<?> pk) throws ReflectiveOperationException {
        if (pk instanceof ClientboundRespawnPacket || pk instanceof ClientboundLoginPacket) {
            rp.chunkGround.clear(); // another level: none of its chunks are the client's yet
            rp.sentLimit.clear();
            rp.oreChunks.clear();
            rp.culled.clear();
        } else if (pk instanceof net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket f) {
            long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(f.pos().x(), f.pos().z());
            rp.chunkGround.remove(key);
            rp.sentLimit.remove(key);
            rp.oreChunks.remove(key);
            return pk;
        }
        // anti-ESP: a player this one cannot see is not spawned for it (EspCuller sends it once it can)
        if (pk instanceof ClientboundAddEntityPacket ae && !rp.culled.isEmpty() && rp.culled.contains(ae.getId())) return null;
        if (health && pk instanceof net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket d && d.id() != rp.entityId()
                && playerIds.contains(d.id())) return spoofHealth(d);
        if (gear && pk instanceof net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket eq && eq.getEntity() != rp.entityId()
                && playerIds.contains(eq.getEntity())) return spoofGear(eq);
        if (fakeSeed) {
            if (pk instanceof ClientboundLoginPacket l) {
                return new ClientboundLoginPacket(l.playerId(), l.hardcore(), l.levels(), l.maxPlayers(), l.chunkRadius(),
                        l.simulationDistance(), l.reducedDebugInfo(), l.showDeathScreen(), l.doLimitedCrafting(),
                        fake(l.commonPlayerSpawnInfo()), l.onlineMode(), l.enforcesSecureChat());
            }
            if (pk instanceof ClientboundRespawnPacket r) return new ClientboundRespawnPacket(fake(r.commonPlayerSpawnInfo()), r.dataToKeep());
        }
        // own anti x-ray: an ore next to a block that opens up is sent as it is
        if (rp.oresActive && !rp.oreChunks.isEmpty()) {
            List<Packet<?>> reveal = null;
            if (pk instanceof ClientboundBlockUpdatePacket bu) {
                reveal = new ArrayList<>(0);
                OreHider.changed(rp, bu.getPos().getX(), bu.getPos().getY(), bu.getPos().getZ(), bu.getBlockState(), reveal);
            } else if (pk instanceof ClientboundSectionBlocksUpdatePacket s) {
                List<Packet<?>> r = reveal = new ArrayList<>(0);
                s.runUpdates((pos, state) -> OreHider.changed(rp, pos.getX(), pos.getY(), pos.getZ(), state, r));
            }
            if (reveal != null && !reveal.isEmpty()) rp.sendAfter(reveal);
        }
        if (!underground || !rp.concealActive) {
            if (pk instanceof ClientboundLevelChunkWithLightPacket c) { // the client has the real chunk now
                rp.sentLimit.put(dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(c.getX(), c.getZ()), OFF);
                return ores(rp, c);
            }
            if (pk instanceof ClientboundRemoveEntitiesPacket re && !rp.hiddenEntities.isEmpty()) re.getEntityIds().forEach(rp.hiddenEntities::remove);
            return pk;
        }
        // every check goes by the line the client got for that chunk
        if (pk instanceof ClientboundLevelChunkWithLightPacket c) return ores(rp, chunk(rp, c));
        if (pk instanceof ClientboundLightUpdatePacket lu) return light(rp, lu, sentAt(rp, lu.getX() << 4, lu.getZ() << 4));
        if (pk instanceof ClientboundBlockUpdatePacket bu) return bu.getPos().getY() < sentAt(rp, bu.getPos().getX(), bu.getPos().getZ()) ? null : pk;
        if (pk instanceof ClientboundSectionBlocksUpdatePacket s) {
            boolean[] below = {false};
            s.runUpdates((pos, state) -> below[0] |= pos.getY() < sentAt(rp, pos.getX(), pos.getZ()));
            return below[0] ? null : pk; // one section: all of it is either above or below
        }
        if (pk instanceof ClientboundBlockEntityDataPacket be) return be.getPos().getY() < sentAt(rp, be.getPos().getX(), be.getPos().getZ()) ? null : pk;
        if (pk instanceof ClientboundBlockDestructionPacket bd) return bd.getPos().getY() < sentAt(rp, bd.getPos().getX(), bd.getPos().getZ()) ? null : pk;
        // sounds, chest lids and note blocks, block break effects: they give a cave or a base away as well
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundBlockEventPacket ev) return ev.getPos().getY() < sentAt(rp, ev.getPos().getX(), ev.getPos().getZ()) ? null : pk;
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundLevelEventPacket le) return !le.isGlobalEvent() && le.getPos().getY() < sentAt(rp, le.getPos().getX(), le.getPos().getZ()) ? null : pk;
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSoundPacket so) return so.getY() < sentAt(rp, (int) Math.floor(so.getX()), (int) Math.floor(so.getZ())) ? null : pk;
        if (pk instanceof ClientboundAddEntityPacket ae && ae.getY() < sentAt(rp, (int) Math.floor(ae.getX()), (int) Math.floor(ae.getZ()))
                && ae.getId() != rp.entityId()) {
            rp.hiddenEntities.add(ae.getId());
            return null;
        }
        if (pk instanceof ClientboundRemoveEntitiesPacket re && !rp.hiddenEntities.isEmpty()) re.getEntityIds().forEach(rp.hiddenEntities::remove);
        return pk;
    }

    /**
     * Other players' health and absorption as the client gets them: always full (20, no absorption) while alive.
     * Health bars, health tags and "low player" finders read these; the client itself only needs to know dead
     * or alive (0 is sent as it is, for the death animation).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Packet<?> spoofHealth(net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket d) {
        if (healthId < 0) {
            try {
                Field h = net.minecraft.world.entity.LivingEntity.class.getDeclaredField("DATA_HEALTH_ID");
                h.setAccessible(true);
                Field a = net.minecraft.world.entity.player.Player.class.getDeclaredField("DATA_PLAYER_ABSORPTION_ID");
                a.setAccessible(true);
                absorptionId = ((net.minecraft.network.syncher.EntityDataAccessor<?>) a.get(null)).id();
                healthId = ((net.minecraft.network.syncher.EntityDataAccessor<?>) h.get(null)).id();
            } catch (ReflectiveOperationException e) {
                healthId = Integer.MAX_VALUE; // not found: nothing to spoof
            }
        }
        boolean changed = false;
        List<net.minecraft.network.syncher.SynchedEntityData.DataValue<?>> out = new ArrayList<>(d.packedItems().size());
        for (net.minecraft.network.syncher.SynchedEntityData.DataValue<?> v : d.packedItems()) {
            if (v.id() == healthId && v.value() instanceof Float f && f > 0 && f != 20.0F) {
                out.add(new net.minecraft.network.syncher.SynchedEntityData.DataValue(v.id(), v.serializer(), 20.0F));
                changed = true;
            } else if (v.id() == absorptionId && v.value() instanceof Float f && f != 0.0F) {
                out.add(new net.minecraft.network.syncher.SynchedEntityData.DataValue(v.id(), v.serializer(), 0.0F));
                changed = true;
            } else {
                out.add(v);
            }
        }
        return changed ? new net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket(d.id(), out) : d;
    }

    /**
     * Other players' gear as the client gets it: what it looks like, nothing more. No durability (elytra keep
     * theirs: a broken one is drawn closed), enchantments only as the glint, one of each stack (totems, pearls,
     * gapples), no names, lore or contents. Armour and health mods then read nothing useful.
     */
    private static Packet<?> spoofGear(net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket eq) {
        List<com.mojang.datafixers.util.Pair<net.minecraft.world.entity.EquipmentSlot, net.minecraft.world.item.ItemStack>> out = new ArrayList<>();
        boolean changed = false;
        for (var pair : eq.getSlots()) {
            net.minecraft.world.item.ItemStack st = pair.getSecond();
            net.minecraft.world.item.ItemStack o = st.isEmpty() ? st : plain(st);
            changed |= o != st;
            out.add(com.mojang.datafixers.util.Pair.of(pair.getFirst(), o));
        }
        return changed ? new net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket(eq.getEntity(), out) : eq;
    }

    private static net.minecraft.world.item.ItemStack plain(net.minecraft.world.item.ItemStack st) {
        net.minecraft.world.item.ItemStack o = st.copy();
        boolean changed = false;
        if (o.getCount() > 1) {
            o.setCount(1);
            changed = true;
        }
        if (!o.is(net.minecraft.world.item.Items.ELYTRA) && o.has(net.minecraft.core.component.DataComponents.DAMAGE)) {
            o.remove(net.minecraft.core.component.DataComponents.DAMAGE);
            changed = true;
        }
        if (o.isEnchanted()) {
            o.remove(net.minecraft.core.component.DataComponents.ENCHANTMENTS);
            o.set(net.minecraft.core.component.DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
            changed = true;
        }
        for (var type : new net.minecraft.core.component.DataComponentType<?>[]{net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                net.minecraft.core.component.DataComponents.LORE, net.minecraft.core.component.DataComponents.CONTAINER,
                net.minecraft.core.component.DataComponents.BUNDLE_CONTENTS, net.minecraft.core.component.DataComponents.WRITABLE_BOOK_CONTENT,
                net.minecraft.core.component.DataComponents.WRITTEN_BOOK_CONTENT, net.minecraft.core.component.DataComponents.STORED_ENCHANTMENTS,
                net.minecraft.core.component.DataComponents.POTION_CONTENTS}) {
            if (o.has(type) && type != net.minecraft.core.component.DataComponents.POTION_CONTENTS) {
                o.remove(type);
                changed = true;
            }
        }
        return changed ? o : st;
    }

    private CommonPlayerSpawnInfo fake(CommonPlayerSpawnInfo i) {
        long s = i.seed() ^ seedSalt;
        s = (s ^ (s >>> 33)) * 0xff51afd7ed558ccdL;
        s = (s ^ (s >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return new CommonPlayerSpawnInfo(i.dimensionType(), i.dimension(), s ^ (s >>> 33), i.gameType(), i.previousGameType(),
                i.isDebug(), i.isFlat(), i.lastDeathLocation(), i.portalCooldown(), i.seaLevel());
    }

    private RegistryAccess registries() throws ReflectiveOperationException {
        RegistryAccess r = registries;
        if (r == null) {
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            r = registries = ((MinecraftServer) server).registryAccess();
        }
        return r;
    }

    /**
     * The chunk's ground: per column the top of its highest block that hides what is behind it (water, leaves,
     * glass and grass do not), then the {@value #GROUND_RANK}th lowest column, so a few dug shafts or wells do
     * not pull it down while a ravine or a cave mouth (more columns) does. Null when the data does not parse.
     */
    private static Integer ground(byte[] buf, int off, int end, int sectionCount, int minY) {
        boolean[] opaque = opaque();
        dev.relaxedac.bukkit.engine.world.Section[] secs;
        try {
            secs = ChunkParser.parse(buf, off, end, sectionCount, null);
        } catch (RuntimeException e) {
            return null;
        }
        int[] tops = new int[256];
        for (int col = 0; col < 256; col++) {
            int x = col & 15, z = col >> 4, top = minY;
            find:
            for (int si = secs.length - 1; si >= 0; si--) {
                dev.relaxedac.bukkit.engine.world.Section s = secs[si];
                if (s == null) continue;
                for (int y = 15; y >= 0; y--) {
                    int id = s.get(x, y, z);
                    if (id >= 0 && id < opaque.length && opaque[id]) {
                        top = minY + si * 16 + y + 1;
                        break find;
                    }
                }
            }
            tops[col] = top;
        }
        java.util.Arrays.sort(tops);
        return tops[GROUND_RANK - 1];
    }

    /** For each block state id: whether the eye sees through it (air, water, glass, leaves, slabs...). */
    static boolean[] openBlocks() {
        boolean[] o = open;
        if (o == null) {
            boolean[] s = opaque();
            o = new boolean[s.length];
            for (int i = 0; i < s.length; i++) o[i] = !s[i];
            open = o;
        }
        return o;
    }

    /** The chunk with its buried ores sent as stone (own anti x-ray), and the ores it uncovers next to it sent. */
    private Packet<?> ores(RacPlayer rp, ClientboundLevelChunkWithLightPacket c) throws ReflectiveOperationException {
        long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(c.getX(), c.getZ());
        if (!rp.oresActive) {
            rp.oreChunks.remove(key);
            return c;
        }
        ClientboundLevelChunkPacketData data = c.getChunkData();
        FriendlyByteBuf rb = data.getReadBuffer();
        int off = rb.arrayOffset() + rb.readerIndex();
        List<Packet<?>> reveal = new ArrayList<>(0);
        byte[] sections = OreHider.hide(rp, c.getX(), c.getZ(), rb.array(), off, off + rb.readableBytes(), rp.replica().minY(), rp.replica().sectionCount(), reveal);
        if (!reveal.isEmpty()) rp.sendAfter(reveal);
        if (sections == null) return c;
        RegistryFriendlyByteBuf b = new RegistryFriendlyByteBuf(Unpooled.buffer(sections.length + 2048), registries());
        try {
            b.writeInt(c.getX());
            b.writeInt(c.getZ());
            HEIGHTMAPS.encode(b, data.getHeightmaps());
            b.writeVarInt(sections.length);
            b.writeBytes(sections);
            BLOCK_ENTITIES.encode(b, BLOCK_ENTITY_LIST.get(data));
            writeLight(b, c.getLightData(), 0);
            return ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(b);
        } finally {
            b.release();
        }
    }

    private static boolean[] opaque() {
        boolean[] o = solid;
        if (o == null) {
            int n = Block.BLOCK_STATE_REGISTRY.size();
            o = new boolean[n];
            for (int i = 0; i < n; i++) {
                net.minecraft.world.level.block.state.BlockState st = Block.BLOCK_STATE_REGISTRY.byId(i);
                o[i] = st != null && st.canOcclude();
            }
            solid = o;
        }
        return o;
    }

    /** Sections fully below {@code limit} in the player's current level (0 when none). */
    private static int hiddenSections(RacPlayer rp, int limit) {
        int minY = rp.replica().minY();
        return limit <= minY ? 0 : Math.min(rp.replica().sectionCount(), (limit - minY) >> 4);
    }

    private ClientboundLevelChunkWithLightPacket chunk(RacPlayer rp, ClientboundLevelChunkWithLightPacket c) throws ReflectiveOperationException {
        ClientboundLevelChunkPacketData data = c.getChunkData();
        FriendlyByteBuf rb = data.getReadBuffer();
        int off = rb.arrayOffset() + rb.readerIndex();
        long key = dev.relaxedac.bukkit.engine.world.ReplicaWorld.chunkKey(c.getX(), c.getZ());
        if (belowGround > 0 && rp.hideBelow != OFF) {
            Integer g = ground(rb.array(), off, off + rb.readableBytes(), rp.replica().sectionCount(), rp.replica().minY());
            if (g != null) rp.chunkGround.put(key, g);
        }
        int limit = limitFor(rp, rp.hideBelow, key);
        rp.sentLimit.put(key, limit);
        if (limit == OFF) return c;
        int hidden = hiddenSections(rp, limit);
        if (hidden == 0) return c;
        byte[] sections = ChunkParser.fillLowest(rb.array(), off, off + rb.readableBytes(), rp.replica().sectionCount(), hidden, FILL);
        if (sections == null) return c;
        List<Object> kept = new ArrayList<>();
        for (Object be : (List<?>) BLOCK_ENTITY_LIST.get(data)) if (BLOCK_ENTITY_Y.getInt(be) >= limit) kept.add(be);
        RegistryFriendlyByteBuf b = new RegistryFriendlyByteBuf(Unpooled.buffer(sections.length + 2048), registries());
        try {
            b.writeInt(c.getX());
            b.writeInt(c.getZ());
            HEIGHTMAPS.encode(b, data.getHeightmaps());
            b.writeVarInt(sections.length);
            b.writeBytes(sections);
            BLOCK_ENTITIES.encode(b, kept);
            writeLight(b, c.getLightData(), hidden + 1); // light index 0 is the section below the world
            rp.hiddenChunks++;
            return ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(b);
        } finally {
            b.release();
        }
    }

    private Packet<?> light(RacPlayer rp, ClientboundLightUpdatePacket lu, int limit) {
        if (limit == OFF) return lu;
        int hidden = hiddenSections(rp, limit);
        if (hidden == 0) return lu;
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer(4096));
        try {
            b.writeVarInt(lu.getX());
            b.writeVarInt(lu.getZ());
            writeLight(b, lu.getLightData(), hidden + 1);
            return ClientboundLightUpdatePacket.STREAM_CODEC.decode(b);
        } finally {
            b.release();
        }
    }

    /** The light data with every index below {@code dark} sent as "no light at all". */
    private static void writeLight(FriendlyByteBuf b, ClientboundLightUpdatePacketData d, int dark) {
        BitSet sky = (BitSet) d.getSkyYMask().clone(), block = (BitSet) d.getBlockYMask().clone();
        BitSet emptySky = (BitSet) d.getEmptySkyYMask().clone(), emptyBlock = (BitSet) d.getEmptyBlockYMask().clone();
        List<byte[]> skyData = above(d.getSkyYMask(), d.getSkyUpdates(), dark);
        List<byte[]> blockData = above(d.getBlockYMask(), d.getBlockUpdates(), dark);
        sky.clear(0, dark);
        block.clear(0, dark);
        emptySky.set(0, dark);
        emptyBlock.set(0, dark);
        b.writeBitSet(sky);
        b.writeBitSet(block);
        b.writeBitSet(emptySky);
        b.writeBitSet(emptyBlock);
        b.writeVarInt(skyData.size());
        for (byte[] a : skyData) b.writeByteArray(a);
        b.writeVarInt(blockData.size());
        for (byte[] a : blockData) b.writeByteArray(a);
    }

    private static List<byte[]> above(BitSet mask, List<byte[]> data, int dark) {
        List<byte[]> out = new ArrayList<>(data.size());
        int k = 0;
        for (int i = mask.nextSetBit(0); i >= 0 && k < data.size(); i = mask.nextSetBit(i + 1), k++) {
            if (i >= dark) out.add(data.get(k));
        }
        return out;
    }
}
