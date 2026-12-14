package dev.relaxedac.bukkit.nms;

import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.world.BlockView;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.item.component.UseEffects;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin bridge to vanilla code that is pure (no world access) and therefore safe to call from Netty
 * threads: attribute arithmetic, block destroy speeds, outline-shape raycasts against our replica, and
 * the ids of synched entity data fields.
 */
public final class VanillaData {
    public static final int SHARED_FLAGS_ID;
    public static final int POSE_ID;
    public static final int LIVING_FLAGS_ID;
    public static final int HEALTH_ID;
    public static final int FIREWORK_ATTACHED_ID;
    public static final int BABY_ID;
    public static final int NO_GRAVITY_ID;
    /** Synced state the client's vehicle physics depend on (ids are per entity class: check the type first). */
    public static final int CAMEL_POSE_TICK_ID, CAMEL_DASH_ID, NAUTILUS_DASH_ID, HORSE_FLAGS_ID, PIG_BOOST_ID, STRIDER_BOOST_ID;
    public static final int HORSE_FLAG_STANDING = 32;
    private static final Field MOVE_ENTITY_ID;
    private static final Field EVENT_ENTITY_ID;
    public static final Identifier SPRINT_MODIFIER = Identifier.withDefaultNamespace("sprinting");

    static {
        SHARED_FLAGS_ID = accessorId(Entity.class, "DATA_SHARED_FLAGS_ID");
        POSE_ID = accessorId(Entity.class, "DATA_POSE");
        LIVING_FLAGS_ID = accessorId(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
        HEALTH_ID = accessorId(LivingEntity.class, "DATA_HEALTH_ID");
        FIREWORK_ATTACHED_ID = accessorId(FireworkRocketEntity.class, "DATA_ATTACHED_TO_TARGET");
        BABY_ID = accessorId(net.minecraft.world.entity.AgeableMob.class, "DATA_BABY_ID");
        NO_GRAVITY_ID = accessorId(Entity.class, "DATA_NO_GRAVITY");
        CAMEL_POSE_TICK_ID = accessorId(net.minecraft.world.entity.animal.camel.Camel.class, "LAST_POSE_CHANGE_TICK");
        CAMEL_DASH_ID = accessorId(net.minecraft.world.entity.animal.camel.Camel.class, "DASH");
        NAUTILUS_DASH_ID = accessorId(net.minecraft.world.entity.animal.nautilus.AbstractNautilus.class, "DASH");
        HORSE_FLAGS_ID = accessorId(net.minecraft.world.entity.animal.equine.AbstractHorse.class, "DATA_ID_FLAGS");
        PIG_BOOST_ID = accessorId(net.minecraft.world.entity.animal.pig.Pig.class, "DATA_BOOST_TIME");
        STRIDER_BOOST_ID = accessorId(net.minecraft.world.entity.monster.Strider.class, "DATA_BOOST_TIME");
        try {
            MOVE_ENTITY_ID = ClientboundMoveEntityPacket.class.getDeclaredField("entityId");
            MOVE_ENTITY_ID.setAccessible(true);
            EVENT_ENTITY_ID = net.minecraft.network.protocol.game.ClientboundEntityEventPacket.class.getDeclaredField("entityId");
            EVENT_ENTITY_ID.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private VanillaData() {
    }

    private static int accessorId(Class<?> owner, String field) {
        try {
            Field f = owner.getDeclaredField(field);
            f.setAccessible(true);
            return ((EntityDataAccessor<?>) f.get(null)).id();
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static int entityEventId(net.minecraft.network.protocol.game.ClientboundEntityEventPacket p) {
        try {
            return EVENT_ENTITY_ID.getInt(p);
        } catch (IllegalAccessException e) {
            return -1;
        }
    }

    public static int moveEntityId(ClientboundMoveEntityPacket p) {
        try {
            return MOVE_ENTITY_ID.getInt(p);
        } catch (IllegalAccessException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------------------------------
    // attributes
    // ------------------------------------------------------------------------------------------

    /** Final attribute values as the client computes them (excluding the client-side sprint modifier). */
    public static Map<String, Double> attributes(ClientboundUpdateAttributesPacket p) {
        Map<String, Double> out = new HashMap<>();
        for (ClientboundUpdateAttributesPacket.AttributeSnapshot s : p.getValues()) {
            out.put(s.attribute().getRegisteredName(), compute(s.attribute(), s.base(), s.modifiers()));
        }
        return out;
    }

    private static double compute(Holder<Attribute> attr, double base, Iterable<AttributeModifier> mods) {
        AttributeInstance inst = new AttributeInstance(attr, i -> {
        });
        inst.setBaseValue(base);
        for (AttributeModifier m : mods) {
            if (m.id().equals(SPRINT_MODIFIER)) continue;
            inst.addTransientModifier(m);
        }
        return inst.getValue();
    }

    private static final Identifier SUFFOCATING_MODIFIER = Identifier.withDefaultNamespace("suffocating");

    /**
     * A strider's movement speed {warm, cold}. The server sends the value with its own idea of "cold" baked in
     * ({@code Strider.setSuffocating}), but the client re-decides that every tick from the blocks around the
     * strider and adds or removes the modifier itself, so both values are needed. Null when the packet does not
     * carry the movement speed.
     */
    public static double[] striderSpeeds(ClientboundUpdateAttributesPacket p) {
        for (ClientboundUpdateAttributesPacket.AttributeSnapshot s : p.getValues()) {
            if (!s.attribute().getRegisteredName().equals("minecraft:movement_speed")) continue;
            double[] out = new double[2];
            for (int cold = 0; cold < 2; cold++) {
                AttributeInstance inst = new AttributeInstance(s.attribute(), i -> {
                });
                inst.setBaseValue(s.base());
                for (AttributeModifier m : s.modifiers()) {
                    if (!m.id().equals(SUFFOCATING_MODIFIER)) inst.addTransientModifier(m);
                }
                if (cold == 1) {
                    inst.addTransientModifier(new AttributeModifier(SUFFOCATING_MODIFIER, -0.34F, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
                }
                out[cold] = inst.getValue();
            }
            return out;
        }
        return null;
    }

    public static Double scaleOf(ClientboundUpdateAttributesPacket p) {
        for (ClientboundUpdateAttributesPacket.AttributeSnapshot s : p.getValues()) {
            if (s.attribute().getRegisteredName().equals("minecraft:scale")) return compute(s.attribute(), s.base(), s.modifiers());
        }
        return null;
    }

    public static void applyAttributes(PlayerEnv e, Map<String, Double> values) {
        values.forEach((k, v) -> applyAttribute(e, k, v));
    }

    public static void applyAttribute(PlayerEnv e, String name, double v) {
        switch (name) {
            case "minecraft:movement_speed" -> e.movementSpeed = v;
            case "minecraft:jump_strength" -> e.jumpStrength = v;
            case "minecraft:gravity" -> e.gravity = v;
            case "minecraft:step_height" -> e.stepHeight = v;
            case "minecraft:sneaking_speed" -> e.sneakingSpeed = v;
            case "minecraft:water_movement_efficiency" -> e.waterMovementEfficiency = v;
            case "minecraft:movement_efficiency" -> e.movementEfficiency = v;
            case "minecraft:scale" -> e.scale = v;
            case "minecraft:entity_interaction_range" -> e.entityInteractionRange = v;
            case "minecraft:block_interaction_range" -> e.blockInteractionRange = v;
            case "minecraft:safe_fall_distance" -> e.safeFallDistance = v;
            case "minecraft:block_break_speed" -> e.blockBreakSpeed = v;
            case "minecraft:mining_efficiency" -> e.miningEfficiency = v;
            case "minecraft:submerged_mining_speed" -> e.submergedMiningSpeed = v;
            case "minecraft:attack_speed" -> e.attackSpeed = v;
            default -> {
                if (name.endsWith("friction_modifier")) e.frictionModifier = v;
                else if (name.endsWith("air_drag_modifier")) e.airDragModifier = v;
                else if (name.endsWith("bounciness")) e.bounciness = v;
            }
        }
    }

    public static void applyEffect(PlayerEnv e, String id, int amp) {
        switch (id) {
            case "minecraft:jump_boost" -> e.jumpBoost = amp;
            case "minecraft:levitation" -> e.levitation = amp;
            case "minecraft:slow_falling" -> e.slowFalling = amp >= 0;
            case "minecraft:dolphins_grace" -> e.dolphinsGrace = amp >= 0;
            case "minecraft:weaving" -> e.weaving = amp >= 0;
            case "minecraft:haste" -> e.haste = amp;
            case "minecraft:conduit_power" -> e.conduitPower = amp;
            case "minecraft:mining_fatigue" -> e.miningFatigue = amp;
            default -> {
            }
        }
    }

    /** Initial environment from the server-side player (called on the entity's thread at join). */
    public static void initEnv(ServerPlayer sp, PlayerEnv e) {
        for (AttributeInstance inst : sp.getAttributes().getSyncableAttributes()) {
            applyAttribute(e, inst.getAttribute().getRegisteredName(),
                    compute(inst.getAttribute(), inst.getBaseValue(), inst.getModifiers()));
        }
        e.movementSpeed = compute(sp.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED).getAttribute(),
                sp.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED).getBaseValue(),
                sp.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED).getModifiers());
        for (MobEffectInstance eff : sp.getActiveEffects()) applyEffect(e, eff.getEffect().getRegisteredName(), eff.getAmplifier());
        e.mayfly = sp.getAbilities().mayfly;
        e.serverFlying = sp.getAbilities().flying;
        e.flySpeed = sp.getAbilities().getFlyingSpeed();
        e.instabuild = sp.getAbilities().instabuild;
        int mode = sp.gameMode.getGameModeForPlayer().getId();
        e.spectator = mode == 3;
        e.creative = mode == 1;
        e.adventure = mode == 2;
        e.worldMinY = sp.level().getMinY();
        e.fastLava = sp.level().dimension().identifier().getPath().equals("the_nether");
    }

    // ------------------------------------------------------------------------------------------
    // equipment snapshot (taken on the entity's thread, read on Netty)
    // ------------------------------------------------------------------------------------------

    /** Item properties that matter to checks, per hotbar slot (0-8) and offhand (9). */
    public record ItemInfo(boolean empty, String id, float useSpeed, boolean useCanSprint, float riptide,
                           Tool tool, AttackRange attackRange, boolean food, boolean usable, boolean piercing, ItemStack stack, int useDuration) {
        public static final ItemInfo EMPTY = new ItemInfo(true, "minecraft:air", 0.2F, false, 0, null, null, false, false, false, ItemStack.EMPTY, 0);
    }

    /** An item a right click puts on the feet. */
    public static boolean equipsFeet(ItemInfo info) {
        if (info.empty()) return false;
        var eq = info.stack().get(DataComponents.EQUIPPABLE);
        return eq != null && eq.slot() == EquipmentSlot.FEET;
    }

    /** An item a right click puts on (swapping what was worn there into the hand). */
    public static boolean equips(ItemInfo info) {
        return !info.empty() && info.stack().get(DataComponents.EQUIPPABLE) != null;
    }

    /** {@code wear}: the ids of what is on head, chest, legs and feet (for replays). */
    public record Snapshot(ItemInfo[] hand, String[] wear, boolean canGlide, boolean leatherBoots, int food, long time) {
        public static final Snapshot EMPTY = new Snapshot(new ItemInfo[0], new String[]{"minecraft:air", "minecraft:air", "minecraft:air", "minecraft:air"},
                false, false, 20, 0L);

        public ItemInfo slot(int i) { return i >= 0 && i < hand.length ? hand[i] : ItemInfo.EMPTY; }

        /** Taken within the last 250 ms (safe to judge item-dependent impossibilities on). */
        public boolean fresh() { return System.nanoTime() - time < 250_000_000L && hand.length > 0; }
    }

    public static Snapshot snapshot(ServerPlayer sp) {
        ItemInfo[] hand = new ItemInfo[10];
        for (int i = 0; i < 9; i++) hand[i] = info(sp, sp.getInventory().getItem(i));
        hand[9] = info(sp, sp.getOffhandItem());
        boolean glide = false;
        for (EquipmentSlot slot : EquipmentSlot.VALUES) {
            if (LivingEntity.canGlideUsing(sp.getItemBySlot(slot), slot)) {
                glide = true;
                break;
            }
        }
        boolean leather = sp.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS);
        String[] wear = new String[4];
        EquipmentSlot[] worn = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};
        for (int i = 0; i < 4; i++) {
            ItemStack s = sp.getItemBySlot(worn[i]);
            wear[i] = s.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
        }
        return new Snapshot(hand, wear, glide, leather, sp.getFoodData().getFoodLevel(), System.nanoTime());
    }

    /**
     * What matters about an item for breaking and reaching, read from a packet (any thread): no player is at
     * hand for the rest.
     */
    public static ItemInfo toolInfo(ItemStack s) {
        if (s == null || s.isEmpty()) return ItemInfo.EMPTY;
        UseEffects ue = s.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT);
        return new ItemInfo(false, BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), ue.speedMultiplier(), ue.canSprint(),
                0, s.get(DataComponents.TOOL), s.get(DataComponents.ATTACK_RANGE), s.has(DataComponents.FOOD), false,
                s.has(DataComponents.PIERCING_WEAPON), s, 0);
    }

    private static ItemInfo info(ServerPlayer sp, ItemStack s) {
        if (s == null || s.isEmpty()) return ItemInfo.EMPTY;
        UseEffects ue = s.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT);
        float riptide = 0;
        try {
            riptide = EnchantmentHelper.getTridentSpinAttackStrength(s, sp);
        } catch (Throwable ignored) {
        }
        int useDuration = s.getUseDuration(sp);
        boolean usable = useDuration > 0;
        return new ItemInfo(false, BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), ue.speedMultiplier(), ue.canSprint(),
                riptide, s.get(DataComponents.TOOL), s.get(DataComponents.ATTACK_RANGE), s.has(DataComponents.FOOD), usable,
                s.has(DataComponents.PIERCING_WEAPON), s, useDuration);
    }

