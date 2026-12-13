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
 * </ul>
 * Runs on the Netty threads; every packet is rebuilt, never changed in place (one packet object can be shared by
 * several players).
 */
public final class Concealer implements Listener {
    public static final int OFF = Integer.MIN_VALUE;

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
    }

    public void load(FileConfiguration c) {
        fakeSeed = c.getBoolean("hiding.fake-seed", true);
        underground = c.getBoolean("hiding.underground.enabled", true) && HEIGHTMAPS != null;
        belowY = Math.floorDiv(c.getInt("hiding.underground.below-y", 0), 16) * 16; // whole sections only
        revealWithin = Math.max(8, c.getInt("hiding.underground.reveal-within", 16));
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
        if (!hidesIn(at.getWorld()) || rp.bukkit.hasPermission("relaxedac.see-underground")) return OFF;
        double y = at.getY();
        int now = rp.hideBelow;
        // a gap of 16 between showing and hiding again: walking up and down a hill does not resend everything
        if (now != OFF) return y + ahead < now + revealWithin ? OFF : now;
        // not hidden again within 3 s of being shown: diving and pulling up again and again would make the
        // server send every chunk around twice each time
        if (clock - rp.concealShownAt < 30) return OFF;
        return y > belowY + revealWithin + 16 ? belowY : OFF;
    }

    /** Every other tick: players who went down (or came back up) get their chunks sent again. */
    public void tick() {
        clock++;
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
            int next = decide(rp, at, ahead);
            if (next != rp.hideBelow) change(rp, next);
        }
    }

    /** Counts {@link #tick} calls (every 2 server ticks). */
    private volatile int clock;

    private void change(RacPlayer rp, int next) {
        int old = rp.hideBelow;
        rp.hideBelow = next;
        if (next == OFF) rp.concealShownAt = clock;
        plugin.scheduler().runAtEntity(rp.bukkit, () -> resend(rp, old, next, null));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null || e.getTo() == null) return;
        int old = rp.hideBelow;
        rp.concealY = Double.NaN; // a teleport is no fall
        rp.hideBelow = OFF; // decided fresh for the destination, without the gap
        int next = decide(rp, e.getTo());
        rp.hideBelow = next;
        if (next == OFF && old != OFF) rp.concealShownAt = clock;
        Location to = e.getTo().clone();
        if (next != old) plugin.scheduler().runAtEntity(e.getPlayer(), () -> resend(rp, old, next, to));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null) return;
        rp.hideBelow = OFF;
        rp.hideBelow = decide(rp, e.getRespawnLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        RacPlayer rp = plugin.player(e.getPlayer().getUniqueId());
        if (rp == null) return;
        // the chunks around the player are sent in the ticks after this
        rp.hideBelow = decide(rp, e.getPlayer().getLocation());
    }

    /** Sends the chunks around the player again, now filtered for {@code next}, and fixes the entities. */
    @SuppressWarnings("deprecation") // refreshChunk: deprecated in the API, it resends the chunk on Paper
    private void resend(RacPlayer rp, int old, int next, Location to) {
        Player b = rp.bukkit;
        if (!b.isOnline() || rp.hideBelow != next) return; // changed again meanwhile: that change resends
        Location at = to != null && to.getWorld() == b.getWorld() ? to : b.getLocation(); // a teleport may not be done yet
        if (rp.traced()) plugin.getLogger().info("[trace-hide] " + rp.name + " at y " + (int) at.getY() + ": "
                + (next == OFF ? "real underground sent" : "everything under y " + next + " hidden") + ", " + rp.hiddenChunks + " chunks were hidden so far");
        World w = b.getWorld();
        int r = Math.min(w.getViewDistance(), Math.max(2, b.getClientViewDistance())) + 1;
        int cx = at.getBlockX() >> 4, cz = at.getBlockZ() >> 4;
        // nearest first, ring by ring: the ground under the player arrives before the far chunks
        for (int d = 0; d <= r; d++) {
            for (int x = cx - d; x <= cx + d; x++) {
                for (int z = cz - d; z <= cz + d; z++) {
                    if (Math.max(Math.abs(x - cx), Math.abs(z - cz)) != d) continue;
                    if (w.isChunkLoaded(x, z)) w.refreshChunk(x, z);
                }
            }
        }
        // Entities down there: hide and show them again so the server sends them anew, through the filter
        // (dropped while hidden, delivered once the player is down there).
        int limit = Math.max(old == OFF ? Integer.MIN_VALUE : old, next == OFF ? Integer.MIN_VALUE : next);
        if (limit == Integer.MIN_VALUE || plugin.scheduler().isFolia()) return;
        double range = r * 16.0;
        for (Entity e : w.getNearbyEntities(at, range, 512, range)) {
            if (e == b) continue;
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
        if (fakeSeed) {
            if (pk instanceof ClientboundLoginPacket l) {
                return new ClientboundLoginPacket(l.playerId(), l.hardcore(), l.levels(), l.maxPlayers(), l.chunkRadius(),
                        l.simulationDistance(), l.reducedDebugInfo(), l.showDeathScreen(), l.doLimitedCrafting(),
                        fake(l.commonPlayerSpawnInfo()), l.onlineMode(), l.enforcesSecureChat());
            }
            if (pk instanceof ClientboundRespawnPacket r) return new ClientboundRespawnPacket(fake(r.commonPlayerSpawnInfo()), r.dataToKeep());
        }
        int limit = rp.hideBelow;
        if (limit == OFF) {
            if (pk instanceof ClientboundRemoveEntitiesPacket re && !rp.hiddenEntities.isEmpty()) re.getEntityIds().forEach(rp.hiddenEntities::remove);
            return pk;
        }
        if (pk instanceof ClientboundLevelChunkWithLightPacket c) return chunk(rp, c, limit);
        if (pk instanceof ClientboundLightUpdatePacket lu) return light(rp, lu, limit);
        if (pk instanceof ClientboundBlockUpdatePacket bu) return bu.getPos().getY() < limit ? null : pk;
        if (pk instanceof ClientboundSectionBlocksUpdatePacket s) {
            boolean[] below = {false};
            s.runUpdates((pos, state) -> below[0] |= pos.getY() < limit);
            return below[0] ? null : pk; // one section: all of it is either above or below
        }
        if (pk instanceof ClientboundBlockEntityDataPacket be) return be.getPos().getY() < limit ? null : pk;
        if (pk instanceof ClientboundBlockDestructionPacket bd) return bd.getPos().getY() < limit ? null : pk;
        if (pk instanceof ClientboundAddEntityPacket ae && ae.getY() < limit && ae.getId() != rp.entityId()) {
            rp.hiddenEntities.add(ae.getId());
            return null;
        }
        if (pk instanceof ClientboundRemoveEntitiesPacket re && !rp.hiddenEntities.isEmpty()) re.getEntityIds().forEach(rp.hiddenEntities::remove);
        return pk;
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

    /** Sections fully below {@code limit} in the player's current level (0 when none). */
    private static int hiddenSections(RacPlayer rp, int limit) {
        int minY = rp.replica().minY();
        return limit <= minY ? 0 : Math.min(rp.replica().sectionCount(), (limit - minY) >> 4);
    }

    private Packet<?> chunk(RacPlayer rp, ClientboundLevelChunkWithLightPacket c, int limit) throws ReflectiveOperationException {
        int hidden = hiddenSections(rp, limit);
        if (hidden == 0) return c;
        ClientboundLevelChunkPacketData data = c.getChunkData();
        FriendlyByteBuf rb = data.getReadBuffer();
        int off = rb.arrayOffset() + rb.readerIndex();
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
