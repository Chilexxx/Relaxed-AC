package dev.relaxedac.common.cortex;

import java.util.Locale;
import java.util.Set;

/**
 * Coarse block classes used by the x-ray test. The platform maps every block state to one of these
 * codes once (see {@link #fromKey}) and answers {@link BlockProbe} queries with them.
 *
 * <p>A code is a base class (bits 0-6) optionally OR-ed with {@link #EXPOSED} (bit 7). EXPOSED is only
 * meaningful on ore-like classes and means "at least one face touches AIR, CAVE_AIR or FLUID" — the ore
 * is visible without digging. {@link #describeFaces} and {@link XrayTrialPlan#fill} compute it for you.
 */
public final class BlockClass {
    /** Chunk not loaded / outside the world / not owned by this region thread. Never guessed. */
    public static final int UNKNOWN = 0;
    public static final int AIR = 1;
    public static final int CAVE_AIR = 2;
    /** Water, lava, bubble columns. */
    public static final int FLUID = 3;
    /** Natural filler a player digs through blind: stone, deepslate, tuff, netherrack, dirt, gravel, … */
    public static final int STONE = 4;
    /** Any other solid block (player-built, bedrock, wood, obsidian, …). */
    public static final int OTHER = 5;

    public static final int COAL = 10;
    public static final int COPPER = 11;
    public static final int IRON = 12;
    public static final int GOLD = 13;
    public static final int REDSTONE = 14;
    public static final int LAPIS = 15;
    public static final int EMERALD = 16;
    public static final int DIAMOND = 17;
    public static final int ANCIENT_DEBRIS = 18;
    public static final int NETHER_GOLD = 19;
    public static final int NETHER_QUARTZ = 20;
    /** Chests, barrels, shulker boxes (weight 0 by default: base finding is a different problem). */
    public static final int CONTAINER = 30;
    /** Spawners / trial spawners (weight 0 by default: players can hear mobs through walls). */
    public static final int SPAWNER = 31;

    public static final int EXPOSED = 0x80;
    public static final int CLASS_MASK = 0x7F;

    /** Face order used everywhere: -X, +X, -Y, +Y, -Z, +Z. */
    public static final int[] DX = {-1, 1, 0, 0, 0, 0};
    public static final int[] DY = {0, 0, -1, 1, 0, 0};
    public static final int[] DZ = {0, 0, 0, 0, -1, 1};

    private static final Set<String> NATURAL = Set.of(
            "stone", "deepslate", "tuff", "granite", "diorite", "andesite", "calcite", "dirt", "coarse_dirt",
            "rooted_dirt", "gravel", "clay", "sand", "red_sand", "sandstone", "red_sandstone", "terracotta",
            "netherrack", "basalt", "smooth_basalt", "blackstone", "soul_sand", "soul_soil", "magma_block",
            "end_stone", "dripstone_block", "moss_block", "mud", "snow_block", "packed_ice", "crimson_nylium",
            "warped_nylium", "infested_stone", "infested_deepslate", "grass_block", "podzol", "mycelium",
            "powder_snow");

    private BlockClass() {
    }

    public static int base(int code) {
        return code & CLASS_MASK;
    }

    public static boolean isExposed(int code) {
        return (code & EXPOSED) != 0;
    }

    /** True for ores and the other "treasure" classes (containers, spawners). */
    public static boolean isOre(int code) {
        int c = code & CLASS_MASK;
        return (c >= COAL && c <= NETHER_QUARTZ) || c == CONTAINER || c == SPAWNER;
    }

    public static boolean isOpen(int code) {
        int c = code & CLASS_MASK;
        return c == AIR || c == CAVE_AIR || c == FLUID;
    }