    public static InteractionHand otherHand(InteractionHand h) {
        return h == InteractionHand.MAIN_HAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
    }

    // ------------------------------------------------------------------------------------------
    // block breaking (port of Player#getDestroySpeed / BlockBehaviour#getDestroyProgress)
    // ------------------------------------------------------------------------------------------

    public static BlockState state(int id) {
        BlockState s = Block.stateById(id);
        return s == null ? Blocks.AIR.defaultBlockState() : s;
    }

    /** Per-tick destroy progress of {@code stateId} with the given tool and player state. */
    public static float destroyProgress(int stateId, ItemInfo held, PlayerEnv e, boolean onGround, boolean eyeInWater) {
        BlockState state = state(stateId);
        float hardness = state.getDestroySpeed(null, null);
        if (hardness == -1.0F) return 0.0F;
        Tool tool = held == null ? null : held.tool();
        boolean correct = !state.requiresCorrectToolForDrops() || (tool != null && tool.isCorrectForDrops(state));
        float speed = tool == null ? 1.0F : tool.getMiningSpeed(state);
        if (speed > 1.0F) speed += (float) e.miningEfficiency;
        if (e.haste >= 0 || e.conduitPower >= 0) {
            int amp = Math.max(e.haste, e.conduitPower);
            speed *= 1.0F + (amp + 1) * 0.2F;
        }
        if (e.miningFatigue >= 0) {
            speed *= switch (e.miningFatigue) {
                case 0 -> 0.3F;
                case 1 -> 0.09F;
                case 2 -> 0.0027F;
                default -> 8.1E-4F;
            };
        }
        speed *= (float) e.blockBreakSpeed;
        if (eyeInWater) speed *= (float) e.submergedMiningSpeed;
        if (!onGround) speed /= 5.0F;
        return speed / hardness / (correct ? 30 : 100);
    }

