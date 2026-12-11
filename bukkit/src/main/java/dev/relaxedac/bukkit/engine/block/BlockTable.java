package dev.relaxedac.bukkit.engine.block;

/**
 * Immutable per-block-state property table, indexed by the global block state id that the
 * protocol uses. Built once from vanilla's own registry ({@link dev.relaxedac.bukkit.nms.BlockTableBuilder})
 * so collision shapes, friction, speed/jump factors and fluid data match the server exactly.
 * Thread-safe after construction; read from every Netty thread.
 */
public final class BlockTable {
    public static final int F_AIR = 1;
    public static final int F_CLIMBABLE = 1 << 1;
    public static final int F_SCAFFOLDING = 1 << 2;
    public static final int F_POWDER_SNOW = 1 << 3;
    public static final int F_COBWEB = 1 << 4;
    public static final int F_BERRY_BUSH = 1 << 5;
    public static final int F_HONEY = 1 << 6;
    public static final int F_BUBBLE_COLUMN = 1 << 7;
    public static final int F_BUBBLE_DRAG_DOWN = 1 << 8;
    public static final int F_TRAPDOOR = 1 << 9;
    public static final int F_TRAPDOOR_OPEN = 1 << 10;
    public static final int F_LADDER = 1 << 11;
    public static final int F_FENCE = 1 << 12;
    public static final int F_WALL_OR_GATE = 1 << 13;
    public static final int F_SUPPRESSES_BOUNCE = 1 << 14;
    public static final int F_CAN_GLIDE_THROUGH = 1 << 15;
    public static final int F_WATER = 1 << 16;
    public static final int F_LAVA = 1 << 17;
    public static final int F_FLUID_SOURCE = 1 << 18;
    public static final int F_FLUID_FALLING = 1 << 19;
    /** Collision depends on a block entity (shulker box lid, moving piston): treat as uncertain. */
    public static final int F_UNCERTAIN_SHAPE = 1 << 20;
    public static final int F_SLIME = 1 << 21;
    public static final int F_WATER_BLOCK = 1 << 22;
    public static final int F_LIQUID_BLOCK = 1 << 23;
    public static final int F_SCAFFOLDING_BOTTOM = 1 << 24;
    public static final int F_SCAFFOLDING_DISTANCE = 1 << 25;
    public static final int F_MAGMA = 1 << 26;
    public static final int F_SOUL_SAND = 1 << 27;
    /** Shape varies per position (bamboo, pointed dripstone, …): vanilla offsets it by position hash. */
    public static final int F_OFFSET_SHAPE = 1 << 28;
    public static final int F_ICE = 1 << 29;
    public static final int F_REPLACEABLE = 1 << 30;

    // secondary flags
    public static final int G_BLOCKS_MOTION = 1;
    public static final int G_FULL_COLLISION = 1 << 1;
    public static final int G_SUFFOCATING = 1 << 2;
    /** Potent sulfur erupting or flowing continuously: a geyser that launches entities above it. */
    public static final int G_GEYSER = 1 << 3;

    private static final double[] EMPTY = new double[0];
    /** Full cube boxes. */
    public static final double[] FULL = {0, 0, 0, 1, 1, 1};

    public final int size;
    private final int[] flags;
    private final float[] friction;
    private final float[] speedFactor;
    private final float[] jumpFactor;
    private final float[] bounce;
    private final byte[] fluidAmount;
    private final float[] fluidOwnHeight;
    private final byte[] facing;
    private final double[][] boxes;
    private final double[][] yCoords;
    private final String[] names;
    private final int airId;
    private final int waterSourceId;
    private final byte[] offsetType;
    private final float[] offsetMaxH;
    private final float[] offsetMaxV;
    private int[] flags2;
    private byte[] sturdyFaces;

    public BlockTable(int size, int[] flags, float[] friction, float[] speedFactor, float[] jumpFactor, float[] bounce,
                      byte[] fluidAmount, float[] fluidOwnHeight, byte[] facing, double[][] boxes, double[][] yCoords,
                      String[] names, int airId, int waterSourceId, byte[] offsetType, float[] offsetMaxH, float[] offsetMaxV) {
        this.size = size;
        this.flags = flags;
        this.friction = friction;
        this.speedFactor = speedFactor;
        this.jumpFactor = jumpFactor;
        this.bounce = bounce;
        this.fluidAmount = fluidAmount;
        this.fluidOwnHeight = fluidOwnHeight;
        this.facing = facing;
        this.boxes = boxes;
        this.yCoords = yCoords;
        this.names = names;
        this.airId = airId;
        this.waterSourceId = waterSourceId;
        this.offsetType = offsetType;
        this.offsetMaxH = offsetMaxH;
        this.offsetMaxV = offsetMaxV;
    }

