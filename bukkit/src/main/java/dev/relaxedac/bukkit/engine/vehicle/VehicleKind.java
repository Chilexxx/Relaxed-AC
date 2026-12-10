package dev.relaxedac.bukkit.engine.vehicle;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Every rideable entity type of vanilla 26.2, with the per-type constants that the client movement
 * code reads (dimensions, default attributes, water slow-down, rearing, the
 * {@code #can_float_while_ridden} tag).
 * <p>
 * Dimensions follow {@code EntityTypes} / {@code getDefaultDimensions} exactly, including the float
 * products used for babies ({@code EntityDimensions.scale}) and the default eye height
 * {@code height * 0.85F}.
 */
public enum VehicleKind {
    // ---- boats and rafts (AbstractBoat; all share identical physics) ----
    OAK_BOAT("oak_boat", Category.BOAT),
    SPRUCE_BOAT("spruce_boat", Category.BOAT),
    BIRCH_BOAT("birch_boat", Category.BOAT),
    JUNGLE_BOAT("jungle_boat", Category.BOAT),
    ACACIA_BOAT("acacia_boat", Category.BOAT),
    CHERRY_BOAT("cherry_boat", Category.BOAT),
    DARK_OAK_BOAT("dark_oak_boat", Category.BOAT),
    PALE_OAK_BOAT("pale_oak_boat", Category.BOAT),
    MANGROVE_BOAT("mangrove_boat", Category.BOAT),
    BAMBOO_RAFT("bamboo_raft", Category.BOAT),
    OAK_CHEST_BOAT("oak_chest_boat", Category.BOAT),
    SPRUCE_CHEST_BOAT("spruce_chest_boat", Category.BOAT),
    BIRCH_CHEST_BOAT("birch_chest_boat", Category.BOAT),
    JUNGLE_CHEST_BOAT("jungle_chest_boat", Category.BOAT),
    ACACIA_CHEST_BOAT("acacia_chest_boat", Category.BOAT),
    CHERRY_CHEST_BOAT("cherry_chest_boat", Category.BOAT),
    DARK_OAK_CHEST_BOAT("dark_oak_chest_boat", Category.BOAT),
    PALE_OAK_CHEST_BOAT("pale_oak_chest_boat", Category.BOAT),
    MANGROVE_CHEST_BOAT("mangrove_chest_boat", Category.BOAT),
    BAMBOO_CHEST_RAFT("bamboo_chest_raft", Category.BOAT),

    // ---- AbstractHorse family ----
    HORSE("horse", Category.HORSE),
    SKELETON_HORSE("skeleton_horse", Category.HORSE),
    ZOMBIE_HORSE("zombie_horse", Category.HORSE),
    DONKEY("donkey", Category.HORSE),
    MULE("mule", Category.HORSE),
    LLAMA("llama", Category.HORSE),
    TRADER_LLAMA("trader_llama", Category.HORSE),
    CAMEL("camel", Category.CAMEL),
    CAMEL_HUSK("camel_husk", Category.CAMEL),

    // ---- ItemSteerable ----
    PIG("pig", Category.PIG),
    STRIDER("strider", Category.STRIDER),

    // ---- flying / swimming mounts ----
    HAPPY_GHAST("happy_ghast", Category.HAPPY_GHAST),
    NAUTILUS("nautilus", Category.NAUTILUS),
    ZOMBIE_NAUTILUS("zombie_nautilus", Category.NAUTILUS),

    // ---- minecarts: server-authoritative (AbstractMinecart has no controlling passenger) ----
    MINECART("minecart", Category.MINECART),
    CHEST_MINECART("chest_minecart", Category.MINECART),
    FURNACE_MINECART("furnace_minecart", Category.MINECART),
    HOPPER_MINECART("hopper_minecart", Category.MINECART),
    TNT_MINECART("tnt_minecart", Category.MINECART),
    SPAWNER_MINECART("spawner_minecart", Category.MINECART),
    COMMAND_BLOCK_MINECART("command_block_minecart", Category.MINECART);

    /** Groups of kinds that share one movement implementation. */
    public enum Category {
        /** {@code AbstractBoat}: client simulates when its first passenger is the local player. */
        BOAT,
        /** {@code AbstractHorse} (horse, donkey, mule, skeleton/zombie horse, llama, trader llama). */
        HORSE,
        /** {@code Camel} / {@code CamelHusk}: AbstractHorse plus dash and sitting. */
        CAMEL,
        /** {@code Pig}: carrot-on-a-stick steering. */
        PIG,
        /** {@code Strider}: warped-fungus steering, walks on lava. */
        STRIDER,
        /** {@code HappyGhast}: harnessed flying mount. */
        HAPPY_GHAST,
        /** {@code AbstractNautilus}: saddled swimming mount with dash. */
        NAUTILUS,
        /** {@code AbstractMinecart}: never client-simulated. */
        MINECART
    }

    private static final Map<String, VehicleKind> BY_NAME = new HashMap<>();

    static {
        for (VehicleKind k : values()) BY_NAME.put(k.registryPath, k);
    }

    private final String registryPath;
    private final Category category;

    VehicleKind(String registryPath, Category category) {
        this.registryPath = registryPath;
        this.category = category;
    }

    /** Registry path without namespace, e.g. {@code "oak_boat"}. */
    public String registryPath() { return registryPath; }

    /** Full registry name, e.g. {@code "minecraft:oak_boat"}. */
    public String registryName() { return "minecraft:" + registryPath; }

    public Category category() { return category; }

    /**
     * Maps a registry name ({@code "minecraft:oak_boat"}, {@code "oak_boat"}, case-insensitive) to its
     * kind, or null when the entity type is not a rideable vehicle.
     */
    public static VehicleKind fromRegistryName(String name) {
        if (name == null) return null;
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith("minecraft:")) n = n.substring("minecraft:".length());
        return BY_NAME.get(n);
    }

    public boolean isBoat() { return category == Category.BOAT; }

    public boolean isLiving() { return category != Category.BOAT && category != Category.MINECART; }

    /** True when the client can ever be authoritative for this type (everything except minecarts). */
    public boolean canBeClientAuthoritative() { return category != Category.MINECART; }

    /**
     * Whether the local player's client simulates this vehicle, i.e. vanilla
     * {@code getControllingPassenger() == localPlayer} (and {@code isAlive()} for the travelRidden path):
     * <ul>
     * <li>boats: the player is the first passenger;</li>
     * <li>AbstractHorse family / camel: saddled and the player is the first passenger;</li>
     * <li>pig / strider: saddled, player first, holding carrot / warped fungus on a stick (either hand);</li>
     * <li>happy ghast: wearing a harness (body armor), not on still-timeout, player first;</li>
     * <li>nautilus: saddled, player first;</li>
     * <li>minecarts: never (server-authoritative; the server only reads the player's move intent).</li>
     * </ul>
     */
    public boolean isClientAuthoritative(VehicleEnv env) {
        if (!env.playerIsFirstPassenger) return false;
        return switch (category) {
            case BOAT -> true;
            case HORSE, CAMEL, NAUTILUS -> env.saddled;
            case PIG, STRIDER -> env.saddled && env.holdingSteerItem;
            case HAPPY_GHAST -> env.harnessed && !env.staysStill;
            case MINECART -> false;
        };
    }

    /** {@code AbstractHorse.canPerformRearing}: false for llamas and camels. */
    public boolean canPerformRearing() {
        return category == Category.HORSE && this != LLAMA && this != TRADER_LLAMA;
    }

    /** Membership in {@code #minecraft:can_float_while_ridden}. */
    public boolean floatsWhileRidden() {
        return this == HORSE || this == ZOMBIE_HORSE || this == MULE || this == DONKEY || this == CAMEL || this == CAMEL_HUSK;
    }

    /** {@code LivingEntity.getWaterSlowDown}. */
    public float waterSlowDown() {
        return this == SKELETON_HORSE ? 0.96F : 0.8F;
    }

    /** Implements {@code PlayerRideableJumping}. */
    public boolean isRideableJumping() {
        return category == Category.HORSE || category == Category.CAMEL || category == Category.NAUTILUS;
    }

    // ------------------------------------------------------------------------------------------
    // default attribute values (DefaultAttributes); the server should pass the entity's real values
    // ------------------------------------------------------------------------------------------

    public double defaultMovementSpeed() {
        return switch (this) {
            case HORSE, ZOMBIE_HORSE -> 0.225F;
            case SKELETON_HORSE -> 0.2F;
            case DONKEY, MULE, LLAMA, TRADER_LLAMA -> 0.175F;
            case CAMEL, CAMEL_HUSK -> 0.09F;
            case PIG -> 0.25;
            case STRIDER -> 0.175F;
            case HAPPY_GHAST -> 0.05;
            case NAUTILUS -> 1.0;
            case ZOMBIE_NAUTILUS -> 1.1F;
            default -> 0.7;
        };
    }

    public double defaultJumpStrength() {
        return switch (this) {
            case HORSE, ZOMBIE_HORSE, SKELETON_HORSE -> 0.7;
            case DONKEY, MULE, LLAMA, TRADER_LLAMA -> 0.5;
            case CAMEL, CAMEL_HUSK -> 0.42F;
            default -> 0.42F;
        };
    }

    public double defaultStepHeight() {
        return switch (category) {
            case HORSE -> 1.0;
            case CAMEL -> 1.5;
            default -> 0.6;
        };
    }

    public double defaultFlyingSpeed() {
        return this == HAPPY_GHAST ? 0.05 : 0.4;
    }

    // ------------------------------------------------------------------------------------------
    // dimensions
    // ------------------------------------------------------------------------------------------

    /**
     * {@code getDimensions(pose)} as {width, height, eyeHeight}: the default (adult or baby)
     * dimensions scaled by the sanitized SCALE attribute (living vehicles only). {@code sitting} is
     * the camel SITTING pose.
     */
    public float[] dimensions(VehicleEnv env, boolean sitting) {
        float w, h, e;
        switch (this) {
            case HORSE, SKELETON_HORSE, ZOMBIE_HORSE -> {
                w = 1.3964844F; h = 1.6F; e = 1.52F;
                if (env.baby) { w *= 0.7F; h *= 0.7F; e *= 0.7F; }
            }
            case MULE -> {
                w = 1.3964844F; h = 1.6F; e = 1.52F;
                if (env.baby) { w *= 0.5F; h *= 0.5F; e *= 0.5F; }
            }
            case DONKEY -> {
                w = 1.3964844F; h = 1.5F; e = 1.425F;
                if (env.baby) { w *= 0.5F; h *= 0.5F; e *= 0.5F; }
            }
            case LLAMA, TRADER_LLAMA -> {
                w = 0.9F; h = 1.87F; e = 1.7765F;
                if (env.baby) { w *= 0.5F; h *= 0.5F; e *= 0.5F; }
            }
            case CAMEL, CAMEL_HUSK -> {
                if (sitting) {
                    if (env.baby) { w = 0.95F; h = 0.425F; e = 0.41F; }
                    else { w = 1.7F; h = 2.375F - 1.43F; e = 0.845F; }
                } else if (env.baby) {
                    w = 0.95F; h = 1.4F; e = 1.38F;
                } else {
                    w = 1.7F; h = 2.375F; e = 2.275F;
                }
            }
            case PIG -> {
                if (env.baby) { w = 0.45F; h = 0.45F; e = 0.40625F; }
                else { w = 0.9F; h = 0.9F; e = 0.9F * 0.85F; }
            }
            case STRIDER -> {
                if (env.baby) { w = 0.45F; h = 0.85F; e = 0.4375F; }
                else { w = 0.9F; h = 1.7F; e = 1.7F * 0.85F; }
            }
            case HAPPY_GHAST -> {
                if (env.baby) { w = 4.0F * 0.2375F; h = 4.0F * 0.2375F; e = 0.46875F; }
                else { w = 4.0F; h = 4.0F; e = 2.6F; }
            }
            case NAUTILUS, ZOMBIE_NAUTILUS -> {
                w = 0.875F; h = 0.95F; e = 0.2751F;
                if (env.baby) { w *= 0.5F; h *= 0.5F; e *= 0.5F; }
            }
            default -> {
                if (category == Category.BOAT) return new float[]{1.375F, 0.5625F, 0.5625F};
                return new float[]{0.98F, 0.7F, 0.7F * 0.85F}; // minecarts
            }
        }
        float s = (float) env.scale;
        if (this == HAPPY_GHAST) s = Math.min(s, 1.0F); // HappyGhast.sanitizeScale
        if (s != 1.0F) {
            w *= s;
            h *= s;
            e *= s;
        }
        return new float[]{w, h, e};
    }
}