    /** The crosshair outline of this block is the whole cell, whatever its neighbours are. */
    public static boolean fullOutline(int stateId) {
        if (stateId < 0) return false;
        BlockState st = state(stateId);
        return !st.isAir() && Block.isShapeFullBlock(st.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
    }

    private static final java.util.concurrent.ConcurrentHashMap<Block, Integer> PLAIN_CUBES = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The state a client puts down when it places this item, when that is certain enough to collide with: a
     * block that is a full cube in every one of its states (stone, planks, logs on any axis...), so that
     * whichever state {@code getStateForPlacement} picks, the player stands on and walks into the same shape.
     * -1 for everything else (slabs, stairs, torches, buckets, items that are not blocks).
     */
    public static int plainCubePlaced(ItemInfo held) {
        if (held == null || held.empty() || !(held.stack().getItem() instanceof net.minecraft.world.item.BlockItem bi)) return -1;
        if (bi.getClass() != net.minecraft.world.item.BlockItem.class) return -1; // signs, beds, doors, scaffolding...
        return PLAIN_CUBES.computeIfAbsent(bi.getBlock(), b -> {
            for (BlockState st : b.getStateDefinition().getPossibleStates()) {
                if (st.isAir() || !Block.isShapeFullBlock(st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) return -1;
            }
            return Nms.stateId(b.defaultBlockState());
        });
    }

    /** BlockBehaviour.canBeReplaced without a context: air, fluids, grass, fire, a single snow layer... */
    public static boolean replaceable(int stateId) {
        return stateId >= 0 && state(stateId).canBeReplaced();
    }

    /** Shulker boxes: the outline follows the lid (block entity), which the replica does not animate. */
    public static boolean isShulkerBox(int stateId) {
        return stateId >= 0 && state(stateId).getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock;
    }

    /** Items whose plain use (no block clicked) changes a block on the client: buckets, lily pads, frogspawn. */
    public static boolean placesByPlainUse(ItemInfo info) {
        if (info == null || info.empty() || info.stack() == null) return false;
        net.minecraft.world.item.Item item = info.stack().getItem();
        return item instanceof net.minecraft.world.item.BucketItem || item instanceof net.minecraft.world.item.PlaceOnWaterBlockItem;
    }

    public static boolean isAir(int stateId) {
        return state(stateId).isAir();
    }

    public static String blockName(int stateId) {
        return BuiltInRegistries.BLOCK.getKey(state(stateId).getBlock()).getPath();
    }

    // ------------------------------------------------------------------------------------------
    // raycasts against the replica (outline shapes, exactly like the client's crosshair pick)
    // ------------------------------------------------------------------------------------------

    /**
     * Raycast against a replica view, ported from {@code BlockGetter#clip}/{@code traverseBlocks} so we
     * never implement a vanilla interface (server forks add abstract methods to {@code BlockGetter}).
     * Shapes come from vanilla's own block states. {@link #touchedUnloaded} is set when the ray crossed
     * a chunk the client does not have.
     */
    public static final class Ray {
        public boolean touchedUnloaded;
        /**
         * Scaffolding and light blocks have a full-cube outline only for a client holding that item. Set to
         * cast the ray as such a client; {@link #sawContextual} tells whether it made a difference at all.
         */
        public boolean holdingContext;
        public boolean sawContextual;
        private final BlockView view;
        private final boolean visual;

        public Ray(BlockView view, boolean visual) {
            this.view = view;
            this.visual = visual;
        }

        /** Returns the first hit, or null on a miss. */
        public BlockHitResult clip(double fx, double fy, double fz, double tx, double ty, double tz) {
            Vec3 from = new Vec3(fx, fy, fz), to = new Vec3(tx, ty, tz);
            if (from.equals(to)) return null;
            double toX = Mth.lerp(-1.0E-7, to.x, from.x);
            double toY = Mth.lerp(-1.0E-7, to.y, from.y);
            double toZ = Mth.lerp(-1.0E-7, to.z, from.z);
            double fromX = Mth.lerp(-1.0E-7, from.x, to.x);
            double fromY = Mth.lerp(-1.0E-7, from.y, to.y);
            double fromZ = Mth.lerp(-1.0E-7, from.z, to.z);
            int bx = Mth.floor(fromX), by = Mth.floor(fromY), bz = Mth.floor(fromZ);
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(bx, by, bz);
            BlockHitResult first = at(from, to, pos);
            if (first != null) return first;
            double dx = toX - fromX, dy = toY - fromY, dz = toZ - fromZ;
            int sx = Mth.sign(dx), sy = Mth.sign(dy), sz = Mth.sign(dz);
            double tdx = sx == 0 ? Double.MAX_VALUE : sx / dx;
            double tdy = sy == 0 ? Double.MAX_VALUE : sy / dy;
            double tdz = sz == 0 ? Double.MAX_VALUE : sz / dz;
            double tX = tdx * (sx > 0 ? 1.0 - Mth.frac(fromX) : Mth.frac(fromX));
            double tY = tdy * (sy > 0 ? 1.0 - Mth.frac(fromY) : Mth.frac(fromY));
            double tZ = tdz * (sz > 0 ? 1.0 - Mth.frac(fromZ) : Mth.frac(fromZ));
            int guard = 0;
            while ((tX <= 1.0 || tY <= 1.0 || tZ <= 1.0) && guard++ < 512) {
                if (tX < tY) {
                    if (tX < tZ) {
                        bx += sx;
                        tX += tdx;
                    } else {
                        bz += sz;
                        tZ += tdz;
                    }
                } else if (tY < tZ) {
                    by += sy;
                    tY += tdy;
                } else {
                    bz += sz;
                    tZ += tdz;
                }
                BlockHitResult r = at(from, to, pos.set(bx, by, bz));
                if (r != null) return r;
            }
            return null;
        }

        private BlockHitResult at(Vec3 from, Vec3 to, BlockPos pos) {
            int id = view.state(pos.getX(), pos.getY(), pos.getZ());
            if (id == BlockView.UNLOADED) {
                touchedUnloaded = true;
                return null;
            }
            BlockState state = state(id);
            if (state.isAir()) return null;
            BlockPos fixed = pos.immutable();
            VoxelShape shape = visual ? state.getVisualShape(EmptyBlockGetter.INSTANCE, fixed, CollisionContext.empty())
                    : state.getShape(EmptyBlockGetter.INSTANCE, fixed);
            if (!visual && (state.getBlock() instanceof net.minecraft.world.level.block.ScaffoldingBlock
                    || state.getBlock() instanceof net.minecraft.world.level.block.LightBlock)) {
                sawContextual = true;
                if (holdingContext) shape = net.minecraft.world.phys.shapes.Shapes.block();
            }
            BlockHitResult result = shape.clip(from, to, fixed);
            if (result != null && !visual) {
                BlockHitResult override = state.getInteractionShape(EmptyBlockGetter.INSTANCE, fixed).clip(from, to, fixed);
                if (override != null && override.getLocation().subtract(from).lengthSqr() < result.getLocation().subtract(from).lengthSqr()) {
                    return result.withDirection(override.getDirection());
                }
            }
            return result;
        }
    }

    /** Vanilla outline raycast (the client's crosshair pick); returns null on miss. */
    public static BlockHitResult clip(Ray ray, double fx, double fy, double fz, double tx, double ty, double tz) {
        return ray.clip(fx, fy, fz, tx, ty, tz);
    }

    /**
     * Generous line of sight from an eye to a point: blocked only by blocks with a visual shape (glass,
     * leaves and other see-through blocks do not block). The target block itself never blocks.
     */
    public static boolean visible(BlockView view, double fx, double fy, double fz,
                                  double tx, double ty, double tz, int bx, int by, int bz) {
        Ray ray = new Ray(view, true);
        BlockHitResult r = ray.clip(fx, fy, fz, tx, ty, tz);
        if (ray.touchedUnloaded || r == null) return true;
        BlockPos hp = r.getBlockPos();
        return hp.getX() == bx && hp.getY() == by && hp.getZ() == bz;
    }

    // ------------------------------------------------------------------------------------------
    // entity types
    // ------------------------------------------------------------------------------------------

    private static final Map<EntityType<?>, String> NAMES = new java.util.concurrent.ConcurrentHashMap<>(); // network threads

    public static String typeName(EntityType<?> type) {
        return NAMES.computeIfAbsent(type, t -> BuiltInRegistries.ENTITY_TYPE.getKey(t).getPath());
    }

    public static boolean isLiving(EntityType<?> type) {
        return DefaultAttributes.hasSupplier(type);
    }

    /** Entities whose hitbox other entities collide with (canBeCollidedWith). */
    public static boolean isCollidable(EntityType<?> type) {
        String n = typeName(type);
        return n.endsWith("boat") || n.endsWith("raft") || n.equals("shulker") || n.equals("happy_ghast");
    }

    /**
     * Room around the hitbox of an entity that is not where the server last said: a projectile that can be hit
     * back is picked a block around its box, and it, falling blocks and primed TNT are moved by the client
     * itself between the server's rare position updates.
     */
    public static float hitSlack(EntityType<?> type) {
        if (type.builtInRegistryHolder().is(net.minecraft.tags.EntityTypeTags.REDIRECTABLE_PROJECTILE)) return 4.0F;
        String n = typeName(type);
        return n.equals("shulker_bullet") || n.equals("falling_block") || n.equals("tnt") ? 4.0F : 0.0F;
    }

    public static float baseWidth(String type) {
        EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace(type));
        return t == null ? 0.6F : t.getWidth();
    }

    public static float baseHeight(String type) {
        EntityType<?> t = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace(type));
        return t == null ? 1.8F : t.getHeight();
    }

    public static List<String> describe(Map<String, Double> attrs) {
        List<String> out = new ArrayList<>();
        attrs.forEach((k, v) -> out.add(k + "=" + v));
        return out;
    }
}
