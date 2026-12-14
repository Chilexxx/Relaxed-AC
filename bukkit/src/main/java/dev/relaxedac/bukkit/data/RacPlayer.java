package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.check.CheckManager;
import dev.relaxedac.bukkit.check.movement.TimerCheck;
import dev.relaxedac.bukkit.check.player.BadPacketsCheck;
import dev.relaxedac.bukkit.compensation.Compensated;
import dev.relaxedac.bukkit.compensation.EntityTracker;
import dev.relaxedac.bukkit.compensation.Latency;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.world.ChunkParser;
import dev.relaxedac.bukkit.engine.world.ReplicaWorld;
import dev.relaxedac.bukkit.engine.world.Section;
import dev.relaxedac.bukkit.nms.Nms;
import dev.relaxedac.bukkit.nms.VanillaData;
import dev.relaxedac.common.cortex.PlayerCortex;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Everything Relaxed AC knows about one connected player. All mutable state is confined to the
 * player's Netty event loop: inbound and outbound packets are both handled there, so the engine runs
 * lock-free and never touches the server thread.
 * <p>
 * Inbound packets of one client tick are held until its tick end, checked as a whole (the vanilla
 * client always sends them together), then forwarded in their original order. Packets the client sends
 * between ticks (clicks, chat, pongs...) pass straight through unless a tick is being held, in which case
 * they queue behind it so the server always sees the exact order the client sent.
 */
public final class RacPlayer {
    private final RelaxedAC plugin;
    public final Player bukkit;
    public final UUID uuid;
    public final String name;
    private volatile boolean bedrock;
    private volatile boolean strict;
    /** Waiting for the proxy to tell us the client's real protocol (ViaVersion on the proxy). */
    private volatile long strictPendingUntil;
    private volatile ChannelHandlerContext ctx;

    private final Latency latency = new Latency();
    private final Compensated compensated = new Compensated(latency);
    private final EntityTracker entities = new EntityTracker(latency);
    private final ReplicaWorld world;
    private final CollisionWorld collision;
    private final CollisionWorld optimisticCollision;
    private final MovementProcessor movement;
    private final VehicleProcessor vehicles;
    private final CheckManager checks;
    private final CortexBridge cortex;
    private final TickData tick = new TickData();
    private final MovementProcessor.Result tickResult = new MovementProcessor.Result();

    // inbound tick buffering
    private final List<Packet<?>> buffered = new ArrayList<>(16);
    private boolean tickEndMode;
    private int movesWithoutTickEnd;
    private long bufferStartNanos;
    private boolean flushScheduled;
    private final TickData frame = new TickData(); // scratch for packets sent between ticks

    // outbound transaction coalescing
    private int deferredPing = Integer.MIN_VALUE;
    // ordering markers: a client reply that proves earlier pings were processed
    private final Int2IntOpenHashMap teleportMarkers = new Int2IntOpenHashMap();
    private final ArrayDeque<Integer> signMarkers = new ArrayDeque<>();

    // misc client state
    private int entityId;
    private volatile int vehicleId = -1;
    /**
     * The vehicle as of the packets written so far (ahead of {@link #vehicleId}, which follows the client's
     * answers): what a dismount, removal or vehicle packet written now refers to.
     */
    private int sentVehicleId = -1;
    /** The hotbar slot the client last sent (-1: none yet this connection). */
    private int clientSentSlot = -1;
    private int vehicleChanges; // in-flight SetPassengers involving us
    private boolean clientLoaded;
    private volatile boolean dead;
    /**
     * A respawn request is expected: the End credits were sent (the client asks to respawn, alive, when
     * they end) or a death was sent (with immediate respawn the client asks before it answers our ping).
     */
    private boolean respawnExpected;
    private boolean sleeping;
    private volatile boolean exempt;
    private int lastKnockbackTick = -1000;
    private int clientTicks;
    /** Bedrock: blocks placed a moment ago, which the client already stands on. */
    public final RecentPlaces recentPlaces = new RecentPlaces();
    private int heldSlot;
    private final IntArrayList fireworks = new IntArrayList();
    private int fireworkRemovalsPending;
    private final long joinedNanos = System.nanoTime();
    private long packGraceUntil;
    private int packsPending;
    private volatile VanillaData.Snapshot snapshot = VanillaData.Snapshot.EMPTY;
    private long lastSecondTick = System.nanoTime();
    private Input lastInput = Input.EMPTY;
    private boolean abilitiesFlying;
    private boolean fishing;
    /** Effect id -> client tick at which the client expires it on its own clock (-1 = infinite). */
    private final java.util.HashMap<String, Integer> effectExpiry = new java.util.HashMap<>();

    /**
     * An effect is about to run out (or ran out and the server's removal is not confirmed yet): the
     * client removes it on its own clock, so movement around that moment may follow either state.
     */
    public boolean effectExpiring() {
        if (effectExpiry.isEmpty()) return false;
        int late = lateTicks();
        for (int at : effectExpiry.values()) {
            // bounded: the removal arrives a round trip after the server's expiry at the latest; a client that
            // holds our pongs beyond that does not keep its ticks unjudged
            if (at >= 0 && clientTicks >= at - 2 && clientTicks <= at + late) return true;
        }
        return false;
    }

    /** Ticks a server change may take to reach the client: one second plus the round trip, at most five seconds. */
    private int lateTicks() {
        return 20 + (int) Math.min(80, latency.rttMillis() / 50);
    }
    public volatile String brand = "unknown";
    /** Client label from ClientGuard (or the brand), refreshed every few seconds. */
    public volatile String clientLabel = "";
    public volatile int clientGuardScore = -1;

    public RacPlayer(RelaxedAC plugin, Player player, boolean bedrock, boolean strict, PlayerCortex pc) {
        this.plugin = plugin;
        this.bukkit = player;
        this.uuid = player.getUniqueId();
        this.name = player.getName();
        this.bedrock = bedrock;
        this.strict = strict;
        int minY = player.getWorld().getMinHeight();
        int height = player.getWorld().getMaxHeight() - minY;
        this.world = new ReplicaWorld(minY, height, plugin.blockTable().airId());
        // watching a player who is already in the world: the client's chunk storage as the server set it up
        world.viewDistance(player.getWorld().getViewDistance());
        world.sentCenter(player.getLocation().getBlockX() >> 4, player.getLocation().getBlockZ() >> 4);
        world.clientCenter(player.getLocation().getBlockX() >> 4, player.getLocation().getBlockZ() >> 4);
        this.collision = new CollisionWorld(world, plugin.blockTable(), null);
        this.optimisticCollision = new CollisionWorld(world.optimisticView(), plugin.blockTable(), null);
        this.movement = new MovementProcessor(this);
        this.vehicles = new VehicleProcessor(this);
        this.checks = new CheckManager(this);
        this.cortex = new CortexBridge(this, pc);
        this.entityId = player.getEntityId();
        this.heldSlot = player.getInventory().getHeldItemSlot();
        teleportMarkers.defaultReturnValue(Integer.MIN_VALUE);
        latency.onError(t -> plugin.debugError(name, t));
        VanillaData.initEnv(Nms.handle(player), compensated.env());
        abilitiesFlying = compensated.env().serverFlying;
        movement.flyingClient = abilitiesFlying;
        movement.sprinting = player.isSprinting();
        compensated.env().worldMinY = minY;
    }

    // ------------------------------------------------------------------------------------------
    // accessors
    // ------------------------------------------------------------------------------------------

    public RelaxedAC plugin() { return plugin; }
    public boolean bedrock() { return bedrock; }

    /**
     * The proxy knows this is a Bedrock player (Floodgate installed on the proxy only, a linked account whose UUID
     * looks like a Java one): from now on it is treated as one.
     */
    public void markBedrock() {
        bedrock = true;
        PlayerCortex pc = cortex.cortex();
        if (pc != null) pc.setBedrock(true);
    }
    /** Full 1:1 prediction (native 26.2 Java client). Others get the lenient envelope checks. */
    public boolean strictMovement() {
        if (strictPendingUntil != 0) {
            if (System.nanoTime() < strictPendingUntil) return false;
            strictPendingUntil = 0;
        }
        return strict && !bedrock;
    }

    /** Protocol 768 = Java 1.21.2: from here on movement physics, input and tick-end packets match 26.2. */
    public static final int MODERN_PROTOCOL = 768;
    private volatile int clientProtocol = -1;

    /** The proxy reported the client's real protocol (ViaVersion on the proxy). */
    public void setClientProtocol(int protocol, boolean isNative) {
        clientProtocol = protocol;
        strict = strict && isNative;
        strictPendingUntil = 0;
    }

    /**
     * Movement is predicted with the physics engine: exactly for native clients, and with a small
     * tolerance for modern Java clients behind a translator (1.21.2+ share 26.2's movement code).
     * Bedrock and older clients get envelope checks only.
     */
    public boolean predicts() {
        if (strictMovement()) return true;
        return tolerant();
    }

    /** Modern Java client behind a translator: predicted with tolerance, no packet-structure rules. */
    public boolean tolerant() {
        return !bedrock && !strictMovement() && strictPendingUntil == 0 && clientProtocol >= MODERN_PROTOCOL && tickEndMode;
    }

    public void awaitProtocol(long millis) {
        strictPendingUntil = System.nanoTime() + millis * 1_000_000L;
    }
    /** Exempt by /rac exempt, an exempt world, or the relaxedac.bypass permission. */
    public boolean exempt() { return exempt || worldExempt || allowances().all(); }

    /** In a world listed under exempt-worlds (updated on every world change and on reload). */
    private volatile boolean worldExempt;

    public void setWorldExempt(boolean e) { worldExempt = e; }
    /** The /rac exempt toggle (and exempt worlds) only. */
    public boolean manuallyExempt() { return exempt; }
    public void setExempt(boolean e) { exempt = e; }

    private volatile dev.relaxedac.bukkit.perm.Allowances allowances = dev.relaxedac.bukkit.perm.Allowances.NONE;

    /** What this player is allowed to do (permissions; refreshed periodically and on LuckPerms changes). */
    public dev.relaxedac.bukkit.perm.Allowances allowances() {
        if (apiExpiry != Long.MAX_VALUE && System.currentTimeMillis() >= apiExpiry) combineApi();
        return allowances;
    }

    public void setAllowances(dev.relaxedac.bukkit.perm.Allowances a) {
        dev.relaxedac.bukkit.perm.Allowances old = permAllowances;
        permAllowances = a;
        combineApi();
        if (!old.equals(a) && plugin.config().debug) {
            plugin.getLogger().info(name + " allowances: " + a.describe());
        }
    }

    /** What the permissions give, before the API grants are added. */
    private volatile dev.relaxedac.bukkit.perm.Allowances permAllowances = dev.relaxedac.bukkit.perm.Allowances.NONE;
    /** Plugin name -> {exempt (1/0), behaviour mask, until (epoch ms)} (RelaxedACApi). */
    private final java.util.Map<String, long[]> apiGrants = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long apiExpiry = Long.MAX_VALUE;

    public void apiGrant(String owner, boolean all, long mask, long until) {
        apiGrants.put(owner, new long[]{all ? 1 : 0, mask, until});
        combineApi();
    }

    public void apiClear(String owner) {
        if (apiGrants.remove(owner) != null) combineApi();
    }

    private synchronized void combineApi() {
        long now = System.currentTimeMillis(), next = Long.MAX_VALUE, mask = 0;
        boolean all = false;
        for (var it = apiGrants.values().iterator(); it.hasNext(); ) {
            long[] g = it.next();
            if (g[2] <= now) {
                it.remove();
                continue;
            }
            all |= g[0] == 1;
            mask |= g[1];
            next = Math.min(next, g[2]);
        }
        allowances = permAllowances.plus(all, mask);
        apiExpiry = next;
    }

    public boolean allows(dev.relaxedac.bukkit.perm.Behaviour b) { return allowances().allows(b); }
    public Latency latency() { return latency; }
    public Compensated compensated() { return compensated; }
    public EntityTracker entities() { return entities; }
    public ReplicaWorld world() { return world; }
    public MovementProcessor movement() { return movement; }
    public VehicleProcessor vehicles() { return vehicles; }
    public CheckManager checks() { return checks; }
    public TimerCheck timer() { return checks.timer; }
    public CortexBridge cortex() { return cortex; }
    public TickData tickData() { return tick; }
    private long loadDeadline = System.nanoTime() + 5_000_000_000L;
    private int movesUnloaded;

    /**
     * The client finished loading the level ({@code ServerboundPlayerLoadedPacket}). Until then a vanilla
     * client does not tick its player at all (no physics, no movement packets). Clients that never send
     * it (translators, bots) are treated as loaded after a timeout; they only get lenient checks anyway.
     */
    public boolean clientLoaded() {
        if (clientLoaded) return true;
        return !strictMovement() && System.nanoTime() > loadDeadline;
    }

    /**
     * A tick with a new position from a client that has not said it finished loading. A vanilla client never sends
     * one (only the answer to a teleport); one that does so three times is in the world and is judged like any
     * other. Some cheat clients leave the packet out after a respawn, which would switch every movement check off.
     */
    void movedWhileLoading() {
        if (!clientLoaded && strictMovement() && ++movesUnloaded >= 3) clientLoaded = true;
    }

    public int vehicleId() { return vehicleId; }
    private int lastVehicleChangeTick = -1000;