    public static String name(int code) {
        return switch (code & CLASS_MASK) {
            case UNKNOWN -> "unknown";
            case AIR -> "air";
            case CAVE_AIR -> "cave_air";
            case FLUID -> "fluid";
            case STONE -> "stone";
            case OTHER -> "other";
            case COAL -> "coal";
            case COPPER -> "copper";
            case IRON -> "iron";
            case GOLD -> "gold";
            case REDSTONE -> "redstone";
            case LAPIS -> "lapis";
            case EMERALD -> "emerald";
            case DIAMOND -> "diamond";
            case ANCIENT_DEBRIS -> "debris";
            case NETHER_GOLD -> "nether_gold";
            case NETHER_QUARTZ -> "quartz";
            case CONTAINER -> "container";
            case SPAWNER -> "spawner";
            default -> "class" + (code & CLASS_MASK);
        };
    }

    /**
     * Maps a namespaced block key ({@code minecraft:deepslate_diamond_ore}) to a class. Call once per
     * block type at startup and cache the result in an array; do not call per block lookup.
     */
    public static int fromKey(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        int colon = k.indexOf(':');
        if (colon >= 0) k = k.substring(colon + 1);
        if (k.equals("air") || k.equals("void_air")) return AIR;
        if (k.equals("cave_air")) return CAVE_AIR;
        if (k.equals("water") || k.equals("lava") || k.equals("bubble_column")) return FLUID;
        if (k.equals("nether_gold_ore")) return NETHER_GOLD;
        if (k.equals("nether_quartz_ore")) return NETHER_QUARTZ;
        if (k.equals("ancient_debris")) return ANCIENT_DEBRIS;
        if (k.endsWith("coal_ore")) return COAL;
        if (k.endsWith("copper_ore") || k.equals("raw_copper_block")) return COPPER;
        if (k.endsWith("iron_ore") || k.equals("raw_iron_block")) return IRON;
        if (k.endsWith("gold_ore") || k.equals("raw_gold_block")) return GOLD;
        if (k.endsWith("redstone_ore")) return REDSTONE;
        if (k.endsWith("lapis_ore")) return LAPIS;
        if (k.endsWith("emerald_ore")) return EMERALD;
        if (k.endsWith("diamond_ore")) return DIAMOND;
        if (k.equals("spawner") || k.equals("trial_spawner")) return SPAWNER;
        if (k.equals("chest") || k.equals("trapped_chest") || k.equals("barrel") || k.endsWith("shulker_box")) {
            return CONTAINER;
        }
        if (NATURAL.contains(k) || k.endsWith("_terracotta")) return STONE;
        return OTHER;
    }

    /**
     * Class of a block plus the {@link #EXPOSED} flag for ore-like blocks (6 extra probes, only for ores).
     */
    public static int classifyWithExposure(BlockProbe probe, int x, int y, int z) {
        int code = probe.classify(x, y, z) & CLASS_MASK;
        if (isOre(code)) {
            for (int f = 0; f < 6; f++) {
                if (isOpen(probe.classify(x + DX[f], y + DY[f], z + DZ[f]))) {
                    code |= EXPOSED;
                    break;
                }
            }
        }
        return code;
    }

    /**
     * The six face neighbours of a block that is about to be broken, in {@link #DX} order, as needed by
     * {@link BlockBreak#faces()}. Call it on the thread that owns the block, <b>before</b> the block is
     * removed. Ore neighbours get {@link #EXPOSED} if they already touched air/fluid through any face
     * other than the block being broken (i.e. the player could already see them).
     */
    public static int[] describeFaces(BlockProbe probe, int x, int y, int z) {
        int[] out = new int[6];
        for (int f = 0; f < 6; f++) {
            int nx = x + DX[f], ny = y + DY[f], nz = z + DZ[f];
            int code = probe.classify(nx, ny, nz) & CLASS_MASK;
            if (isOre(code)) {
                for (int g = 0; g < 6; g++) {
                    int ox = nx + DX[g], oy = ny + DY[g], oz = nz + DZ[g];
                    if (ox == x && oy == y && oz == z) continue;
                    if (isOpen(probe.classify(ox, oy, oz))) {
                        code |= EXPOSED;
                        break;
                    }
                }
            }
            out[f] = code;
        }
        return out;
    }
}
