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
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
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
    private static final Field MOVE_ENTITY_ID;
    public static final Identifier SPRINT_MODIFIER = Identifier.withDefaultNamespace("sprinting");

    static {
        SHARED_FLAGS_ID = accessorId(Entity.class, "DATA_SHARED_FLAGS_ID");
        POSE_ID = accessorId(Entity.class, "DATA_POSE");
        LIVING_FLAGS_ID = accessorId(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
        HEALTH_ID = accessorId(LivingEntity.class, "DATA_HEALTH_ID");
        FIREWORK_ATTACHED_ID = accessorId(FireworkRocketEntity.class, "DATA_ATTACHED_TO_TARGET");
        BABY_ID = accessorId(net.minecraft.world.entity.AgeableMob.class, "DATA_BABY_ID");
        NO_GRAVITY_ID = accessorId(Entity.class, "DATA_NO_GRAVITY");
        try {
            MOVE_ENTITY_ID = ClientboundMoveEntityPacket.class.getDeclaredField("entityId");
            MOVE_ENTITY_ID.setAccessible(true);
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
        e.worldMinY = sp.level().getMinY();
        e.fastLava = sp.level().dimension().identifier().getPath().equals("the_nether");
    }

    // ------------------------------------------------------------------------------------------
    // equipment snapshot (taken on the entity's thread, read on Netty)
    // ------------------------------------------------------------------------------------------

    /** Item properties that matter to checks, per hotbar slot (0-8) and offhand (9). */
    public record ItemInfo(boolean empty, String id, float useSpeed, boolean useCanSprint, float riptide,
                           Tool tool, AttackRange attackRange, boolean food, boolean usable, boolean piercing, ItemStack stack) {
        public static final ItemInfo EMPTY = new ItemInfo(true, "minecraft:air", 0.2F, false, 0, null, null, false, false, false, ItemStack.EMPTY);
    }

    public record Snapshot(ItemInfo[] hand, boolean canGlide, boolean leatherBoots, int food, long time) {
        public static final Snapshot EMPTY = new Snapshot(new ItemInfo[0], false, false, 20, 0L);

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
        return new Snapshot(hand, glide, leather, sp.getFoodData().getFoodLevel(), System.nanoTime());
    }

    private static ItemInfo info(ServerPlayer sp, ItemStack s) {
        if (s == null || s.isEmpty()) return ItemInfo.EMPTY;
        UseEffects ue = s.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT);
        float riptide = 0;
        try {
            riptide = EnchantmentHelper.getTridentSpinAttackStrength(s, sp);
        } catch (Throwable ignored) {
        }
        boolean usable = s.getUseDuration(sp) > 0;
        return new ItemInfo(false, BuiltInRegistries.ITEM.getKey(s.getItem()).toString(), ue.speedMultiplier(), ue.canSprint(),
                riptide, s.get(DataComponents.TOOL), s.get(DataComponents.ATTACK_RANGE), s.has(DataComponents.FOOD), usable,
                s.has(DataComponents.PIERCING_WEAPON), s);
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

    public static boolean isAir(int stateId) {
        return state(stateId).isAir();
    }

    public static String blockName(int stateId) {
        return BuiltInRegistries.BLOCK.getKey(state(stateId).getBlock()).getPath();
    }

    // ------------------------------------------------------------------------------------------
    // raycasts against the replica (outline shapes, exactly like the client's crosshair pick)
    // ------------------------------------------------------------------------------------------

    /** A {@link BlockGetter} view of the replica so vanilla's own clip code can run on it. */
    public static final class ReplicaGetter implements BlockGetter {
        private final BlockView view;
        private final int minY, height;
        public boolean touchedUnloaded;

        public ReplicaGetter(BlockView view, int minY, int height) {
            this.view = view;
            this.minY = minY;
            this.height = height;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) { return null; }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            int s = view.state(pos.getX(), pos.getY(), pos.getZ());
            if (s == BlockView.UNLOADED) {
                touchedUnloaded = true;
                return Blocks.AIR.defaultBlockState();
            }
            return state(s);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }

        @Override
        public int getHeight() { return height; }

        @Override
        public int getMinY() { return minY; }
    }

    /** Vanilla outline raycast; returns null on miss. */
    public static BlockHitResult clip(BlockGetter level, double fx, double fy, double fz, double tx, double ty, double tz) {
        BlockHitResult r = level.clip(new ClipContext(new Vec3(fx, fy, fz), new Vec3(tx, ty, tz), ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, CollisionContext.empty()));
        return r.getType() == HitResult.Type.MISS ? null : r;
    }

    /**
     * Generous line of sight from an eye to a point: blocked only by blocks with a visual shape (glass,
     * leaves and other see-through blocks do not block). The target block itself never blocks.
     */
    public static boolean visible(BlockView view, int minY, int maxY, double fx, double fy, double fz,
                                  double tx, double ty, double tz, int bx, int by, int bz) {
        ReplicaGetter g = new ReplicaGetter(view, minY, maxY - minY);
        BlockHitResult r = g.clip(new ClipContext(new Vec3(fx, fy, fz), new Vec3(tx, ty, tz), ClipContext.Block.VISUAL,
                ClipContext.Fluid.NONE, CollisionContext.empty()));
        if (g.touchedUnloaded) return true;
        if (r.getType() == HitResult.Type.MISS) return true;
        BlockPos hp = r.getBlockPos();
        return hp.getX() == bx && hp.getY() == by && hp.getZ() == bz;
    }

    // ------------------------------------------------------------------------------------------
    // entity types
    // ------------------------------------------------------------------------------------------

    private static final Map<EntityType<?>, String> NAMES = new HashMap<>();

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