    /** Client tick of the last attack packet (Integer.MIN_VALUE / 2 before any). */
    public int lastAttackTick = Integer.MIN_VALUE / 2;

    public boolean vehicleStable() { return vehicleChanges == 0; }
    /** No mount/dismount in flight or within the last 10 client ticks. */
    public boolean vehicleSettled() { return vehicleChanges == 0 && clientTicks - lastVehicleChangeTick > 10; }
    public boolean vehicleConfirmedAbsent() { return vehicleId < 0 && vehicleSettled(); }
    public boolean dead() { return dead; }
    public boolean sleeping() { return sleeping; }

    /** The bed the server put the player in, until it says the player is up again. */
    private volatile net.minecraft.core.BlockPos bedSent;

    /** The client moved its player onto that bed (LivingEntity.setPosToBed): it is asleep from this tick on. */
    void lieDown(double x, double y, double z) {
        net.minecraft.core.BlockPos bed = bedSent;
        if (sleeping || bed == null) return;
        if (Math.abs(x - bed.getX() - 0.5) < 1.0E-3 && Math.abs(z - bed.getZ() - 0.5) < 1.0E-3
                && y > bed.getY() + 0.5 && y < bed.getY() + 0.7) sleeping = true;
    }
    public int clientTicks() { return clientTicks; }
    public int entityId() { return entityId; }

    /** Everything under this height is hidden from the player ({@link dev.relaxedac.bukkit.hide.Concealer#OFF}: nothing). */
    public volatile int hideBelow = dev.relaxedac.bukkit.hide.Concealer.OFF;
    /** Entities whose spawn was held back because they were in the hidden part. */
    public final java.util.Set<Integer> hiddenEntities = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The world as this client has it. */
    public ReplicaWorld replica() { return world; }
    /** Chunks sent with their underground hidden (trace only). */
    public int hiddenChunks;
    /** Height at the last hiding check (NaN: none yet / teleported), for the fall speed. */
    public double concealY = Double.NaN;
    /** Concealer clock when the underground was last shown to this player. */
    public int concealShownAt = Integer.MIN_VALUE / 2;
    /** Hiding applies to this player in its current world (no permission, a hidden world). */
    public volatile boolean concealActive;
    /** Whether buried ores are hidden from this player (own anti x-ray), and what its client has of each chunk. */
    public volatile boolean oresActive;
    public final java.util.concurrent.ConcurrentHashMap<Long, dev.relaxedac.bukkit.hide.OreHider.Sent> oreChunks = new java.util.concurrent.ConcurrentHashMap<>();
    /** Cave-wall ore sight passes (network thread): where the eyes were, what waited, block updates since. */
    public double oreEyeX = Double.NaN, oreEyeY, oreEyeZ;
    public int oreWaiting = -1, oreChanges, oreChangesSeen;
    public boolean oreAllChecked;
    /** The chunk the hiding was last worked out around. */
    public volatile int concealCx, concealCz;
    /** Other players not sent to this one: it cannot see them (anti-ESP). */
    public final java.util.Set<Integer> culled = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Per chunk sent to this player: its ground height (from the real blocks) and the hiding line it got. */
    public final java.util.Map<Long, Integer> chunkGround = new java.util.concurrent.ConcurrentHashMap<>();
    public final java.util.Map<Long, Integer> sentLimit = new java.util.concurrent.ConcurrentHashMap<>();
    public int heldSlot() { return heldSlot; }
    public int ping() { return (int) latency.rttMillis(); }
    public boolean tickEndMode() { return tickEndMode; }
    public VanillaData.Snapshot snapshot() { return snapshot; }
    public int fireworkBoosts() { return movement.body.fallFlying ? compensated.env().fireworks : 0; }
    public boolean fireworkUncertain() {
        return fireworkRemovalsPending > 0 && clientTicks - lastFireworkRemovalTick <= lateTicks();
    }

    private int lastFireworkRemovalTick = -1000;

    /**
     * Pistons move entities during the client's block-entity tick, outside the player's own movement, and
     * so do the blocks they push (up to 12). Each entry: piston x, y, z, facing step x, y, z, last client
     * tick of the push, last client tick other entities may still be out of place (both unknown until the client
     * has the event).
     */
    private final java.util.ArrayList<int[]> pistons = new java.util.ArrayList<>(2);

    /** A piston that may be moving blocks into or out of this area right now. */
    public boolean pistonNear(dev.relaxedac.bukkit.engine.math.Box area) {
        return pistonAxes(area) != 0;
    }

    /** The axes (bit 0 x, 1 y, 2 z) along which pistons may be moving blocks through this area right now. */
    public int pistonAxes(dev.relaxedac.bukkit.engine.math.Box area) {
        return pistonAxes(area, 6);
    }

    /**
     * The same for another entity. The client's piston shoves it and carries the place it is interpolating
     * to along (InterpolationHandler adds what moved the entity in between), while the server sends where its
     * own piston put it: the client has it up to a block further until the next positions have played out.
     */
    public int pistonAxesForEntity(dev.relaxedac.bukkit.engine.math.Box area) {
        return pistonAxes(area, 7);
    }

    private int pistonAxes(dev.relaxedac.bukkit.engine.math.Box area, int until) {
        if (pistons.isEmpty()) return 0;
        int axes = 0;
        for (java.util.Iterator<int[]> it = pistons.iterator(); it.hasNext(); ) {
            int[] e = it.next();
            if (e[7] < clientTicks) {
                it.remove();
                continue;
            }
            if (e[until] < clientTicks) continue;
            // the piston, its head and up to 12 pushed blocks along the facing, plus a block of margin
            double x0 = Math.min(e[0], e[0] + e[3] * 13), x1 = Math.max(e[0], e[0] + e[3] * 13) + 1;
            double y0 = Math.min(e[1], e[1] + e[4] * 13), y1 = Math.max(e[1], e[1] + e[4] * 13) + 1;
            double z0 = Math.min(e[2], e[2] + e[5] * 13), z1 = Math.max(e[2], e[2] + e[5] * 13) + 1;
            if (area.maxX() > x0 - 1 && area.minX() < x1 + 1 && area.maxY() > y0 - 1 && area.minY() < y1 + 1
                    && area.maxZ() > z0 - 1 && area.minZ() < z1 + 1) {
                axes |= e[3] != 0 ? 1 : e[4] != 0 ? 2 : 4;
            }
        }
        return axes;
    }
    public boolean recentlyKnockedBack() { return clientTicks - lastKnockbackTick < 20; }
    private long settledAfter = System.nanoTime() + 5_000_000_000L;

    /** Past the join / respawn window, where the client still answers packets sent before we hooked in. */
    public boolean settled() { return System.nanoTime() > settledAfter && clientLoaded(); }

    /** Entities sent before we injected are unknown for a few seconds after joining. */
    public boolean entitiesReliable() { return System.nanoTime() - joinedNanos > 5_000_000_000L; }
    /** A resource pack is loading (client may stall): lag-related checks hold back. */
    public boolean packGrace() { return System.nanoTime() < packGraceUntil; }

    public CollisionWorld collisionWorld() {
        return collision.withEntities(entities.collidersNear(movement.box(), vehicleId));
    }

    public CollisionWorld optimisticCollisionWorld() {
        return optimisticCollision.withEntities(entities.collidersNear(movement.box(), vehicleId));
    }

    /** Collision world for a vehicle (excludes the vehicle itself). */
    public CollisionWorld collisionWorldExcluding(int vehicle) {
        Box area = movement.box().inflate(4.0);
        return collision.withEntities(entities.collidersNear(area, vehicle, entityId));
    }

    public void attach(ChannelHandlerContext ctx) {
        this.ctx = ctx;
        drainEarly();
    }

    /** Tasks handed over before the handler was in the pipeline (the hook is added asynchronously at join). */
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> early = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private void drainEarly() {
        ChannelHandlerContext c = ctx;
        if (c == null) return;
        for (Runnable r; (r = early.poll()) != null; ) {
            Runnable task = r;
            c.executor().execute(() -> safe(task));
        }
    }

    public ChannelHandlerContext context() { return ctx; }

    /** Runs a task on this player's Netty thread (where all state lives). */
    public void execute(Runnable r) {
        ChannelHandlerContext c = ctx;
        if (c == null) {
            if (early.size() < 64) early.add(r);
            drainEarly(); // attached meanwhile: nothing else would run it
            return;
        }
        if (c.executor().inEventLoop()) safe(r);
        else c.executor().execute(() -> safe(r));
    }

    private void safe(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
    }

    /**
     * What is worn decides whether powder snow carries the player (leather boots) and whether a jump in the
     * air starts a glide (elytra), and the server and the client do not learn of a change at the same moment:
     * the client is first when it moves the item itself, the server when something else does. Until both
     * agree again the client may be with or without it.
     */
    private int bootsSnapshots, bootsPending, glideSnapshots, glidePending;

    public boolean bootsUnsure() { return bootsSnapshots > 0 || bootsPending > 0; }
    public boolean glideUnsure() { return glideSnapshots > 0 || glidePending > 0; }

    /** The client did something that may have changed what it wears (it applies that at once, the server later). */
    private void bootsTouched() { bootsSnapshots = 3; }
    private void glideTouched() { glideSnapshots = 3; }

    /** The server sent the client its feet slot. */
    private void bootsSent(ChannelHandlerContext ctx) {
        bootsPending++;
        // the client has it from here on; our copy of the server's state may still be a tick behind
        latency.onAnswer(post(ctx), () -> {
            bootsPending--;
            bootsSnapshots = 3;
        });
    }

