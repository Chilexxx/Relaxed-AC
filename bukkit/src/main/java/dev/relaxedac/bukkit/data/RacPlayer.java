package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.check.CheckManager;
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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Everything Relaxed AC knows about one connected player. All mutable state is confined to the
 * player's Netty event loop: inbound and outbound packets are both handled there, so the engine runs
 * lock-free and never touches the server thread.
 */
public final class RacPlayer {
    private final RelaxedAC plugin;
    public final Player bukkit;
    public final UUID uuid;
    public final String name;
    private final boolean bedrock;
    private final boolean strict;
    private ChannelHandlerContext ctx;

    private final Latency latency = new Latency();
    private final Compensated compensated = new Compensated(latency);
    private final EntityTracker entities = new EntityTracker(latency);
    private final ReplicaWorld world;
    private final CollisionWorld collision;
    private final CollisionWorld optimisticCollision;
    private final MovementProcessor movement;
    private final CheckManager checks;
    private final TickData tick = new TickData();
    private final MovementProcessor.Result tickResult = new MovementProcessor.Result();

    // inbound tick buffering
    private final List<Packet<?>> buffered = new ArrayList<>(16);
    private boolean tickEndMode;
    private int movesWithoutTickEnd;
    private long bufferStartNanos;
    private boolean timeoutScheduled;

    // outbound transaction coalescing
    private int deferredPing = Integer.MIN_VALUE;

    // misc client state
    private int entityId = -1;
    private int vehicleId = -1;
    private boolean clientLoaded;
    private boolean dead;
    private boolean sleeping;
    private volatile boolean exempt;
    private int lastKnockbackTick = -1000;
    private int clientTicks;
    private int heldSlot;
    private final IntOpenHashSet fireworks = new IntOpenHashSet();
    private int blockSequenceAcked = -1;
    private long lastSecondTick = System.nanoTime();
    public String brand = "unknown";

    public RacPlayer(RelaxedAC plugin, Player player, boolean bedrock, boolean strict) {
        this.plugin = plugin;
        this.bukkit = player;
        this.uuid = player.getUniqueId();
        this.name = player.getName();
        this.bedrock = bedrock;
        this.strict = strict;
        int minY = player.getWorld().getMinHeight();
        int height = player.getWorld().getMaxHeight() - minY;
        this.world = new ReplicaWorld(minY, height, plugin.blockTable().airId());
        this.collision = new CollisionWorld(world, plugin.blockTable(), null) {
        };
        this.optimisticCollision = new CollisionWorld(world.optimisticView(), plugin.blockTable(), null);
        this.movement = new MovementProcessor(this);
        this.checks = new CheckManager(this);
        this.entityId = player.getEntityId();
        this.heldSlot = player.getInventory().getHeldItemSlot();
        VanillaData.initEnv(Nms.handle(player), compensated.env());
        movement.flyingClient = compensated.env().serverFlying;
        movement.sprinting = player.isSprinting();
    }

    // ------------------------------------------------------------------------------------------
    // accessors
    // ------------------------------------------------------------------------------------------

    public RelaxedAC plugin() { return plugin; }
    public boolean bedrock() { return bedrock; }
    /** Full 1:1 prediction (native 26.2 Java client). Others get the lenient envelope checks. */
    public boolean strictMovement() { return strict && !bedrock; }
    public boolean exempt() { return exempt; }
    public void setExempt(boolean e) { exempt = e; }
    public Latency latency() { return latency; }
    public Compensated compensated() { return compensated; }
    public EntityTracker entities() { return entities; }
    public ReplicaWorld world() { return world; }
    public CollisionWorld collisionWorld() { return collision.withEntities(entities.collidersNear(movement.box(), vehicleId)); }
    public CollisionWorld optimisticCollisionWorld() { return optimisticCollision.withEntities(entities.collidersNear(movement.box(), vehicleId)); }
    public MovementProcessor movement() { return movement; }
    public CheckManager checks() { return checks; }
    public boolean clientLoaded() { return clientLoaded; }
    public int vehicleId() { return vehicleId; }
    public boolean dead() { return dead; }
    public boolean sleeping() { return sleeping; }
    public int clientTicks() { return clientTicks; }
    public int entityId() { return entityId; }
    public int heldSlot() { return heldSlot; }
    public int ping() { return (int) latency.rttMillis(); }
    public int fireworkBoosts() { return movement.body.fallFlying ? fireworks.size() : 0; }
    public boolean recentlyKnockedBack() { return clientTicks - lastKnockbackTick < 20; }
    public boolean tickEndMode() { return tickEndMode; }