    /**
     * Vanilla position-dependent shape offset (bamboo, pointed dripstone…), bit-exact port of
     * {@code BlockBehaviour.Properties.offsetType}. Returns {x, y, z} or null when the state has none.
     */
    public double[] offset(int id, int x, int z) {
        if (!valid(id) || offsetType[id] == 0) return null;
        // Mth.getSeed(x, 0, z): note "x * 3129871" is an int multiplication (overflows) in vanilla.
        long seed = (long) (x * 3129871) ^ (long) z * 116129781L;
        seed = seed * seed * 42317861L + seed * 11L;
        seed >>= 16;
        float maxH = offsetMaxH[id];
        double ox = clampD(((float) (seed & 15L) / 15.0F - 0.5) * 0.5, -maxH, maxH);
        double oz = clampD(((float) (seed >> 8 & 15L) / 15.0F - 0.5) * 0.5, -maxH, maxH);
        double oy = offsetType[id] == 2 ? ((float) (seed >> 4 & 15L) / 15.0F - 1.0) * offsetMaxV[id] : 0.0;
        return new double[]{ox, oy, oz};
    }

    /** Secondary data, set once by the builder before publication. */
    public void setSecondary(int[] flags2, byte[] sturdyFaces) {
        this.flags2 = flags2;
        this.sturdyFaces = sturdyFaces;
    }

    public boolean has2(int id, int flag) { return valid(id) && (flags2[id] & flag) != 0; }

    /** Whether the face in the given vanilla Direction ordinal (D,U,N,S,W,E) is sturdy. */
    public boolean sturdy(int id, int dirOrdinal) { return valid(id) && (sturdyFaces[id] & (1 << dirOrdinal)) != 0; }

    private static double clampD(double v, double lo, double hi) { return v < lo ? lo : Math.min(v, hi); }

    private boolean valid(int id) { return id >= 0 && id < size; }

    public int flags(int id) { return valid(id) ? flags[id] : 0; }
    public boolean has(int id, int flag) { return (flags(id) & flag) != 0; }
    public float friction(int id) { return valid(id) ? friction[id] : 0.6F; }
    public float speedFactor(int id) { return valid(id) ? speedFactor[id] : 1.0F; }
    public float jumpFactor(int id) { return valid(id) ? jumpFactor[id] : 1.0F; }
    public float bounce(int id) { return valid(id) ? bounce[id] : 0.0F; }
    public int fluidAmount(int id) { return valid(id) ? fluidAmount[id] : 0; }
    public float fluidOwnHeight(int id) { return valid(id) ? fluidOwnHeight[id] : 0; }
    public int facing(int id) { return valid(id) ? facing[id] : -1; }
    public String name(int id) { return valid(id) ? names[id] : "unknown#" + id; }
    public int airId() { return airId; }
    public int waterSourceId() { return waterSourceId; }

    /** Static collision boxes (block-relative, 6 doubles per box). Empty array = no collision. */
    public double[] boxes(int id) { return valid(id) ? boxes[id] : FULL; }

    /** VoxelShape Y grid coordinates, used by the vanilla step-up candidate search. */
    public double[] yCoords(int id) { return valid(id) ? yCoords[id] : EMPTY; }

    private double[][] xCoords, zCoords;

    /** The grid lines of each shape along x and z, for the shapes where a box spans more than one cell that way. */
    public void setSideCoords(double[][] x, double[][] z) {
        this.xCoords = x;
        this.zCoords = z;
    }

    /** Null when no box of the shape spans more than one grid cell along x. */
    public double[] xCoords(int id) { return xCoords != null && valid(id) ? xCoords[id] : null; }

    public double[] zCoords(int id) { return zCoords != null && valid(id) ? zCoords[id] : null; }

    public boolean isFluid(int id) { return (flags(id) & (F_WATER | F_LAVA)) != 0; }

    public static double[] empty() { return EMPTY; }
}