    /**
     * The server sent the client slots that may put another item in the hand in use (/item, a plugin, a
     * pick-up into a slot the client emptied): the client drops the use the tick it reads that
     * (LivingEntity.updatingUsingItem), which can be a tick before the server's own "not using" flag follows.
     */
    private void useHandSent(ChannelHandlerContext ctx, int hand, ItemStack stack) {
        if (!movement.usingItem && movement.useUncertainTicks == 0) {
            movement.unpinUse();
            return;
        }
        if (hand >= 0) {
            // another slot does not touch the use (a client one hotbar key ahead of us has dropped it already)
            if (hand != (movement.useOffhand ? 9 : heldSlot)) return;
            // the same item again (count, damage): ItemStack.isSameItem, the use goes on
            if (stack != null && movement.useItemId != null && VanillaData.toolInfo(stack).id().equals(movement.useItemId)) {
                // ...unless the client had just dropped it and gets it back (a drop the server refused):
                // it has stopped by then, and the server never did
                if (clientTicks - movement.dropTick > 20 + (int) (latency.rttMillis() / 50)) return;
                movement.inferExempt = true;
                movement.endKnown0();
            }
        }
        movement.unpinUse();
        movement.useEndPending++;
        latency.onAnswer(post(ctx), () -> {
            movement.useEndPending--;
            movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 3);
        });
    }

    /** The server sent the client a slot something to glide with can be worn in. */
    private void glideSent(ChannelHandlerContext ctx) {
        glidePending++;
        latency.onAnswer(post(ctx), () -> {
            glidePending--;
            glideSnapshots = 3;
        });
    }

    // ---- what may be in a hand ----
    // The snapshot is the server's inventory a tick or two ago. The client has an item the server gives it
    // (picked up, swapped by F, /item) as soon as the slot packet arrives, and one it moves itself by a click
    // before the server even knows. Checks that depend on the tool take the best of everything the hand may hold.

    /** An item that may be in a hand slot (0-8 hotbar, 9 offhand) besides the snapshot's. */
    private static final class HandAlt {
        int slot, until;
        VanillaData.ItemInfo info;
    }

    private final java.util.ArrayList<HandAlt> handAlts = new java.util.ArrayList<>(4);
    private VanillaData.ItemInfo[] handSeen = new VanillaData.ItemInfo[0];
    private int snapshotGen, handUnknownUntil, handUnknownPending;

    /**
     * The client moved items itself (or got a slot of a container menu we do not map) and the snapshot does
     * not show the result yet: the hand may hold something we have not seen.
     */
    public boolean handUnknown() { return handUnknownPending > 0 || snapshotGen < handUnknownUntil; }

    /** The snapshot's item in a hand slot and every other one the client may have there right now. */
    public void handOptions(int slot, java.util.function.Consumer<VanillaData.ItemInfo> out) {
        out.accept(snapshot.slot(slot));
        for (int i = 0; i < handAlts.size(); i++) {
            HandAlt a = handAlts.get(i);
            if (a.slot == slot) out.accept(a.info);
        }
    }

    /**
     * Whether the item in the selected hotbar slot certainly has this property: the snapshot is fresh, the client
     * moved nothing into its hand we have not seen, and every item it may be holding there agrees.
     */
    public boolean heldCertainly(java.util.function.Predicate<VanillaData.ItemInfo> test) {
        if (!snapshot.fresh() || handUnknown()) return false;
        boolean[] all = {true};
        handOptions(heldSlot, i -> {
            if (!test.test(i)) all[0] = false;
        });
        return all[0];
    }

    // a snapshot taken two ticks from now is certainly from after the server handled what it was sent before
    private void handTouched() { handUnknownUntil = snapshotGen + 2; }

    private HandAlt handAlt(int slot, VanillaData.ItemInfo info, int until) {
        HandAlt a = new HandAlt();
        a.slot = slot;
        a.info = info;
        a.until = until;
        if (handAlts.size() >= 48) handAlts.remove(0);
        handAlts.add(a);
        return a;
    }

    /** The server sent the client a hand slot: the client has that item from when it gets the packet. */
    private void handSent(ChannelHandlerContext ctx, int slot, ItemStack stack) {
        HandAlt a = handAlt(slot, VanillaData.toolInfo(stack), Integer.MAX_VALUE);
        latency.onAnswer(post(ctx), () -> a.until = snapshotGen + 2);
    }

    /** A slot of a menu other than the player's own was sent: it may be a hand slot. */
    private void handSentUnmapped(ChannelHandlerContext ctx) {
        handUnknownPending++;
        latency.onAnswer(post(ctx), () -> {
            handUnknownPending--;
            handTouched();
        });
    }

    private static boolean sameTool(VanillaData.ItemInfo a, VanillaData.ItemInfo b) {
        return a == b || (a.id().equals(b.id()) && java.util.Objects.equals(a.tool(), b.tool())
                && java.util.Objects.equals(a.attackRange(), b.attackRange()));
    }

    public void updateSnapshot(VanillaData.Snapshot s) {
        snapshot = s;
        execute(() -> {
            snapshotGen++;
            for (int i = handAlts.size() - 1; i >= 0; i--) if (handAlts.get(i).until < snapshotGen) handAlts.remove(i);
            VanillaData.ItemInfo[] now = s.hand();
            // what the server had there before may still be what the client has
            for (int i = 0; i < now.length && i < handSeen.length; i++) {
                if (sameTool(now[i], handSeen[i])) continue;
                // ... until it has the packets that told it (all written by now), and a moment more
                HandAlt a = handAlt(i, handSeen[i], Integer.MAX_VALUE);
                ChannelHandlerContext c = ctx;
                if (c == null) a.until = snapshotGen + 3;
                else latency.onAnswer(post(c), () -> a.until = snapshotGen + 2);
            }
            handSeen = now;
            PlayerEnv e = compensated.env();
            if (e.canGlide != s.canGlide()) glideSnapshots = 3;
            else if (glideSnapshots > 0) glideSnapshots--;
            e.canGlide = s.canGlide();
            if (e.leatherBoots != s.leatherBoots()) bootsSnapshots = 3;
            else if (bootsSnapshots > 0) bootsSnapshots--;
            e.leatherBoots = s.leatherBoots();
            e.hasEnoughFood = s.food() > 6 || e.mayfly;
        });
    }

    // ------------------------------------------------------------------------------------------
    // inbound
    // ------------------------------------------------------------------------------------------

    private long floodSecond;
    private int floodCount, floodStrikes;
    private boolean floodClosed;

    /**
     * Packet flood guard. A vanilla client sends a few dozen packets a second and a lag burst lasts one second;
     * a connection far above that for several seconds in a row, or absurdly above it at once, is dropped before
     * it can keep an event loop busy.
     */
    private boolean flooded(ChannelHandlerContext ctx) {
        int limit = plugin.config().floodPacketsPerSecond;
        if (limit <= 0) return false;
        long second = System.nanoTime() / 1_000_000_000L;
        if (second != floodSecond) {
            floodStrikes = floodCount > limit && second == floodSecond + 1 ? floodStrikes + 1 : 0;
            floodSecond = second;
            floodCount = 0;
        }
        if (++floodCount <= limit) return false;
        if (floodStrikes + 1 < plugin.config().floodSeconds && floodCount <= limit * 8) return false;
        floodClosed = true;
        String what = floodCount > limit * 8
                ? "more than " + (limit * 8) + " packets within one second"
                : "more than " + limit + " packets a second for " + plugin.config().floodSeconds + " seconds";
        plugin.getLogger().warning(name + " was disconnected: packet flood (" + what + ")");
        try {
            checks.badPackets.flood(what);
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
        // tell the client why, then close (the close does not wait for a client that is not reading)
        try {
            ctx.writeAndFlush(new net.minecraft.network.protocol.common.ClientboundDisconnectPacket(
                    net.minecraft.network.chat.Component.literal("Disconnected: too many packets")));
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
        ctx.channel().close();
        return true;
    }

    public void inbound(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof Packet<?> packet)) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (floodClosed) return;
        Perf.packetsIn.increment();
        long perfStart = System.nanoTime();
        try {
            inboundChecked(ctx, packet);
        } finally {
            Perf.inNanos.add(System.nanoTime() - perfStart);
        }
    }

    /** The inbound path; the time spent forwarding packets is taken back out of the anticheat's share. */
    private void inboundChecked(ChannelHandlerContext ctx, Packet<?> packet) {
        if (packet instanceof ServerboundPongPacket pong && latency.isOurs(pong.getId())) {
            boolean inOrder = latency.answer(pong.getId());
            if (inOrder) {
                // An answer to a ping of ours: there are only as many as we sent, so they are not counted
                // as flood (a connection that stalled for seconds delivers all of them at once).
                checks.timer.onPong(latency.lastAnsweredSentNanos());
            } else {
                checks.badPackets.transactionOrder(pong.getId());
                flooded(ctx);
            }
            return; // ours: never forwarded
        }
        if (flooded(ctx)) return;
        // the free replay camera: the spectator's flying stays on its own screen (a tick already begun still closes)
        if (replayCamera && !passesCamera(packet) && (buffered.isEmpty() || !(packet instanceof ServerboundClientTickEndPacket))) return;
        // Replies the client sends while processing our packets on its main thread prove that every ping
        // written before the triggering packet was processed (and answered) first.
        if (packet instanceof ServerboundAcceptTeleportationPacket acc) {
            marker(teleportMarkers.remove(acc.getId()), "teleport accept");
        } else if (packet instanceof ServerboundSignUpdatePacket) {
            Integer pre = signMarkers.pollFirst();
            if (pre != null) marker(pre, "sign text");
        }
        if (buffered.isEmpty() && !isTickPacket(packet)) {
            boolean allow;
            try {
                frame.reset();
                allow = observe(packet, frame);
            } catch (Throwable t) {
                plugin.debugError(name, t);
                allow = true;
            }
            if (allow) forward(ctx, packet);
            return;
        }
        if (buffered.isEmpty()) bufferStartNanos = System.nanoTime();
        buffered.add(packet);
        if (packet instanceof ServerboundClientTickEndPacket) {
            tickEndMode = true;
            processTick(ctx);
            return;
        }
        if (!tickEndMode) {
            // Clients without tick ends (older protocol via a translator, Bedrock via Geyser): every
            // movement packet closes a tick and only envelope checks apply.
            if (packet instanceof ServerboundMovePlayerPacket || buffered.size() > 64) processTick(ctx);
            return;
        }
        if (buffered.size() > 512) {
            checks.badPackets.impossible("TickEnd", "512 packets without a tick end");
            processTick(ctx);
            return;
        }
        if (!flushScheduled) {
            // Safety valve only (never flags): a stuck tick is forwarded after a second.
            flushScheduled = true;
            ctx.executor().schedule(() -> {
                flushScheduled = false;
                if (detached) return; // the handler was removed: what it held went on unchecked
                if (!buffered.isEmpty() && System.nanoTime() - bufferStartNanos > 1_000_000_000L) {
                    // a native client ends every tick: tick packets a second old with no end are one that stopped
                    // sending ends (whatever it sends then would go through unsimulated)
                    if (strictMovement() && settled()) checks.badPackets.missingTickEnd();
                    processTick(ctx);
                }
            }, 1100, TimeUnit.MILLISECONDS);
        }
    }

    private void marker(int pre, String what) {
        if (pre == Integer.MIN_VALUE || !strictMovement()) return;
        if (!latency.answered(pre)) {
            checks.badPackets.impossible("Reorder", what + " arrived before the answer to an earlier transaction (held pongs)");
        }
    }

    private static boolean isTickPacket(Packet<?> p) {
        return p instanceof ServerboundMovePlayerPacket || p instanceof ServerboundPlayerInputPacket
                || p instanceof ServerboundPlayerCommandPacket || p instanceof ServerboundPlayerAbilitiesPacket
                || p instanceof ServerboundAttackPacket || p instanceof ServerboundInteractPacket
                || p instanceof ServerboundSwingPacket || p instanceof ServerboundUseItemPacket
                || p instanceof ServerboundUseItemOnPacket || p instanceof ServerboundPlayerActionPacket
                || p instanceof ServerboundSetCarriedItemPacket || p instanceof ServerboundAcceptTeleportationPacket
                || p instanceof ServerboundClientTickEndPacket || p instanceof ServerboundMoveVehiclePacket
                || p instanceof ServerboundPaddleBoatPacket || p instanceof ServerboundPlayerLoadedPacket
                || p instanceof ServerboundPickItemFromBlockPacket || p instanceof ServerboundPickItemFromEntityPacket;
    }

    /** Processes one buffered client tick, runs every check, then forwards what survives in order. */
    private void processTick(ChannelHandlerContext ctx) {
        long perfStart = System.nanoTime();
        tick.reset();
        boolean hasTickEnd = false;
        int moveIndex = -1;
        ServerboundMovePlayerPacket move = null;
        Packet<?>[] out = buffered.toArray(new Packet<?>[0]);
        buffered.clear();
        if (bedrock && vehicleId >= 0 && movement.initialized) {
            // Geyser sends no position of a passenger: it would still be where it got in
            double[] at = vehicles.place();
            if (at != null) {
                movement.lastX = at[0];
                movement.lastY = at[1] + 0.2;
                movement.lastZ = at[2];
            }
        }
        try {
            checks.beforeTick();
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
        boolean passenger = vehicleId >= 0;
        for (int i = 0; i < out.length; i++) {
            Packet<?> pk = out[i];
            try {
                if (!isTickPacket(pk)) {
                    if (!observe(pk, tick)) out[i] = null;
                } else if (pk instanceof ServerboundMovePlayerPacket m) {
                    if (movement.consumeEcho()) {
                        if (m.hasPosition()) {
                            movement.lastX = m.getX(0);
                            movement.lastY = m.getY(0);
                            movement.lastZ = m.getZ(0);
                        }
                        continue;
                    }
                    if (movement.consumeRotationEcho(m.hasRotation() && !m.hasPosition(), m.isOnGround(), m.horizontalCollision(),
                            m.getYRot(movement.yaw), m.getXRot(movement.pitch))) {
                        cortex.onForcedRotation();
                        continue;
                    }
                    checks.badPackets.phase(BadPacketsCheck.PHASE_MOVE, "movement", passenger);
                    if (move != null && checks.badPackets.duplicateMove() && moveIndex >= 0) out[moveIndex] = null;
                    move = m;
                    moveIndex = i;
                    tick.hasMove = true;
                    tick.hasPos = m.hasPosition();
                    tick.hasRot = m.hasRotation();
                    tick.x = m.getX(movement.lastX);
                    tick.y = m.getY(movement.lastY);
                    tick.z = m.getZ(movement.lastZ);
                    tick.yaw = m.getYRot(movement.yaw);
                    tick.pitch = m.getXRot(movement.pitch);
                    tick.onGround = m.isOnGround();
                    tick.horizontalCollision = m.horizontalCollision();
                    if (!checks.badPackets.checkMove(tick)) {
                        // rejected (non-finite, outside the world, impossible pitch): dropped, and it does not move us
                        out[i] = null;
                        move = null;
                        moveIndex = -1;
                        tick.hasMove = tick.hasPos = tick.hasRot = false;
                        tick.x = movement.lastX;
                        tick.y = movement.lastY;
                        tick.z = movement.lastZ;
                        tick.yaw = movement.yaw;
                        tick.pitch = movement.pitch;
                    }
                } else if (pk instanceof ServerboundClientTickEndPacket) {
                    hasTickEnd = true;
                } else {
                    out[i] = handleTickPacket(pk, passenger);
                }
            } catch (Throwable t) {
                plugin.debugError(name, t);
            }
        }

        checks.badPackets.endTick(hasTickEnd);
        if (!tickEndMode && move != null && strictMovement() && settled()) {
            // a native 26.2 client sends a tick end every tick from the start; one that never does would have
            // every movement packet judged as a tick of its own, and the timer would not count it at all
            if (++movesWithoutTickEnd > 40) {
                checks.badPackets.missingTickEnd();
                movesWithoutTickEnd = 0;
            }
        }
        if (hasTickEnd || !tickEndMode) {
            if (tick.startFallFlying) {
                try {
                    validateFallFlyingStart();
                } catch (Throwable t) {
                    plugin.debugError(name, t);
                }
            }
            clientTicks++;
            try {
                entities.tick();
                // older Java clients (no tick ends) send at most one movement packet a tick: counting those is a
                // lower bound of their ticks, so the timer still catches a faster clock without ever over-counting.
                // Bedrock (Geyser) is left to its own slack rules.
                checks.timer.onTick(hasTickEnd || (!tickEndMode && move != null && !bedrock));
                if (tickEndMode || move != null) {
                    movement.tick(tick, tickResult);
                    if (moveIndex >= 0 && out[moveIndex] != null && move != null) {
                        if (tickResult.dropMove) out[moveIndex] = null;
                        else if (tickResult.groundOverride >= 0) out[moveIndex] = withGround(move, tickResult.groundOverride == 1);
                    }
                }
                checks.afterTick(tick);
                if (plugin.replays().recording()) recordReplay(tick);
                if (!predicts() && checks.lenient.groundOverride == 0 && moveIndex >= 0 && out[moveIndex] != null && move != null) {
                    out[moveIndex] = withGround(move, false);
                }
                if (checks.combat.cancelAttacks) {
                    for (int i = 0; i < out.length; i++) if (out[i] instanceof ServerboundAttackPacket) out[i] = null;
                }
            } catch (Throwable t) {
                plugin.debugError(name, t);
            }
            long now = System.nanoTime();
            if (now - lastSecondTick > 1_000_000_000L) {
                lastSecondTick = now;
                try {
                    checks.everySecond();
                } catch (Throwable t) {
                    plugin.debugError(name, t);
                }
            }
        }
        Perf.tick(System.nanoTime() - perfStart);
        for (Packet<?> pk : out) if (pk != null) forward(ctx, pk);
    }

    /** The last seconds of this player, kept in memory for a replay of its next flag (see ReplayStore). */
    public final dev.relaxedac.bukkit.replay.ReplayRecorder replay = new dev.relaxedac.bukkit.replay.ReplayRecorder();

    private String[] replayGear = {"minecraft:air", "minecraft:air", "minecraft:air", "minecraft:air", "minecraft:air"};

    /**
     * Set while this player (staff) watches a replay with the free camera: its client is a spectator on its own
     * screen only, and everything that would move it or act in the world stays here (chat and commands still pass),
     * so on the server and for everyone else it keeps standing where it was.
     */
    public volatile boolean replayCamera;
    /** Packets the replay itself sends while {@link #replayCamera} is on, let through the filter below. */
    public final java.util.Set<Object> replayOwnPackets = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static boolean passesCamera(Packet<?> p) {
        return p instanceof net.minecraft.network.protocol.game.ServerboundChatPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundChatCommandPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundChatAckPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundContainerClosePacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundClientCommandPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
                || p instanceof net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket
                || p instanceof net.minecraft.network.protocol.common.ServerboundKeepAlivePacket
                || p instanceof ServerboundPongPacket
                || p instanceof net.minecraft.network.protocol.common.ServerboundClientInformationPacket
                || p instanceof net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket
                || p instanceof net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
    }

    private void recordReplay(TickData t) {
        if (!movement.initialized) return;
        int b = (t.onGround ? dev.relaxedac.bukkit.replay.ReplayRecorder.GROUND : 0)
                | (movement.kShift ? dev.relaxedac.bukkit.replay.ReplayRecorder.SNEAK : 0)
                | (movement.sprinting ? dev.relaxedac.bukkit.replay.ReplayRecorder.SPRINT : 0)
                | (t.swung ? dev.relaxedac.bukkit.replay.ReplayRecorder.SWING : 0)
                | (t.attacks > 0 ? dev.relaxedac.bukkit.replay.ReplayRecorder.ATTACK : 0)
                | (t.digPackets > 0 ? dev.relaxedac.bukkit.replay.ReplayRecorder.DIG : 0)
                | (t.placePackets > 0 ? dev.relaxedac.bukkit.replay.ReplayRecorder.PLACE : 0)
                | (t.usedItem ? dev.relaxedac.bukkit.replay.ReplayRecorder.USE : 0);
        if (movement.usingItem) b |= dev.relaxedac.bukkit.replay.ReplayRecorder.USING;
        VanillaData.ItemInfo hand = snapshot.slot(heldSlot);
        String item = hand == null || hand.empty() ? "minecraft:air" : hand.id();
        VanillaData.ItemInfo off = snapshot.slot(9);
        String offId = off == null || off.empty() ? "minecraft:air" : off.id();
        String[] wear = snapshot.wear();
        String[] g = replayGear;
        if (!g[0].equals(offId) || !g[1].equals(wear[0]) || !g[2].equals(wear[1]) || !g[3].equals(wear[2]) || !g[4].equals(wear[3])) {
            replayGear = g = new String[]{offId, wear[0], wear[1], wear[2], wear[3]}; // only when the gear changed
        }
        replay.record(movement.lastX, movement.lastY, movement.lastZ, movement.yaw, movement.pitch, b, item, g, System.currentTimeMillis());
    }

    /** Hands a packet on to the server; its handling is the server's time, not ours. */
    private static void forward(ChannelHandlerContext ctx, Packet<?> pk) {
        long t = System.nanoTime();
        ctx.fireChannelRead(pk);
        Perf.inNanos.add(-(System.nanoTime() - t));
    }

    private static ServerboundMovePlayerPacket withGround(ServerboundMovePlayerPacket m, boolean ground) {
        if (m.hasPosition() && m.hasRotation()) {
            return new ServerboundMovePlayerPacket.PosRot(m.getX(0), m.getY(0), m.getZ(0), m.getYRot(0), m.getXRot(0), ground, m.horizontalCollision());
        } else if (m.hasPosition()) {
            return new ServerboundMovePlayerPacket.Pos(m.getX(0), m.getY(0), m.getZ(0), ground, m.horizontalCollision());
        } else if (m.hasRotation()) {
            return new ServerboundMovePlayerPacket.Rot(m.getYRot(0), m.getXRot(0), ground, m.horizontalCollision());
        }
        return new ServerboundMovePlayerPacket.StatusOnly(ground, m.horizontalCollision());
    }

    /** Handles one tick packet. Returns the packet to forward (possibly rewritten) or null to drop it. */
    private Packet<?> handleTickPacket(Packet<?> pk, boolean passenger) {
        BadPacketsCheck bad = checks.badPackets;
        if (pk instanceof ServerboundPlayerInputPacket ip) {
            bad.phase(BadPacketsCheck.PHASE_INPUT, "input", passenger);
            Input in = ip.input();
            bad.onInputPacket(in.equals(lastInput) && clientTicks > 0);
            lastInput = in;
            movement.kForward = in.forward();
            movement.kBackward = in.backward();
            movement.kLeft = in.left();
            movement.kRight = in.right();
            movement.kJump = in.jump();
            movement.kShift = in.shift();
            movement.kSprint = in.sprint();
            checks.inventory.onInput(in);
            return pk;
        }
        if (pk instanceof ServerboundPlayerCommandPacket cmd) {
            switch (cmd.getAction()) {
                case START_SPRINTING -> {
                    bad.phase(BadPacketsCheck.PHASE_SPRINT, "sprint", passenger);
                    bad.onSprintCommand(true);
                    movement.sprinting = true;
                    checks.inventory.sprintStarted();
                }
                case STOP_SPRINTING -> {
                    bad.phase(BadPacketsCheck.PHASE_SPRINT, "sprint", passenger);
                    bad.onSprintCommand(false);
                    movement.sprinting = false;
                }
                case START_FALL_FLYING -> {
                    bad.phase(BadPacketsCheck.PHASE_AISTEP, "elytra start", passenger);
                    // validated once the whole tick is read: this tick's input packet comes after it
                    tick.startFallFlying = true;
                }
                case START_RIDING_JUMP -> {
                    bad.phase(BadPacketsCheck.PHASE_AISTEP, "riding jump", passenger);
                    if (vehicleConfirmedAbsent()) bad.impossible("Riding", "riding jump while not riding");
                    vehicles.onRidingJump(cmd.getData());
                }
                case STOP_RIDING_JUMP -> bad.phase(BadPacketsCheck.PHASE_AISTEP, "riding jump", passenger);
                case OPEN_INVENTORY -> {
                    bad.phase(BadPacketsCheck.PHASE_ACTION, "open inventory", passenger);
                    if (vehicleConfirmedAbsent()) bad.impossible("Inventory", "opened a mount inventory while not riding");
                }
                case STOP_SLEEPING -> sleeping = false;
                default -> {
                }
            }
            return pk;
        }
        if (pk instanceof ServerboundPlayerAbilitiesPacket ab) {
            bad.phase(BadPacketsCheck.PHASE_AISTEP, "abilities", passenger);
            boolean certain = compensated.uncertain().isEmpty();
            if (ab.isFlying() && !compensated.env().mayfly && !allows(dev.relaxedac.bukkit.perm.Behaviour.FLY)) {
                PlayerEnv maybe = compensated.maybeEnv(compensated.uncertain());
                if (maybe == null || !maybe.mayfly) {
                    bad.illegalFly();
                    return null;
                }
            }
            bad.onAbilitiesPacket(ab.isFlying(), abilitiesFlying, certain);
            abilitiesFlying = ab.isFlying();
            tick.flyingToggle = ab.isFlying() ? 1 : 0;
            movement.flyingClient = ab.isFlying();
            return pk;
        }
        if (pk instanceof ServerboundAcceptTeleportationPacket acc) {
            if (!movement.onAcceptTeleport(acc.getId())) {
                if (!movement.teleportFromBeforeWatch(acc.getId())) bad.unknownTeleport(acc.getId());
            }
            else {
                bad.onTeleportAccepted();
                checks.world.onTeleported();
                checks.combat.onTeleported();
            }
            cortex.onForcedRotation();
            return pk;
        }
        if (pk instanceof ServerboundPlayerLoadedPacket) {
            clientLoaded = true;
            return pk;
        }
        if (pk instanceof ServerboundSetCarriedItemPacket slot) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "slot change", passenger);
            bad.onSlotChange();
            int s = slot.getSlot();
            if (s < 0 || s > 8) {
                bad.invalidSlot(s);
                return null;
            }
            // vanilla sends a slot only when it differs from the last one it sent itself (its carriedIndex); a
            // slot the server chose (pick-block, a plugin) is echoed once, equal to ours, and that is legit
            if (s == clientSentSlot) bad.sameSlot();
            clientSentSlot = s;
            if (!checks.inventory.action("changing hotbar slot")) return null;
            if (traced()) plugin.getLogger().info("[trace-slot] " + name + " t=" + clientTicks + " " + heldSlot + "->" + s);
            if (s != heldSlot) {
                tick.slotChanged = true; // the same slot again ends nothing on the server
                if (tick.slotFrom < 0) tick.slotFrom = heldSlot;
            }
            heldSlot = s;
            movement.unpinUse();
            movement.endKnown();
            if (movement.usingItem) {
                movement.usingItem = false;
                movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 2);
            }
            return pk;
        }
        if (pk instanceof ServerboundPlayerActionPacket act) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "block action", passenger);
            switch (act.getAction()) {
                case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK -> bad.onBlockClick();
                case SWAP_ITEM_WITH_OFFHAND -> {
                    bad.onSwapOrDrop("offhand swap");
                    movement.unpinUse();
                }
                case DROP_ITEM, DROP_ALL_ITEMS -> {
                    bad.onSwapOrDrop("item drop");
                    // LocalPlayer.drop takes the item out of the hand at once: with nothing left there the
                    // client drops a main-hand use this tick, with one of several left the use goes on. Which
                    // of the two the movement shows; the server's own flag then has to agree (inferredEnd).
                    movement.dropTick = clientTicks;
                    if (!movement.useOffhand) {
                        movement.unpinUse();
                        if (act.getAction() == ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS) {
                            movement.endKnown();
                            if (movement.usingItem) {
                                movement.usingItem = false;
                                movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 1);
                            }
                        } else if (movement.usingItem) {
                            movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 2);
                        }
                    }
                }
                case RELEASE_USE_ITEM -> {
                    bad.onAction();
                    movement.unpinUse();
                    movement.endKnown();
                }
                case STAB -> bad.onAction();
                default -> { }
            }
            if (act.getAction() == ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM) {
                bad.onInteraction();
                tick.releasedItem = true;
                movement.usingItem = false;
                movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 1);
                VanillaData.ItemInfo held = snapshot.slot(heldSlot);
                VanillaData.ItemInfo off = snapshot.slot(9);
                float riptide = Math.max(held.riptide(), off.riptide());
                if (riptide > 0) {
                    compensated.env().riptideStrength = riptide;
                    tick.riptideRelease = true;
                }
                return pk;
            }
            boolean allow = checks.world.onAction(act, tick);
            if (allow) return pk;
            if (act.getAction() == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
                replayDeniedBreak(act.getPos());
                // the server aborts and acknowledges: the client's predicted break is rolled back
                return new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                        act.getPos(), act.getDirection(), act.getSequence());
            }
            if (act.getSequence() > 0) resyncBlocks(act.getSequence(), act.getPos());
            return null;
        }
        if (pk instanceof ServerboundUseItemPacket use) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "use item", passenger);
            bad.onInteraction();
            bad.onAction();
            tick.usedItem = true;
            VanillaData.ItemInfo info = snapshot.slot(use.getHand() == InteractionHand.MAIN_HAND ? heldSlot : 9);
            if (VanillaData.equipsFeet(info)) bootsTouched(); // swapped onto the feet by the click
            if (VanillaData.equips(info)) glideTouched(); // or onto (and something else off) another slot
            if (info.usable()) {
                movement.useStartTick = clientTicks;
                // while a confirmed use lasts the client sends no further use (Minecraft.startUseItem is not reached)
                if (!movement.usePinned()) {
                    movement.endKnown();
                    movement.useItemId = snapshot.fresh() && !handUnknown() ? info.id() : null;
                    movement.useOffhand = use.getHand() == InteractionHand.OFF_HAND;
                    movement.useSpeed = info.useSpeed();
                    movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 3 + (int) (latency.rttMillis() / 50));
                    movement.useAsked();
                }
            }
            if (info.id().equals("minecraft:fishing_rod")) {
                // Whether the hook is out decides it, not a toggle: a hook the server removed (it broke, the line
                // got too long, the rod changed hands) left the toggle wrong and every later catch was missed.
                boolean hookOut;
                try {
                    hookOut = dev.relaxedac.bukkit.nms.Nms.handle(bukkit).fishing != null;
                } catch (Throwable t) {
                    hookOut = fishing;
                }
                if (hookOut) cortex.onFishReel();
                else cortex.onFishCast();
                fishing = !hookOut;
            }
            return checks.world.onUseItem(use, tick) ? pk : null;
        }
        if (pk instanceof ServerboundUseItemOnPacket useOn) {
            var clicked = useOn.getHitResult().getBlockPos();
            bad.blockClicked(clicked.getX(), clicked.getY(), clicked.getZ());
            bad.phase(BadPacketsCheck.PHASE_ACTION, "use item on", passenger);
            bad.onInteraction();
            bad.onBlockClick();
            tick.placePackets++;
            return checks.world.onUseItemOn(useOn, tick) ? pk : null;
        }
        if (pk instanceof ServerboundAttackPacket atk) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "attack", passenger);
            bad.onInteraction();
            bad.onEntityClick();
            tick.attacks++;
            lastAttackTick = clientTicks();
            return checks.combat.onAttack(atk.entityId(), tick) ? pk : null;
        }
        if (pk instanceof ServerboundInteractPacket it) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "interact", passenger);
            bad.onInteraction();
            bad.onEntityClick();
            return checks.combat.onInteract(it, tick) ? pk : null;
        }
        if (pk instanceof ServerboundSwingPacket) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "swing", passenger);
            tick.swung = true;
            checks.combat.onSwing();
            return pk;
        }
        if (pk instanceof ServerboundPickItemFromBlockPacket pick) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "pick block", passenger);
            if (!checks.inventory.action("picking a block")) return null;
            checks.world.onPickBlock(pick.pos());
            return pk;
        }
        if (pk instanceof ServerboundPickItemFromEntityPacket) {
            bad.phase(BadPacketsCheck.PHASE_ACTION, "pick entity", passenger);
            return checks.inventory.action("picking an entity") ? pk : null;
        }
        if (pk instanceof ServerboundMoveVehiclePacket mv) {
            return checks.vehicle.onMoveVehicle(mv) ? pk : null;
        }
        if (pk instanceof ServerboundPaddleBoatPacket) {
            if (vehicleConfirmedAbsent()) {
                bad.impossible("Riding", "paddled while not in a boat");
                return null;
            }
            return pk;
        }
        return pk;
    }

    /** START_FALL_FLYING is only sent on a fresh jump press, in the air, not gliding, not in water, not flying. */
    private void validateFallFlyingStart() {
        if (!strictMovement() || !movement.initialized || movement.graceTicks > 0) return;
        var b = movement.body;
        String why = null;
        if (!movement.kJump || movement.pJump) why = "without pressing jump";
        else if (b.onGround) why = "on the ground";
        else if (b.fallFlying) why = "while already gliding";
        else if (b.wasTouchingWater) why = "in water";
        else if (movement.flyingClient) why = "while creative-flying";
        else if (snapshot.fresh() && !snapshot.canGlide() && !glideUnsure()) why = "without an elytra";
        if (why != null) checks.badPackets.impossible("Elytra", "started gliding " + why);
    }

    /** Packets the client sends between ticks. Returns false to drop. */
    private boolean observe(Packet<?> pk, TickData t) {
        if (pk instanceof ServerboundContainerClickPacket) {
            movement.unpinUse();
            if (movement.usingItem) {
                // the client moves the items itself: the one in use may be gone from the hand
                movement.inferExempt = true;
                movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 2);
            }
            bootsTouched();
            glideTouched();
            handTouched();
        }
        if (pk instanceof ServerboundContainerClickPacket click) {
            t.inventoryClick = true;
            return checks.inventory.onClick(click, t);
        }
        if (pk instanceof ServerboundContainerClosePacket close) {
            checks.inventory.onClientClose(close.getContainerId());
            return true;
        }
        if (pk instanceof ServerboundPlaceRecipePacket recipe) {
            checks.inventory.onPlaceRecipe(recipe.containerId());
            return true;
        }
        if (pk instanceof ServerboundSignUpdatePacket) {
            return checks.inventory.onSignUpdate();
        }
        if (pk instanceof net.minecraft.network.protocol.game.ServerboundEditBookPacket book) {
            if (!checks.badPackets.onEditBook(book.pages(), book.title().isPresent())) return true;
            // never written: the client shows its own copy of the pages, so it gets the real book back
            plugin.scheduler().runAtEntity(bukkit, bukkit::updateInventory);
            return false;
        }
        if (pk instanceof ServerboundChatPacket) {
            return checks.inventory.chat(false);
        }
        if (pk instanceof ServerboundChatCommandPacket || pk instanceof ServerboundChatCommandSignedPacket) {
            return checks.inventory.chat(true);
        }
        if (pk instanceof ServerboundClientCommandPacket cc) {
            if (cc.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN && !dead && clientLoaded && !respawnExpected) {
                checks.badPackets.impossible("Respawn", "respawn request while alive");
            }
            return true;
        }
        if (pk instanceof ServerboundSetCreativeModeSlotPacket) {
            if (!compensated.env().creative && compensated.uncertain().isEmpty()) {
                checks.badPackets.impossible("Creative", "creative inventory action outside creative mode");
                return false;
            }
            return true;
        }
        if (pk instanceof ServerboundResourcePackPacket rp) {
            if (rp.action().isTerminal()) {
                packsPending = Math.max(0, packsPending - 1);
                // the reload is over: a few more seconds for the client to settle, not the full minute
                if (packsPending == 0) packGraceUntil = System.nanoTime() + 5_000_000_000L;
            }
            return true;
        }
        if (pk instanceof ServerboundCustomPayloadPacket cp && cp.payload() instanceof BrandPayload b) {
            brand = b.brand();
            return true;
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------
    // outbound
    // ------------------------------------------------------------------------------------------

    public void outbound(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (replayCamera && !replayOwnPackets.remove(msg) && (msg instanceof net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket
                || msg instanceof net.minecraft.network.protocol.game.ClientboundGameEventPacket ge && ge.getEvent() == net.minecraft.network.protocol.game.ClientboundGameEventPacket.CHANGE_GAME_MODE)) {
            promise.trySuccess(); // the server's own game mode / flying state would end the free camera
            return;
        }
        long perfStart = System.nanoTime();
        // first, so the replica holds exactly what the client gets
        msg = plugin.concealer().filter(this, msg);
        if (msg == null) {
            promise.trySuccess();
            return;
        }
        if (msg instanceof ClientboundBundlePacket bundle) {
            for (Packet<?> sub : bundle.subPackets()) track(ctx, sub);
        } else if (msg instanceof Packet<?> p) {
            track(ctx, p);
        }
        Perf.packetsOut.increment();
        Perf.outNanos.add(System.nanoTime() - perfStart);
        ctx.write(msg, promise);
    }

    /**
     * Post-ping id for the change being written now. Coalesced: every change until the ping is written shares it,
     * and pings are at least {@code performance.ping-interval-ms} apart (one per server tick by default). A later
     * ping is still after the change, so it only keeps the change uncertain a little longer: more lenient, never
     * stricter. Without the gap a busy area (players, mobs, block updates) costs one ping per entity update,
     * 80-100 a second, which packet limiters such as ViaVersion's kick for.
     */
    private int post(ChannelHandlerContext ctx) {
        if (deferredPing == Integer.MIN_VALUE) {
            deferredPing = latency.allocate();
            Runnable write = () -> {
                int id = deferredPing;
                deferredPing = Integer.MIN_VALUE;
                lastPingNanos = System.nanoTime();
                latency.written(id);
                ctx.writeAndFlush(new ClientboundPingPacket(id));
            };
            long wait = lastPingNanos + plugin.config().pingGapNanos - System.nanoTime();
            if (wait <= 0) ctx.executor().execute(write);
            else ctx.executor().schedule(write, wait, TimeUnit.NANOSECONDS);
        }
        return deferredPing;
    }

    private long lastPingNanos = System.nanoTime() - 1_000_000_000L;

    private int pre() { return latency.lastWrittenId(); }

    private static final long PING_TIMEOUT_MS = 60_000L;
    private static final int MAX_PENDING_PINGS = 4_096;

    /** Tells the client why, then closes the connection (the close does not wait for a client that is not reading). */
    private void close(ChannelHandlerContext c, String message, String reason) {
        floodClosed = true;
        plugin.getLogger().warning(name + " was disconnected: " + reason);
        try {
            c.writeAndFlush(new net.minecraft.network.protocol.common.ClientboundDisconnectPacket(
                    net.minecraft.network.chat.Component.literal(message)));
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
        c.channel().close();
    }

    /** Keeps RTT, interpolation timing and timeout checks fresh while nothing else is sent. */
    public void heartbeat() {
        ChannelHandlerContext c = ctx;
        if (c == null) return;
        c.executor().execute(() -> {
            if (floodClosed) return;
            if (deferredPing == Integer.MIN_VALUE) post(c);
            checks.badPackets.checkTransactionTimeout();
            // Pings answered in order with everything else: a client still connected that has answered none of
            // them for this long is not playing (vanilla itself times out at 30 s). Without this, the pings and
            // every change waiting on them would pile up for as long as it stays connected.
            if (latency.oldestPendingMillis() > PING_TIMEOUT_MS || latency.pending() > MAX_PENDING_PINGS) {
                close(c, "Timed out", "unanswered pings for " + latency.oldestPendingMillis() + " ms ("
                        + latency.pending() + " pending)");
            }
        });
    }

    /** Sends a packet to the client (any thread). */
    public void send(Packet<?> packet) {
        ChannelHandlerContext c = ctx;
        if (c != null) c.channel().writeAndFlush(packet);
    }

    /** Sends these after the packet being written now (called from inside the outbound filter). */
    public void sendAfter(java.util.List<Packet<?>> packets) {
        ChannelHandlerContext c = ctx;
        if (c == null || packets.isEmpty()) return;
        c.channel().eventLoop().execute(() -> {
            for (Packet<?> p : packets) c.channel().write(p);
            c.channel().flush();
        });
    }

    /**
     * A break the anticheat refused (fast break, nuker...): the replay shows it as the cheat made it on the
     * cheater's screen, the block gone, and back a few ticks later when the server says no.
     */
    private void replayDeniedBreak(BlockPos pos) {
        if (plugin.replays() == null || !plugin.replays().recording()) return;
        int id = world.confirmed(pos.getX(), pos.getY(), pos.getZ());
        if (id < 0) return;
        net.minecraft.world.level.block.state.BlockState st = net.minecraft.world.level.block.Block.stateById(id);
        if (st == null || st.isAir()) return;
        String was = net.minecraft.commands.arguments.blocks.BlockStateParser.serialize(st);
        replay.event(dev.relaxedac.bukkit.replay.ReplayRecorder.EV_BREAK, pos.getX(), pos.getY(), pos.getZ(), "minecraft:air", was);
        replay.eventLater(4, dev.relaxedac.bukkit.replay.ReplayRecorder.EV_PLACE, pos.getX(), pos.getY(), pos.getZ(), was, "minecraft:air");
    }

    /** Puts blocks back to what the server has and acknowledges the action, undoing a client prediction. */
    public void resyncBlocks(int sequence, BlockPos... positions) {
        ChannelHandlerContext c = ctx;
        if (c == null) return;
        for (BlockPos pos : positions) {
            int state = world.confirmed(pos.getX(), pos.getY(), pos.getZ());
            if (state < 0) continue;
            c.channel().write(new ClientboundBlockUpdatePacket(pos, Block.stateById(state)));
        }
        c.channel().writeAndFlush(new ClientboundBlockChangedAckPacket(sequence));
    }

    /** Server-side close of the player's inventory (X-Carry): crafting grid items return to the inventory. */
    public void forceDismount() {
        plugin.scheduler().runAtEntity(bukkit, () -> bukkit.leaveVehicle());
    }

    public void forceCloseInventory() {
        plugin.scheduler().runAtEntity(bukkit, bukkit::closeInventory);
    }

    private void track(ChannelHandlerContext ctx, Packet<?> pk) {
        try {
            trackUnsafe(ctx, pk);
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
    }

    private void trackUnsafe(ChannelHandlerContext ctx, Packet<?> pk) {
        if (pk instanceof ClientboundPingPacket) return;
        if (pk instanceof ClientboundLevelChunkWithLightPacket chunk) {
            FriendlyByteBuf buf = chunk.getChunkData().getReadBuffer();
            int off = buf.arrayOffset() + buf.readerIndex();
            Section[] sections = ChunkParser.parse(buf.array(), off, off + buf.readableBytes(), world.sectionCount(), plugin.sectionCache());
            int cx = chunk.getX(), cz = chunk.getZ();
            int gen = world.resendColumn(cx, cz, sections);
            if (gen != 0) latency.onAnswer(post(ctx), () -> world.swapped(cx, cz, gen));
            return;
        }
        if (pk instanceof ClientboundForgetLevelChunkPacket forget) {
            int cx = forget.pos().x(), cz = forget.pos().z();
            Section[] dropped = world.forgetToken(cx, cz);
            if (dropped != null) latency.onAnswer(post(ctx), () -> world.dropColumn(cx, cz, dropped));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetChunkCacheCenterPacket center) {
            int cx = center.getX(), cz = center.getZ();
            world.sentCenter(cx, cz);
            latency.onAnswer(post(ctx), () -> world.clientCenter(cx, cz));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket radius) {
            world.viewDistance(radius.getRadius());
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundBlockEventPacket be
                && be.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock) {
            BlockPos pos = be.getPos();
            net.minecraft.core.Direction dir = net.minecraft.core.Direction.from3DDataValue(be.getB1() & 7);
            int[] e = {pos.getX(), pos.getY(), pos.getZ(), dir.getStepX(), dir.getStepY(), dir.getStepZ(), Integer.MAX_VALUE, Integer.MAX_VALUE};
            if (pistons.size() < 64) pistons.add(e);
            // extension or retraction takes 2 ticks once the client has the event; slime bounces settle after.
            // Other entities are back where the server has them a position update (3 ticks) and its
            // interpolation (3 more) later.
            latency.onAnswer(post(ctx), () -> {
                e[6] = clientTicks + 4;
                e[7] = clientTicks + 12;
            });
            return;
        }
        if (pk instanceof ClientboundBlockUpdatePacket bu) {
            BlockPos pos = bu.getPos();
            blockChange(ctx, pos.getX(), pos.getY(), pos.getZ(), Nms.stateId(bu.getBlockState()));
            return;
        }
        if (pk instanceof ClientboundSectionBlocksUpdatePacket sbu) {
            sbu.runUpdates((pos, state) -> blockChange(ctx, pos.getX(), pos.getY(), pos.getZ(), Nms.stateId(state)));
            return;
        }
        if (pk instanceof ClientboundBlockChangedAckPacket ack) {
            int seq = ack.sequence();
            boolean tracing = traced();
            latency.onAnswer(post(ctx), () -> {
                checks.world.onAck(seq);
                if (tracing) plugin.getLogger().info("[trace-block] " + name + " t=" + clientTicks + " ack seq=" + seq);
            });
            return;
        }
        if (pk instanceof ClientboundSetEntityMotionPacket motion) {
            Vec3 v = motion.movement();
            Vec3d dv = new Vec3d(v.x, v.y, v.z);
            if (motion.id() == entityId) {
                compensated.add(pre(), post(ctx), null, b -> b.delta = dv, "velocity");
                lastKnockbackTick = clientTicks;
                if (bedrock) latency.onAnswer(post(ctx), () -> checks.lenient.knocked(dv.y()));
            } else if (motion.id() == sentVehicleId) {
                int vid = motion.id();
                if (plugin.logVehicleOffsets) plugin.getLogger().info(String.format(java.util.Locale.ROOT, "[vehicle-velocity] %s sent t=%d v=(%.4f,%.4f,%.4f)", name, clientTicks, dv.x(), dv.y(), dv.z()));
                boolean[] used = {false};
                latency.onAnswer(pre(), () -> {
                    if (vehicleId == vid) vehicles.onVelocityMaybe(dv, used);
                });
                latency.onAnswer(post(ctx), () -> {
                    if (plugin.logVehicleOffsets) plugin.getLogger().info("[vehicle-velocity] " + name + " applied t=" + clientTicks + " early=" + used[0]);
                    if (vehicleId == vid) vehicles.onVelocity(dv, used);
                });
            }
            return;
        }
        if (pk instanceof ClientboundExplodePacket ex) {
            ex.playerKnockback().ifPresent(k -> {
                Vec3d dv = new Vec3d(k.x, k.y, k.z);
                compensated.add(pre(), post(ctx), null, b -> b.delta = b.delta.add(dv), "explosion");
                lastKnockbackTick = clientTicks;
            });
            return;
        }
        if (pk instanceof ClientboundPlayerPositionPacket pos) {
            int teleportId = pos.id();
            teleportMarkers.put(teleportId, pre());
            movement.onOutboundTeleport(teleportId, pos.change(), pos.relatives());
            // The client accepts a teleport while it handles the packet (ClientPacketListener.handleMovePlayer),
            // before it can answer anything sent after it. An answer to the ping behind the teleport with the
            // accept still missing is a client that read the teleport and chose to ignore it (the server then
            // holds the player in place: hovering, or refusing a setback).
            latency.onAnswer(post(ctx), () -> {
                // removed whoever the client is: a translated client that never accepts would otherwise add one
                // entry per vanilla teleport resend for the whole session
                if (teleportMarkers.remove(teleportId) != Integer.MIN_VALUE && strictMovement()) {
                    checks.badPackets.impossible("Teleport", "read a teleport and did not accept it");
                }
            });
            return;
        }
        if (pk instanceof ClientboundMoveVehiclePacket mv) {
            Vec3 v = mv.position();
            vehicles.correctionSent();
            latency.onAnswer(post(ctx), () -> vehicles.onServerMove(v.x, v.y, v.z));
            return;
        }
        if (pk instanceof ClientboundPlayerAbilitiesPacket ab) {
            boolean flying = ab.isFlying(), mayfly = ab.canFly(), insta = ab.canInstabuild();
            float speed = ab.getFlyingSpeed();
            compensated.add(pre(), post(ctx), e -> {
                e.serverFlying = flying;
                e.mayfly = mayfly;
                e.instabuild = insta;
                e.flySpeed = speed;
            }, b -> b.flying = flying, "abilities");
            latency.onAnswer(post(ctx), () -> {
                movement.flyingClient = flying;
                abilitiesFlying = flying;
            });
            return;
        }
        if (pk instanceof ClientboundUpdateAttributesPacket attr) {
            if (attr.getEntityId() == entityId) {
                Map<String, Double> values = VanillaData.attributes(attr);
                compensated.add(pre(), post(ctx), e -> VanillaData.applyAttributes(e, values), null, "attributes");
            } else {
                EntityTracker.Tracked t = entities.get(attr.getEntityId());
                if (t != null) {
                    Map<String, Double> values = VanillaData.attributes(attr);
                    double[] strider = "minecraft:strider".equals(t.type) || "strider".equals(t.type) ? VanillaData.striderSpeeds(attr) : null;
                    Double scale = values.get("minecraft:scale");
                    if (scale != null) {
                        t.shapeScale = scale.floatValue();
                        reshape(ctx, t, 0);
                    }
                    latency.onAnswer(post(ctx), () -> {
                        applyEntityAttributes(t, values);
                        if (strider != null) {
                            t.movementSpeed = strider[0];
                            t.movementSpeedCold = strider[1];
                        }
                    });
                }
            }
            return;
        }
        if (pk instanceof ClientboundUpdateMobEffectPacket eff && eff.getEntityId() == entityId) {
            String id = eff.getEffect().getRegisteredName();
            int amp = eff.getEffectAmplifier();
            int duration = eff.getEffectDurationTicks();
            compensated.add(pre(), post(ctx), e -> VanillaData.applyEffect(e, id, amp), null, "effect:" + id);
            latency.onAnswer(post(ctx), () -> effectExpiry.put(id, duration < 0 ? -1 : clientTicks + duration));
            return;
        }
        if (pk instanceof ClientboundUpdateMobEffectPacket eff && eff.getEntityId() != entityId) {
            // another entity's effect: only a mob we ride is sent its effects, and its movement depends on them
            int id = eff.getEntityId();
            String name = eff.getEffect().getRegisteredName();
            int amp = eff.getEffectAmplifier();
            latency.onAnswer(post(ctx), () -> mobEffect(id, name, amp));
            return;
        }
        if (pk instanceof ClientboundRemoveMobEffectPacket rem && rem.entityId() != entityId) {
            int id = rem.entityId();
            String name = rem.effect().getRegisteredName();
            latency.onAnswer(post(ctx), () -> mobEffect(id, name, -1));
            return;
        }
        if (pk instanceof ClientboundRemoveMobEffectPacket rem && rem.entityId() == entityId) {
            String id = rem.effect().getRegisteredName();
            compensated.add(pre(), post(ctx), e -> VanillaData.applyEffect(e, id, -1), null, "effect-:" + id);
            latency.onAnswer(post(ctx), () -> effectExpiry.remove(id));
            return;
        }
        if (pk instanceof ClientboundGameEventPacket ge && ge.getEvent() == ClientboundGameEventPacket.WIN_GAME) {
            respawnExpected = true;
            return;
        }
        // ServerPlayer.die sends this before the health 0 data (synced at the end of the tick); with immediate
        // respawn the client answers it with a respawn request straight away (ClientPacketListener)
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket kill && kill.playerId() == entityId) {
            respawnExpected = true;
            return;
        }
        if (pk instanceof ClientboundGameEventPacket ge && ge.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE) {
            int mode = (int) ge.getParam();
            // The client sets its abilities from the new mode at once (GameType.updatePlayerAbilities): a spectator
            // flies, survival and adventure stop flying, before any abilities packet. It only moves through blocks
            // once its own tab entry says spectator (below), which can come a tick later.
            compensated.add(pre(), post(ctx), e -> {
                e.creative = mode == 1;
                e.adventure = mode == 2;
                e.mayfly = mode == 1 || mode == 3;
                e.instabuild = mode == 1;
                if (mode != 1) e.serverFlying = mode == 3;
            }, mode == 1 ? null : b -> b.flying = mode == 3, "gamemode");
            if (mode != 1) {
                latency.onAnswer(post(ctx), () -> {
                    movement.flyingClient = mode == 3;
                    abilitiesFlying = mode == 3;
                });
            }
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket info
                && info.actions().contains(net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE)) {
            // the client's isSpectator() (no collisions) reads its own tab entry, not the game mode packet
            for (var en : info.entries()) {
                if (!uuid.equals(en.profileId()) || en.gameMode() == null) continue;
                boolean spec = en.gameMode() == net.minecraft.world.level.GameType.SPECTATOR;
                compensated.add(pre(), post(ctx), e -> e.spectator = spec, null, "tab gamemode");
            }
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetTimePacket time) {
            long gameTime = time.gameTime();
            latency.onAnswer(post(ctx), () -> {
                gameTimeBase = gameTime;
                gameTimeBaseTick = clientTicks;
            });
            return;
        }
        if (pk instanceof ClientboundTickingStatePacket ts) {
            float rate = ts.tickRate();
            latency.onAnswer(post(ctx), () -> checks.timer.setTickRate(rate));
            return;
        }
        if (pk instanceof ClientboundResourcePackPushPacket) {
            packsPending++;
            packGraceUntil = Math.max(packGraceUntil, System.nanoTime() + 60_000_000_000L);
            return;
        }
        // ---- screens (inventory / containers / sign editors) ----
        if (pk instanceof ClientboundOpenScreenPacket os) {
            int id = os.getContainerId();
            checks.inventory.onServerOpenSent(id);
            latency.onAnswer(post(ctx), () -> checks.inventory.onServerOpenConfirmed(id));
            return;
        }
        if (pk instanceof ClientboundMountScreenOpenPacket ms) {
            int id = ms.getContainerId();
            checks.inventory.onServerOpenSent(id);
            latency.onAnswer(post(ctx), () -> checks.inventory.onServerOpenConfirmed(id));
            return;
        }
        if (pk instanceof ClientboundOpenSignEditorPacket) {
            // a client that never answers sign editors must not grow this forever (vanilla has one open at a time)
            if (signMarkers.size() >= 8) signMarkers.pollFirst();
            signMarkers.addLast(pre());
            checks.inventory.onServerSignSent();
            latency.onAnswer(post(ctx), checks.inventory::onServerSignConfirmed);
            return;
        }
        if (pk instanceof ClientboundContainerClosePacket) {
            latency.onAnswer(post(ctx), checks.inventory::onServerCloseConfirmed);
            return;
        }
        if (pk instanceof ClientboundContainerSetSlotPacket ss) {
            int c = ss.getContainerId(), slot = ss.getSlot();
            if (c != 0) useHandSent(ctx, -1, null);
            else if (slot >= 36 && slot <= 45) useHandSent(ctx, slot - 36, ss.getItem());
            if (c == 0 && slot == 8) bootsSent(ctx);
            if (c != 0 || (slot >= 5 && slot <= 8) || slot == 45) glideSent(ctx);
            if (c == 0 && slot >= 36 && slot <= 45) handSent(ctx, slot - 36, ss.getItem());
            else if (c != 0) handSentUnmapped(ctx);
            boolean empty = ss.getItem().isEmpty();
            if (c == 0) latency.onAnswer(post(ctx), () -> checks.inventory.onServerSlot(c, slot, empty));
            return;
        }
        if (pk instanceof ClientboundContainerSetContentPacket || pk instanceof net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket) {
            bootsSent(ctx);
            glideSent(ctx);
        }
        if (pk instanceof ClientboundContainerSetContentPacket sc) {
            int at = 36 + (movement.useOffhand ? 9 : heldSlot);
            if (sc.containerId() == 0 && at < sc.items().size()) useHandSent(ctx, at - 36, sc.items().get(at));
            else useHandSent(ctx, -1, null);
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket spi) {
            int slot = spi.slot(); // index in the inventory: 0-8 hotbar, 40 offhand
            if (slot >= 0 && slot <= 8) useHandSent(ctx, slot, spi.contents());
            else if (slot == 40) useHandSent(ctx, 9, spi.contents());
            if (slot >= 0 && slot <= 8) handSent(ctx, slot, spi.contents());
            else if (slot == 40) handSent(ctx, 9, spi.contents());
            // offhand and armour in container numbers (36 boots .. 39 helmet = slots 8 .. 5)
            int menu = slot == 40 ? 45 : slot >= 36 && slot <= 39 ? 44 - slot : -1;
            if (menu >= 0 && spi.contents().isEmpty()) latency.onAnswer(post(ctx), () -> checks.inventory.onServerSlot(0, menu, true));
            return;
        }
        if (pk instanceof ClientboundContainerSetContentPacket sc) {
            if (sc.containerId() != 0) handSentUnmapped(ctx);
            else for (int i = 36; i <= 45 && i < sc.items().size(); i++) handSent(ctx, i - 36, sc.items().get(i));
        }
        if (pk instanceof ClientboundContainerSetContentPacket sc && sc.containerId() == 0) {
            List<ItemStack> items = sc.items();
            boolean[] grid = new boolean[5];
            for (int i = 1; i <= 4 && i < items.size(); i++) grid[i] = !items.get(i).isEmpty();
            boolean cursorEmpty = sc.carriedItem().isEmpty();
            latency.onAnswer(post(ctx), () -> {
                for (int i = 1; i <= 4; i++) checks.inventory.onServerSlot(0, i, !grid[i]);
                checks.inventory.onServerCursor(cursorEmpty);
            });
            return;
        }
        if (pk instanceof ClientboundSetCursorItemPacket cur) {
            boolean empty = cur.contents().isEmpty();
            latency.onAnswer(post(ctx), () -> checks.inventory.onServerCursor(empty));
            return;
        }
        // ---- entities ----
        if (pk instanceof ClientboundSetEntityDataPacket data) {
            if (data.id() == entityId) selfData(ctx, data.packedItems());
            else otherData(ctx, data.id(), data.packedItems());
            return;
        }
        if (pk instanceof ClientboundSetEquipmentPacket eq) {
            EntityTracker.Tracked t = entities.get(eq.getEntity());
            if (t == null) return;
            boolean saddle = false, harness = false, hasSaddleSlot = false, hasBody = false;
            for (var pair : eq.getSlots()) {
                if (pair.getFirst() == EquipmentSlot.SADDLE) {
                    hasSaddleSlot = true;
                    saddle = !pair.getSecond().isEmpty();
                } else if (pair.getFirst() == EquipmentSlot.BODY) {
                    hasBody = true;
                    harness = !pair.getSecond().isEmpty();
                }
            }
            boolean fs = hasSaddleSlot, fb = hasBody, sv = saddle, hv = harness;
            latency.onAnswer(post(ctx), () -> {
                if (fs) t.saddled = sv;
                if (fb) t.harnessed = hv;
            });
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket) {
            movement.onServerRotation();
            latency.onAnswer(post(ctx), () -> {
                movement.onServerRotationConfirmed();
                cortex.onForcedRotation();
            });
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundPlayerLookAtPacket) {
            latency.onAnswer(post(ctx), cortex::onForcedRotation);
            return;
        }
        if (pk instanceof ClientboundSetPassengersPacket pass) {
            int vehicle = pass.getVehicle();
            entities.setPassengers(vehicle, pass.getPassengers(), post(ctx));
            boolean riding = false;
            for (int id : pass.getPassengers()) {
                if (id == entityId) {
                    riding = true;
                    break;
                }
            }
            if (!riding && vehicle != sentVehicleId && vehicle != vehicleId) return;
            if (riding) sentVehicleId = vehicle;
            else if (sentVehicleId == vehicle) sentVehicleId = -1;
            boolean r = riding;
            vehicleChanges++;
            lastVehicleChangeTick = clientTicks;
            latency.onAnswer(post(ctx), () -> {
                vehicleChanges--;
                lastVehicleChangeTick = clientTicks;
                if (r) vehicleId = vehicle;
                else if (vehicleId == vehicle) {
                    vehicleId = -1;
                    vehicles.reset();
                }
            });
            return;
        }
        if (pk instanceof ClientboundAddEntityPacket add) {
            EntityType<?> type = add.getType();
            EntityTracker.Tracked t = entities.add(add.getId(), VanillaData.typeName(type), type.getWidth(), type.getHeight(),
                    add.getX(), add.getY(), add.getZ());
            t.living = VanillaData.isLiving(type);
            t.collidable = VanillaData.isCollidable(type);
            t.player = type == net.minecraft.world.entity.EntityTypes.PLAYER;
            t.firework = type == net.minecraft.world.entity.EntityTypes.FIREWORK_ROCKET;
            t.shapeSlack = VanillaData.hitSlack(type);
            dev.relaxedac.bukkit.nms.EntityDims.defaults(t, add.getData());
            dev.relaxedac.bukkit.nms.EntityDims.shape(t, t.shape);
            t.settle();
            t.lerpTicks = EntityTracker.LERP_STEPS + 1;
            latency.onAnswer(post(ctx), () -> t.lerpTicks = 0);
            return;
        }
        if (pk instanceof ClientboundMoveEntityPacket me && me.hasPosition()) {
            entities.moveRelative(VanillaData.moveEntityId(me), me.getXa() / 4096.0, me.getYa() / 4096.0, me.getZa() / 4096.0, post(ctx));
            return;
        }
        if (pk instanceof ClientboundMoveEntityPacket me && me.hasRotation()) {
            // A new rotation starts the client's interpolation over (InterpolationHandler.interpolateTo sets
            // the steps back to 3 for a different rotation too): a mob that turns while it is still on its
            // way takes that much longer to get to the place it was last sent.
            entities.moveRelative(VanillaData.moveEntityId(me), 0.0, 0.0, 0.0, post(ctx));
            return;
        }
        if (pk instanceof ClientboundTeleportEntityPacket tp) {
            EntityTracker.Tracked t = entities.get(tp.id());
            if (t != null) {
                Vec3 pos = tp.change().position();
                double nx = tp.relatives().contains(net.minecraft.world.entity.Relative.X) ? t.x + pos.x : pos.x;
                double ny = tp.relatives().contains(net.minecraft.world.entity.Relative.Y) ? t.y + pos.y : pos.y;
                double nz = tp.relatives().contains(net.minecraft.world.entity.Relative.Z) ? t.z + pos.z : pos.z;
                int postId = post(ctx);
                entities.moveTo(tp.id(), nx, ny, nz, postId);
                if (t.shapeByBlock) reshape(ctx, t, 0); // a frame, painting or knot: its box follows the block it is in
                if (tp.id() == sentVehicleId) {
                    // a plugin teleported the vehicle we ride: the client continues from there once it has it
                    int vid = tp.id();
                    vehicles.correctionSent();
                    latency.onAnswer(postId, () -> {
                        if (vehicleId == vid) vehicles.onServerMove(nx, ny, nz);
                        else vehicles.correctionDropped();
                    });
                }
            }
            return;
        }
        if (pk instanceof ClientboundEntityPositionSyncPacket sync) {
            Vec3 pos = sync.values().position();
            entities.moveTo(sync.id(), pos.x, pos.y, pos.z, post(ctx));
            EntityTracker.Tracked t = entities.get(sync.id());
            if (t != null && t.shapeByBlock) reshape(ctx, t, 0);
            return;
        }
        if (pk instanceof ClientboundRemoveEntitiesPacket rm) {
            int postId = post(ctx);
            for (int id : rm.getEntityIds()) {
                entities.remove(id, postId);
                if (id == sentVehicleId || id == vehicleId) {
                    if (id == sentVehicleId) sentVehicleId = -1;
                    // the vehicle we ride is gone (broken, killed, despawned): vanilla sends no SetPassengers, the
                    // client simply dismounts. Without this the player would stay "riding" and unsimulated.
                    vehicleChanges++;
                    lastVehicleChangeTick = clientTicks;
                    latency.onAnswer(postId, () -> {
                        vehicleChanges--;
                        lastVehicleChangeTick = clientTicks;
                        if (vehicleId == id) {
                            vehicleId = -1;
                            vehicles.reset();
                        }
                    });
                }
                if (fireworks.rem(id)) {
                    fireworkRemovalsPending++;
                    lastFireworkRemovalTick = clientTicks;
                    compensated.add(pre(), postId, e -> e.fireworks = Math.max(0, e.fireworks - 1), null, "firework-");
                    latency.onAnswer(postId, () -> fireworkRemovalsPending--);
                }
            }
            return;
        }
        if (pk instanceof ClientboundRespawnPacket rs) {
            respawnExpected = false;
            respawn(ctx, rs.commonPlayerSpawnInfo());
            return;
        }
        if (pk instanceof ClientboundLoginPacket login) {
            entityId = login.playerId();
            world.viewDistance(login.chunkRadius());
            respawn(ctx, login.commonPlayerSpawnInfo());
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundEntityEventPacket ev && ev.getEventId() == 9
                && VanillaData.entityEventId(ev) == entityId) {
            // "finished using": sent the moment the server completes the use, ahead of the using flag (which
            // goes out with the entity data at the end of the tick); the client is free to click again at once
            movement.useEndPending++;
            latency.onAnswer(post(ctx), () -> {
                movement.useEndPending--;
                movement.usingItem = false;
                movement.endKnown();
                movement.unpinUse();
                movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 1);
            });
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket ib) {
            double cx = ib.getNewCenterX(), cz = ib.getNewCenterZ(), a = ib.getOldSize(), b = ib.getNewSize();
            latency.onAnswer(post(ctx), () -> border(cx, cz, a, b));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetBorderCenterPacket bc) {
            double cx = bc.getNewCenterX(), cz = bc.getNewCenterZ();
            latency.onAnswer(post(ctx), () -> border(cx, cz, borderSizeA, borderSizeB));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetBorderSizePacket bs) {
            double size = bs.getSize();
            latency.onAnswer(post(ctx), () -> border(borderCX, borderCZ, size, size));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetBorderLerpSizePacket bl) {
            double a = bl.getOldSize(), b = bl.getNewSize();
            latency.onAnswer(post(ctx), () -> border(borderCX, borderCZ, a, b));
            return;
        }
        if (pk instanceof net.minecraft.network.protocol.game.ClientboundSetCameraPacket cam) {
            // spectating an entity (or a plugin's camera): the client sends no movement while the camera is
            // not its own player
            int id = cameraId(cam);
            latency.onAnswer(post(ctx), () -> cameraElsewhere = id != entityId);
            return;
        }
        if (pk instanceof ClientboundSetHeldSlotPacket held) {
            int s = held.slot();
            latency.onAnswer(post(ctx), () -> heldSlot = s);
        }
    }

    private void mobEffect(int id, String effect, int amp) {
        EntityTracker.Tracked t = entities.get(id);
        if (t == null) return;
        switch (effect) {
            case "minecraft:jump_boost" -> t.jumpBoost = amp;
            case "minecraft:levitation" -> t.levitation = amp;
            case "minecraft:slow_falling" -> t.slowFalling = amp >= 0;
            case "minecraft:dolphins_grace" -> t.dolphinsGrace = amp >= 0;
            default -> {
                return;
            }
        }
        if (id == vehicleId) vehicles.uncertainFor(2); // the exact tick it took effect is the client's
    }

    private void applyEntityAttributes(EntityTracker.Tracked t, Map<String, Double> values) {
        values.forEach((k, v) -> {
            switch (k) {
                case "minecraft:movement_speed" -> t.movementSpeed = v;
                case "minecraft:jump_strength" -> t.jumpStrength = v;
                case "minecraft:step_height" -> t.stepHeight = v;
                case "minecraft:flying_speed" -> t.flyingSpeed = v;
                case "minecraft:scale" -> t.scale = v;
                case "minecraft:gravity" -> t.gravity = v;
                case "minecraft:movement_efficiency" -> t.movementEfficiency = v;
                case "minecraft:water_movement_efficiency" -> t.waterMovementEfficiency = v;
                default -> {
                }
            }
        });
    }

    private void blockChange(ChannelHandlerContext ctx, int x, int y, int z, int state) {
        world.addPending(x, y, z, state);
        boolean tracing = traced();
        if (tracing) traceBlock("sent", x, y, z, state);
        int gen = world.generation();
        latency.onAnswer(post(ctx), () -> {
            if (gen != world.generation()) return; // for a level the client has left: not this level's block
            world.confirmPending(x, y, z, state);
            if (tracing) traceBlock("applied", x, y, z, state);
        });
    }

    /** Whether this player is named by the testing.trace-movement setting. */
    public boolean traced() {
        String prefix = plugin.traceMovementPrefix;
        return prefix != null && name.startsWith(prefix);
    }

    private void traceBlock(String what, int x, int y, int z, int state) {
        plugin.getLogger().info(String.format(java.util.Locale.ROOT, "[trace-block] %s t=%d %s %d,%d,%d %s",
                name, clientTicks, what, x, y, z, Block.stateById(state).getBlock().getDescriptionId()));
    }

    private void selfData(ChannelHandlerContext ctx, List<SynchedEntityData.DataValue<?>> values) {
        for (SynchedEntityData.DataValue<?> v : values) {
            if (v.id() == VanillaData.SHARED_FLAGS_ID && v.value() instanceof Byte flags) {
                boolean gliding = (flags & (1 << 7)) != 0;
                boolean swimming = (flags & (1 << 4)) != 0;
                if ((flags & (1 << 3)) != 0) {
                    checks.badPackets.serverSprintSent();
                    latency.onAnswer(post(ctx), checks.badPackets::serverSprintApplied);
                }
                // the client applies its own synced flags too: they hold until it recomputes them
                compensated.add(pre(), post(ctx), null, b -> {
                    b.fallFlying = gliding;
                    b.swimming = swimming;
                }, "flags");
            } else if (v.id() == VanillaData.LIVING_FLAGS_ID && v.value() instanceof Byte flags) {
                boolean using = (flags & 1) != 0;
                boolean offhand = (flags & 2) != 0;
                boolean spin = (flags & 4) != 0;
                // what is in that hand, and the last use packet, as they are when the server decides
                VanillaData.ItemInfo used = snapshot.fresh() ? snapshot.slot((flags & 2) != 0 ? 9 : heldSlot) : VanillaData.ItemInfo.EMPTY;
                int startTick = movement.useStartTick;
                boolean sure = snapshot.fresh() && !handUnknown();
                movement.serverUsing = using;
                if (!using) movement.useEndPending++;
                latency.onAnswer(post(ctx), () -> {
                    if (!using) movement.useEndPending--;
                    movement.usingItem = using;
                    movement.endKnown();
                    if (using) {
                        movement.useOffhand = offhand;
                        movement.useItemId = sure ? used.id() : null;
                        // a brush drops the use by itself, on what the client alone sees
                        movement.inferExempt = used.id().equals("minecraft:brush");
                    }
                    // a brush drops the use by itself when the player looks away (BrushItem.onUseTick)
                    if (using && used.usable() && used.useDuration() > 4 && !used.id().equals("minecraft:brush")) {
                        movement.useSpeed = used.useSpeed();
                        movement.usePinnedUntil = startTick + used.useDuration() - 2;
                        movement.useUncertainTicks = movement.usePinned() ? 1 : Math.max(movement.useUncertainTicks, 1);
                    } else {
                        movement.unpinUse();
                        movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 1);
                    }
                });
                if (!spin) compensated.add(pre(), post(ctx), null, b -> b.autoSpinAttackTicks = 0, "spin");
            } else if (v.id() == VanillaData.HEALTH_ID && v.value() instanceof Float hp) {
                boolean isDead = hp <= 0.0F;
                if (isDead) {
                    respawnExpected = true;
                    movement.unpinUse();
                }
                latency.onAnswer(post(ctx), () -> {
                    dead = isDead;
                    if (isDead) checks.inventory.reset();
                });
            } else if (v.id() == VanillaData.POSE_ID && v.value() instanceof net.minecraft.world.entity.Pose pose) {
                boolean sleep = pose == net.minecraft.world.entity.Pose.SLEEPING;
                if (sleep) {
                    // the client lies down as soon as it reads this, which may be a tick before its answer
                    for (SynchedEntityData.DataValue<?> o : values) {
                        if (o.value() instanceof java.util.Optional<?> at && at.orElse(null) instanceof net.minecraft.core.BlockPos bed) bedSent = bed;
                    }
                } else {
                    bedSent = null;
                }
                latency.onAnswer(post(ctx), () -> sleeping = sleep);
                // the server's pose overrides the client's until its next updatePlayerPose (end of tick)
                dev.relaxedac.bukkit.engine.player.Pose mapped = dev.relaxedac.bukkit.engine.player.Pose.fromVanilla(pose.name());
                if (mapped != null) compensated.add(pre(), post(ctx), null, b -> b.pose = mapped, "pose");
            }
        }
    }

    private void otherData(ChannelHandlerContext ctx, int id, List<SynchedEntityData.DataValue<?>> values) {
        EntityTracker.Tracked t = entities.get(id);
        if (t == null) return;
        int hold = -1;
        for (SynchedEntityData.DataValue<?> v : values) hold = Math.max(hold, dev.relaxedac.bukkit.nms.EntityDims.onData(t, v));
        if (hold >= 0) reshape(ctx, t, hold);
        for (SynchedEntityData.DataValue<?> v : values) {
            if (t.firework && v.id() == VanillaData.FIREWORK_ATTACHED_ID && v.value() instanceof OptionalInt attached) {
                if (attached.isPresent() && attached.getAsInt() == entityId && !fireworks.contains(id)) {
                    fireworks.add(id);
                    compensated.add(pre(), post(ctx), e -> e.fireworks++, null, "firework+");
                }
            } else if (v.id() == VanillaData.BABY_ID && v.value() instanceof Boolean baby) {
                latency.onAnswer(post(ctx), () -> t.baby = baby);
            } else if (v.id() == VanillaData.NO_GRAVITY_ID && v.value() instanceof Boolean ng) {
                latency.onAnswer(post(ctx), () -> t.noGravity = ng);
            } else {
                vehicleData(ctx, t, v);
            }
        }
    }

    /** A synced value that sizes or places this entity's hitbox was just sent. */
    private void reshape(ChannelHandlerContext ctx, EntityTracker.Tracked t, int hold) {
        dev.relaxedac.bukkit.nms.EntityDims.shape(t, t.shape);
        entities.reshaped(t, post(ctx), hold);
    }

    /** Synced state that changes how the client moves a mount it steers (sitting camel, dash, rearing, boost). */
    private void vehicleData(ChannelHandlerContext ctx, EntityTracker.Tracked t, SynchedEntityData.DataValue<?> v) {
        dev.relaxedac.bukkit.engine.vehicle.VehicleKind kind = dev.relaxedac.bukkit.engine.vehicle.VehicleKind.fromRegistryName(t.type);
        if (kind == null) return;
        var cat = kind.category();
        boolean camel = cat == dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category.CAMEL;
        boolean horse = cat == dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category.HORSE;
        boolean nautilus = cat == dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category.NAUTILUS;
        boolean pig = cat == dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category.PIG;
        boolean strider = cat == dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category.STRIDER;
        if (camel && v.id() == VanillaData.CAMEL_POSE_TICK_ID && v.value() instanceof Long tick) {
            latency.onAnswer(post(ctx), () -> {
                t.poseChangeTick = tick;
                t.poseChangeTickSync = tick;
            });
        } else if (camel && v.id() == VanillaData.POSE_ID && v.value() instanceof net.minecraft.world.entity.Pose pose) {
            boolean sitting = pose == net.minecraft.world.entity.Pose.SITTING;
            latency.onAnswer(post(ctx), () -> {
                t.sittingPose = sitting;
                t.sittingPoseSync = sitting;
            });
        } else if (((camel && v.id() == VanillaData.CAMEL_DASH_ID) || (nautilus && v.id() == VanillaData.NAUTILUS_DASH_ID))
                && v.value() instanceof Boolean dash) {
            latency.onAnswer(post(ctx), () -> {
                t.dashing = dash;
                t.dashSync = dash;
            });
        } else if ((horse || camel) && v.id() == VanillaData.HORSE_FLAGS_ID && v.value() instanceof Byte flags) {
            boolean rearing = (flags & VanillaData.HORSE_FLAG_STANDING) != 0;
            latency.onAnswer(post(ctx), () -> {
                t.rearing = rearing;
                t.rearingSync = rearing;
            });
        } else if (((pig && v.id() == VanillaData.PIG_BOOST_ID) || (strider && v.id() == VanillaData.STRIDER_BOOST_ID))
                && v.value() instanceof Integer boost) {
            latency.onAnswer(post(ctx), () -> t.boostSync = boost);
        }
    }

    private long gameTimeBase;
    private int gameTimeBaseTick;

    /**
     * The client's level game time during the tick being processed: the last value the server sent, plus the
     * ticks the client has run since (it counts on by itself between the updates).
     */
    public long clientGameTime() { return gameTimeBase + (clientTicks - gameTimeBaseTick); }

    private void respawn(ChannelHandlerContext ctx, CommonPlayerSpawnInfo info) {
        DimensionType dim = info.dimensionType().value();
        boolean nether = info.dimension().identifier().getPath().equals("the_nether");
        int minY = dim.minY(), height = dim.height();
        int mode = info.gameType().getId();
        // the chunks that follow belong to the new level, whenever the client's answer arrives
        world.newLevel(minY, height);
        int entityGen = entities.newLevel();
        sentVehicleId = -1;
        latency.onAnswer(post(ctx), () -> {
            world.reset();
            world.clearPredictions();
            entities.clearBefore(entityGen); // not those already sent for the new level
            fireworks.clear();
            compensated.env().fireworks = 0;
            fireworkRemovalsPending = 0;
            effectExpiry.clear();
            compensated.clear();
            movement.initialized = false;
            // After a death the client starts from rest at the position we are about to send: hardly anything to
            // learn. Two seconds of leniency there was a free flight after every death.
            boolean died = dead;
            movement.graceTicks = died ? 3 : 40;
            clientLoaded = false;
            movesUnloaded = 0;
            loadDeadline = System.nanoTime() + 5_000_000_000L;
            dead = false;
            cameraElsewhere = false; // a new player entity is its own camera
            vehicleId = -1;
            vehicles.reset();
            lastInput = Input.EMPTY;
            // the client has a new player entity: it is not using anything
            movement.usingItem = false;
            movement.useUncertainTicks = 0;
            movement.serverUsing = false;
            movement.endKnown();
            movement.unpinUse();
            checks.badPackets.onNewPlayer();
            settledAfter = System.nanoTime() + (died ? 250_000_000L : 3_000_000_000L);
            checks.inventory.reset();
            checks.timer.reset();
            PlayerEnv e = compensated.env();
            e.fastLava = nether;
            e.worldMinY = minY;
            e.spectator = mode == 3;
            e.creative = mode == 1;
            e.adventure = mode == 2;
        });
    }

    // ------------------------------------------------------------------------------------------
    // actions
    // ------------------------------------------------------------------------------------------

    /** Teleports the player back to a legitimate position (scheduled on the entity's thread). */
    public void setback(double x, double y, double z, float yaw, float pitch) {
        Location loc = new Location(bukkit.getWorld(), x, y, z, yaw, pitch);
        plugin.scheduler().teleport(bukkit, loc);
    }

    /** Resynchronises with a fresh server teleport to the player's current location (join, reload). */
    public void syncTeleport() {
        plugin.scheduler().runAtEntity(bukkit, () -> plugin.scheduler().teleport(bukkit, bukkit.getLocation()));
    }

    public void close() {
        buffered.clear();
    }

    private boolean detached;

    private volatile boolean cameraElsewhere;

    // The world border as the client has it (vanilla's default until the server sends one). While it moves, the
    // client's edge is anywhere between the two sizes.
    private double borderCX, borderCZ, borderSizeA = 5.9999968E7, borderSizeB = 5.9999968E7;

    private void border(double cx, double cz, double a, double b) {
        if (!Double.isFinite(cx) || !Double.isFinite(cz) || !Double.isFinite(a) || !Double.isFinite(b)) return;
        borderCX = cx;
        borderCZ = cz;
        borderSizeA = a;
        borderSizeB = b;
    }

    /**
     * The box is within {@code margin} of the world border's edge (or past it). The client collides with the
     * border there; we do not model it, so it counts as something that may stop the player (never one that
     * moves them further).
     */
    public boolean nearWorldBorder(dev.relaxedac.bukkit.engine.math.Box box, double margin) {
        return nearBorder(box, margin, borderSizeA) || nearBorder(box, margin, borderSizeB);
    }

    private boolean nearBorder(dev.relaxedac.bukkit.engine.math.Box box, double margin, double size) {
        double half = size / 2.0;
        return box.minX() - (borderCX - half) < margin || (borderCX + half) - box.maxX() < margin
                || box.minZ() - (borderCZ - half) < margin || (borderCZ + half) - box.maxZ() < margin;
    }

    /** The client's camera is another entity: it sends no position packets meanwhile. */
    public boolean cameraElsewhere() { return cameraElsewhere; }

    private static final java.lang.reflect.Field CAMERA_ID;

    static {
        java.lang.reflect.Field f = null;
        try {
            f = net.minecraft.network.protocol.game.ClientboundSetCameraPacket.class.getDeclaredField("cameraId");
            f.setAccessible(true);
        } catch (Throwable ignored) {
        }
        CAMERA_ID = f;
    }

    /** The camera entity id (MIN_VALUE when it cannot be read: then treated as "not the player"). */
    private static int cameraId(net.minecraft.network.protocol.game.ClientboundSetCameraPacket cam) {
        try {
            if (CAMERA_ID != null) return CAMERA_ID.getInt(cam);
        } catch (Throwable ignored) {
        }
        return Integer.MIN_VALUE;
    }

    /**
     * Our handler is being removed (plugin disabled or reloaded, or replaced by a fresh one): a partial client
     * tick still held here goes on to the server unchecked and in order, not lost and not sent later than
     * packets that follow it.
     */
    public void detach(ChannelHandlerContext ctx) {
        detached = true;
        if (buffered.isEmpty()) return;
        Packet<?>[] out = buffered.toArray(new Packet<?>[0]);
        buffered.clear();
        for (Packet<?> pk : out) ctx.fireChannelRead(pk);
    }
}