    public void attach(ChannelHandlerContext ctx) {
        this.ctx = ctx;
    }

    // ------------------------------------------------------------------------------------------
    // inbound
    // ------------------------------------------------------------------------------------------

    public void inbound(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof Packet<?> packet)) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (packet instanceof ServerboundPongPacket pong && latency.isOurs(pong.getId())) {
            if (!latency.answer(pong.getId())) checks.badPackets.transactionOrder(pong.getId());
            return; // ours: never forwarded
        }
        if (!isTickPacket(packet)) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (packet instanceof ServerboundClientTickEndPacket) {
            tickEndMode = true;
            buffered.add(packet);
            processTick(ctx);
            return;
        }
        if (!tickEndMode) {
            // Clients without tick-end packets (older protocol via a translator, Bedrock via Geyser):
            // each movement packet is a tick boundary and only envelope checks apply.
            buffered.add(packet);
            if (packet instanceof ServerboundMovePlayerPacket && ++movesWithoutTickEnd >= 1) processTick(ctx);
            else if (buffered.size() > 64) processTick(ctx);
            return;
        }
        if (buffered.isEmpty()) bufferStartNanos = System.nanoTime();
        buffered.add(packet);
        if (!timeoutScheduled) {
            timeoutScheduled = true;
            ctx.executor().schedule(() -> {
                timeoutScheduled = false;
                if (!buffered.isEmpty() && System.nanoTime() - bufferStartNanos > 150_000_000L) {
                    checks.badPackets.missingTickEnd();
                    processTick(ctx);
                }
            }, 200, TimeUnit.MILLISECONDS);
        }
    }

    private static boolean isTickPacket(Packet<?> p) {
        return p instanceof ServerboundMovePlayerPacket || p instanceof ServerboundPlayerInputPacket
                || p instanceof ServerboundPlayerCommandPacket || p instanceof ServerboundPlayerAbilitiesPacket
                || p instanceof ServerboundAttackPacket || p instanceof ServerboundInteractPacket
                || p instanceof ServerboundSwingPacket || p instanceof ServerboundUseItemPacket
                || p instanceof ServerboundUseItemOnPacket || p instanceof ServerboundPlayerActionPacket
                || p instanceof ServerboundSetCarriedItemPacket || p instanceof ServerboundContainerClickPacket
                || p instanceof ServerboundAcceptTeleportationPacket || p instanceof ServerboundClientTickEndPacket
                || p instanceof ServerboundMoveVehiclePacket || p instanceof ServerboundPaddleBoatPacket
                || p instanceof ServerboundPlayerLoadedPacket;
    }

    /** Processes one buffered client tick, runs every check, then forwards what survives. */
    private void processTick(ChannelHandlerContext ctx) {
        tick.reset();
        boolean hasTickEnd = false;
        int moveIndex = -1;
        ServerboundMovePlayerPacket move = null;
        Packet<?>[] out = buffered.toArray(new Packet<?>[0]);
        buffered.clear();
        for (int i = 0; i < out.length; i++) {
            Packet<?> pk = out[i];
            try {
                if (pk instanceof ServerboundMovePlayerPacket m) {
                    if (movement.consumeEcho()) {
                        if (m.hasPosition()) {
                            movement.lastX = m.getX(0);
                            movement.lastY = m.getY(0);
                            movement.lastZ = m.getZ(0);
                        }
                        continue;
                    }
                    if (move != null) checks.badPackets.duplicateMove();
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
                    if (!checks.badPackets.checkMove(tick)) out[i] = null;
                } else if (pk instanceof ServerboundClientTickEndPacket) {
                    hasTickEnd = true;
                } else if (!handleTickPacket(pk)) {
                    out[i] = null;
                }
            } catch (Throwable t) {
                plugin.debugError(name, t);
            }
        }

        if (hasTickEnd || !tickEndMode) {
            clientTicks++;
            entities.tick();
            checks.timer.onTick(hasTickEnd);
            try {
                if (tickEndMode || move != null) {
                    movement.tick(tick, tickResult);
                    if (moveIndex >= 0 && out[moveIndex] != null) {
                        if (tickResult.dropMove) {
                            out[moveIndex] = null;
                        } else if (tickResult.groundOverride >= 0 && move != null) {
                            out[moveIndex] = withGround(move, tickResult.groundOverride == 1);
                        }
                    }
                }
                checks.afterTick(tick);
            } catch (Throwable t) {
                plugin.debugError(name, t);
            }
            long now = System.nanoTime();
            if (now - lastSecondTick > 1_000_000_000L) {
                lastSecondTick = now;
                checks.everySecond();
            }
        }
        for (Packet<?> pk : out) if (pk != null) ctx.fireChannelRead(pk);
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

    /** Handles one non-movement tick packet. Returns false to drop it. */
    private boolean handleTickPacket(Packet<?> pk) {
        if (pk instanceof ServerboundPlayerInputPacket ip) {
            Input in = ip.input();
            movement.kForward = in.forward();
            movement.kBackward = in.backward();
            movement.kLeft = in.left();
            movement.kRight = in.right();
            movement.kJump = in.jump();
            movement.kShift = in.shift();
            movement.kSprint = in.sprint();
            checks.inventory.onInput(in);
            return true;
        }
        if (pk instanceof ServerboundPlayerCommandPacket cmd) {
            switch (cmd.getAction()) {
                case START_SPRINTING -> {
                    if (movement.sprinting) checks.badPackets.duplicateSprint();
                    movement.sprinting = true;
                }
                case STOP_SPRINTING -> movement.sprinting = false;
                case START_FALL_FLYING -> tick.startFallFlying = true;
                case STOP_SLEEPING -> sleeping = false;
                default -> {
                }
            }
            return true;
        }
        if (pk instanceof ServerboundPlayerAbilitiesPacket ab) {
            if (ab.isFlying() && !compensated.env().mayfly) {
                checks.badPackets.illegalFly();
                return false;
            }
            tick.flyingToggle = ab.isFlying() ? 1 : 0;
            movement.flyingClient = ab.isFlying();
            return true;
        }
        if (pk instanceof ServerboundAcceptTeleportationPacket acc) {
            if (!movement.onAcceptTeleport(acc.getId())) checks.badPackets.unknownTeleport(acc.getId());
            return true;
        }
        if (pk instanceof ServerboundPlayerLoadedPacket) {
            clientLoaded = true;
            return true;
        }
        if (pk instanceof ServerboundSetCarriedItemPacket slot) {
            if (slot.getSlot() == heldSlot) checks.badPackets.sameSlot();
            heldSlot = slot.getSlot();
            tick.slotChanged = true;
            if (movement.usingItem) {
                movement.usingItem = false;
                movement.useUncertainTicks = 2;
            }
            return true;
        }
        if (pk instanceof ServerboundPlayerActionPacket act) {
            if (act.getAction() == ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM) {
                tick.releasedItem = true;
                movement.usingItem = false;
                movement.useUncertainTicks = 1;
            }
            return checks.world.onAction(act, tick);
        }
        if (pk instanceof ServerboundUseItemPacket use) {
            tick.usedItem = true;
            VanillaData.UseInfo info = VanillaData.useInfo(Nms.handle(bukkit), use.getHand());
            if (info.usable()) {
                movement.usingItem = true;
                movement.useSpeed = info.speed();
                movement.useUncertainTicks = 3;
            }
            return checks.world.onUseItem(use, tick);
        }
        if (pk instanceof ServerboundUseItemOnPacket useOn) {
            tick.placePackets++;
            return checks.world.onUseItemOn(useOn, tick);
        }
        if (pk instanceof ServerboundAttackPacket atk) {
            tick.attacks++;
            return checks.combat.onAttack(atk.entityId(), tick);
        }
        if (pk instanceof ServerboundInteractPacket it) {
            return checks.combat.onInteract(it, tick);
        }
        if (pk instanceof ServerboundSwingPacket) {
            tick.swung = true;
            checks.combat.onSwing();
            return true;
        }
        if (pk instanceof ServerboundContainerClickPacket click) {
            tick.inventoryClick = true;
            return checks.inventory.onClick(click, tick);
        }
        if (pk instanceof ServerboundMoveVehiclePacket mv) {
            return checks.vehicle.onMoveVehicle(mv);
        }
        return true;
    }

    // ------------------------------------------------------------------------------------------
    // outbound
    // ------------------------------------------------------------------------------------------

    public void outbound(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (msg instanceof ClientboundBundlePacket bundle) {
            for (Packet<?> sub : bundle.subPackets()) track(ctx, sub);
        } else if (msg instanceof Packet<?> p) {
            track(ctx, p);
        }
        ctx.write(msg, promise);
    }

    /** Post-ping id for the change being written now (coalesced, written right after this task). */
    private int post(ChannelHandlerContext ctx) {
        if (deferredPing == Integer.MIN_VALUE) {
            deferredPing = latency.allocate();
            ctx.executor().execute(() -> {
                int id = deferredPing;
                deferredPing = Integer.MIN_VALUE;
                latency.written(id);
                ctx.writeAndFlush(new ClientboundPingPacket(id));
            });
        }
        return deferredPing;
    }

    private int pre() { return latency.lastWrittenId(); }

    /** Sends a standalone transaction (keeps RTT and interpolation timing fresh while idle). */
    public void heartbeat() {
        ChannelHandlerContext c = ctx;
        if (c == null) return;
        c.executor().execute(() -> {
            if (deferredPing == Integer.MIN_VALUE && latency.oldestPendingMillis() < 50) post(c);
            checks.badPackets.checkTransactionTimeout();
        });
    }

    private void track(ChannelHandlerContext ctx, Packet<?> pk) {
        try {
            trackUnsafe(ctx, pk);
        } catch (Throwable t) {
            plugin.debugError(name, t);
        }
    }

    private void trackUnsafe(ChannelHandlerContext ctx, Packet<?> pk) {
        if (pk instanceof ClientboundLevelChunkWithLightPacket chunk) {
            FriendlyByteBuf buf = chunk.getChunkData().getReadBuffer();
            byte[] arr = buf.array();
            int off = buf.arrayOffset() + buf.readerIndex();
            Section[] sections = ChunkParser.parse(arr, off, off + buf.readableBytes(), world.sectionCount(), plugin.sectionCache());
            world.putColumn(chunk.getX(), chunk.getZ(), sections);
            return;
        }
        if (pk instanceof ClientboundForgetLevelChunkPacket forget) {
            int cx = forget.pos().x(), cz = forget.pos().z();
            latency.onAnswer(post(ctx), () -> world.removeColumn(cx, cz));
            return;
        }
        if (pk instanceof ClientboundBlockUpdatePacket bu) {
            BlockPos pos = bu.getPos();
            int state = Nms.stateId(bu.getBlockState());
            blockChange(ctx, pos.getX(), pos.getY(), pos.getZ(), state);
            return;
        }
        if (pk instanceof ClientboundSectionBlocksUpdatePacket sbu) {
            sbu.runUpdates((pos, state) -> blockChange(ctx, pos.getX(), pos.getY(), pos.getZ(), Nms.stateId(state)));
            return;
        }
        if (pk instanceof ClientboundBlockChangedAckPacket ack) {
            int seq = ack.sequence();
            latency.onAnswer(post(ctx), () -> {
                blockSequenceAcked = Math.max(blockSequenceAcked, seq);
                checks.world.onAck(seq);
            });
            return;
        }
        if (pk instanceof ClientboundSetEntityMotionPacket motion) {
            if (motion.id() == entityId) {
                Vec3 v = motion.movement();
                Vec3d dv = new Vec3d(v.x, v.y, v.z);
                compensated.add(pre(), post(ctx), null, b -> b.delta = dv, "velocity");
                lastKnockbackTick = clientTicks;
                checks.velocity.onVelocity(dv);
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
            movement.onOutboundTeleport(pos.id(), pos.change(), pos.relatives());
            post(ctx);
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
            latency.onAnswer(post(ctx), () -> movement.flyingClient = flying);
            return;
        }
        if (pk instanceof ClientboundUpdateAttributesPacket attr && attr.getEntityId() == entityId) {
            var values = VanillaData.attributes(attr);
            compensated.add(pre(), post(ctx), e -> VanillaData.applyAttributes(e, values), null, "attributes");
            return;
        }
        if (pk instanceof ClientboundUpdateAttributesPacket attr) {
            Double scale = VanillaData.scaleOf(attr);
            EntityTracker.Tracked t = entities.get(attr.getEntityId());
            if (scale != null && t != null) {
                float base = VanillaData.baseWidth(t.type), baseH = VanillaData.baseHeight(t.type);
                t.width = (float) (base * scale);
                t.height = (float) (baseH * scale);
            }
            return;
        }
        if (pk instanceof ClientboundUpdateMobEffectPacket eff && eff.getEntityId() == entityId) {
            String id = eff.getEffect().getRegisteredName();
            int amp = eff.getEffectAmplifier();
            compensated.add(pre(), post(ctx), e -> VanillaData.applyEffect(e, id, amp), null, "effect:" + id);
            return;
        }
        if (pk instanceof ClientboundRemoveMobEffectPacket rem && rem.entityId() == entityId) {
            String id = rem.effect().getRegisteredName();
            compensated.add(pre(), post(ctx), e -> VanillaData.applyEffect(e, id, -1), null, "effect-:" + id);
            return;
        }
        if (pk instanceof ClientboundGameEventPacket ge && ge.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE) {
            int mode = (int) ge.getParam();
            compensated.add(pre(), post(ctx), e -> {
                e.spectator = mode == 3;
                e.creative = mode == 1;
            }, null, "gamemode");
            return;
        }
        if (pk instanceof ClientboundSetEntityDataPacket data) {
            if (data.id() == entityId) selfData(ctx, data.packedItems());
            else checks.combat.onEntityData(data.id(), data.packedItems(), fireworks, entityId);
            return;
        }
        if (pk instanceof ClientboundSetPassengersPacket pass) {
            int vehicle = pass.getVehicle();
            boolean contains = false;
            for (int id : pass.getPassengers()) if (id == entityId) { contains = true; break; }
            boolean riding = contains;
            latency.onAnswer(post(ctx), () -> {
                if (riding) vehicleId = vehicle;
                else if (vehicleId == vehicle) vehicleId = -1;
            });
            return;
        }
        if (pk instanceof ClientboundAddEntityPacket add) {
            EntityType<?> type = add.getType();
            EntityTracker.Tracked t = entities.add(add.getId(), VanillaData.typeName(type), type.getWidth(), type.getHeight(),
                    add.getX(), add.getY(), add.getZ());
            t.living = VanillaData.isLiving(type);
            t.collidable = VanillaData.isCollidable(type);
            t.player = type == EntityType.PLAYER;
            t.lerpTicks = EntityTracker.LERP_STEPS + 1;
            latency.onAnswer(post(ctx), () -> t.lerpTicks = 0);
            return;
        }
        if (pk instanceof ClientboundMoveEntityPacket me && me.hasPosition()) {
            int id = VanillaData.moveEntityId(me);
            entities.moveRelative(id, me.getXa() / 4096.0, me.getYa() / 4096.0, me.getZa() / 4096.0, post(ctx));
            return;
        }
        if (pk instanceof ClientboundTeleportEntityPacket tp) {
            EntityTracker.Tracked t = entities.get(tp.id());
            if (t != null) {
                Vec3 pos = tp.change().position();
                double nx = tp.relatives().contains(net.minecraft.world.entity.Relative.X) ? t.x + pos.x : pos.x;
                double ny = tp.relatives().contains(net.minecraft.world.entity.Relative.Y) ? t.y + pos.y : pos.y;
                double nz = tp.relatives().contains(net.minecraft.world.entity.Relative.Z) ? t.z + pos.z : pos.z;
                entities.moveTo(tp.id(), nx, ny, nz, post(ctx));
            }
            return;
        }
        if (pk instanceof ClientboundEntityPositionSyncPacket sync) {
            Vec3 pos = sync.values().position();
            entities.moveTo(sync.id(), pos.x, pos.y, pos.z, post(ctx));
            return;
        }
        if (pk instanceof ClientboundRemoveEntitiesPacket rm) {
            int postId = post(ctx);
            for (int id : rm.getEntityIds()) {
                entities.remove(id, postId);
                if (fireworks.contains(id)) latency.onAnswer(postId, () -> fireworks.remove(id));
            }
            return;
        }
        if (pk instanceof ClientboundRespawnPacket rs) {
            respawn(ctx, rs.commonPlayerSpawnInfo());
            return;
        }
        if (pk instanceof ClientboundLoginPacket login) {
            entityId = login.playerId();
            respawn(ctx, login.commonPlayerSpawnInfo());
            return;
        }
        if (pk instanceof ClientboundSetHeldSlotPacket held) {
            int s = held.slot();
            latency.onAnswer(post(ctx), () -> heldSlot = s);
        }
    }

    private void blockChange(ChannelHandlerContext ctx, int x, int y, int z, int state) {
        world.addPending(x, y, z, state);
        latency.onAnswer(post(ctx), () -> world.confirmPending(x, y, z, state));
    }

    private void selfData(ChannelHandlerContext ctx, List<SynchedEntityData.DataValue<?>> values) {
        for (SynchedEntityData.DataValue<?> v : values) {
            if (v.id() == VanillaData.SHARED_FLAGS_ID && v.value() instanceof Byte flags) {
                boolean gliding = (flags & (1 << 7)) != 0;
                compensated.add(pre(), post(ctx), null, b -> b.fallFlying = gliding, "elytra");
            } else if (v.id() == VanillaData.LIVING_FLAGS_ID && v.value() instanceof Byte flags) {
                boolean using = (flags & 1) != 0;
                boolean spin = (flags & 4) != 0;
                latency.onAnswer(post(ctx), () -> {
                    movement.usingItem = using;
                    movement.useUncertainTicks = Math.max(movement.useUncertainTicks, 1);
                });
                if (!spin) compensated.add(pre(), post(ctx), null, b -> b.autoSpinAttackTicks = 0, "spin");
            } else if (v.id() == VanillaData.HEALTH_ID && v.value() instanceof Float hp) {
                boolean isDead = hp <= 0.0F;
                latency.onAnswer(post(ctx), () -> dead = isDead);
            } else if (v.id() == VanillaData.POSE_ID && v.value() instanceof net.minecraft.world.entity.Pose pose) {
                boolean sleep = pose == net.minecraft.world.entity.Pose.SLEEPING;
                latency.onAnswer(post(ctx), () -> sleeping = sleep);
            }
        }
    }

    private void respawn(ChannelHandlerContext ctx, CommonPlayerSpawnInfo info) {
        DimensionType dim = info.dimensionType().value();
        boolean nether = info.dimension().identifier().getPath().equals("the_nether");
        int minY = dim.minY(), height = dim.height();
        int mode = info.gameType().getId();
        latency.onAnswer(post(ctx), () -> {
            world.reset(minY, height);
            world.clearPredictions();
            entities.clear();
            fireworks.clear();
            compensated.clear();
            movement.initialized = false;
            movement.graceTicks = 40;
            clientLoaded = false;
            dead = false;
            vehicleId = -1;
            PlayerEnv e = compensated.env();
            e.fastLava = nether;
            e.worldMinY = minY;
            e.spectator = mode == 3;
            e.creative = mode == 1;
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

    public Box eyeBox() {
        return movement.box();
    }

    public void onFireworkAttached(int id) {
        fireworks.add(id);
    }

    public void close() {
        buffered.clear();
    }
}
