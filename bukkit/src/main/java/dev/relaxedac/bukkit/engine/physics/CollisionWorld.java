package dev.relaxedac.bukkit.engine.physics;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.world.BlockView;

import java.util.ArrayList;
import java.util.List;

/**
 * Collision queries against a {@link BlockView}, reproducing vanilla {@code BlockCollisions} and the
 * entity collision context rules (scaffolding, powder snow, offset shapes). One instance per
 * simulation call; not thread-safe.
 */
public final class CollisionWorld {
    /** Scaffolding "stable" shape: top slab 14..16 plus four 2x2 legs. */
    private static final double[] SCAFFOLD_STABLE = {
            0, 0.875, 0, 1, 1, 1,
            0, 0, 0, 0.125, 0.875, 0.125,
            0.875, 0, 0, 1, 0.875, 0.125,
            0, 0, 0.875, 0.125, 0.875, 1,
            0.875, 0, 0.875, 1, 0.875, 1};
    private static final double[] SCAFFOLD_STABLE_Y = {0, 0.875, 1};
    private static final double[] SCAFFOLD_STABLE_XZ = {0, 0.125, 0.875, 1};
    private static final double[] SCAFFOLD_UNSTABLE_BOTTOM = {0, 0, 0, 1, 0.125, 1};
    private static final double[] SCAFFOLD_UNSTABLE_Y = {0, 0.125};
    private static final double[] POWDER_FALLING = {0, 0, 0, 1, 0.9F, 1};
    private static final double[] POWDER_FALLING_Y = {0, 0.9F};
    private static final double[] FULL_Y = {0, 1};
    /** Strider {@code getLiquidCollisionShape()}: {@code Block.column(16, 0, 8)}. */
    private static final double[] LIQUID_STABLE = {0, 0, 0, 1, 0.5, 1};
    private static final double[] LIQUID_STABLE_Y = {0, 0.5};

    private final BlockView view;
    private final BlockTable table;
    private List<Box> entityBoxes;

    // collision context (EntityCollisionContext)
    private double entityBottom;
    private boolean descending;
    private boolean canWalkOnPowderSnow;
    private double fallDistance;
    /** {@code LivingEntity.canStandOnFluid(lava)} (striders). Off by default: players never stand on fluids. */
    private boolean standOnLava;

    /** Set when the query touched an unloaded chunk or a block with an uncertain shape. */
    public boolean touchedUncertain;
    public boolean touchedUnloaded;

    public CollisionWorld(BlockView view, BlockTable table, List<Box> entityBoxes) {
        this.view = view;
        this.table = table;
        this.entityBoxes = entityBoxes == null ? List.of() : entityBoxes;
    }

    public BlockView view() { return view; }

    /** Replaces the entity collision boxes (boats, shulkers, happy ghasts) used by this world. */
    public CollisionWorld withEntities(List<Box> boxes) {
        this.entityBoxes = boxes == null ? List.of() : boxes;
        return this;
    }
    public BlockTable table() { return table; }

    public CollisionWorld context(double entityBottom, boolean descending, boolean canWalkOnPowderSnow, double fallDistance) {
        this.entityBottom = entityBottom;
        this.descending = descending;
        this.canWalkOnPowderSnow = canWalkOnPowderSnow;
        this.fallDistance = fallDistance;
        return this;
    }

    /**
     * Enables the {@code LiquidBlock.getCollisionShape} branch for entities that can stand on lava
     * (striders): a lava source block collides as its lower half when the entity is above it and no
     * lava is directly above. Defaults to false; the player simulator never enables it.
     */
    public CollisionWorld standOnLava(boolean standOnLava) {
        this.standOnLava = standOnLava;
        return this;
    }

    public int state(int x, int y, int z) {
        int s = view.state(x, y, z);
        if (s == BlockView.UNLOADED) {
            touchedUnloaded = true;
            return table.airId();
        }
        return s;
    }

    private boolean isAbove(double shapeMaxY, int blockY) {
        return entityBottom > blockY + shapeMaxY - 1.0E-5F;
    }

    /** Context-aware collision boxes of the block at (x,y,z), block-relative. */
    public double[] shapeAt(int state, int x, int y, int z) {
        int f = table.flags(state);
        if ((f & BlockTable.F_SCAFFOLDING) != 0) {
            if (isAbove(1.0, y) && !descending) return SCAFFOLD_STABLE;
            if ((f & BlockTable.F_SCAFFOLDING_DISTANCE) != 0 && (f & BlockTable.F_SCAFFOLDING_BOTTOM) != 0 && isAbove(0.0, y)) {
                return SCAFFOLD_UNSTABLE_BOTTOM;
            }
            return BlockTable.empty();
        }
        if ((f & BlockTable.F_POWDER_SNOW) != 0) {
            if (fallDistance > 2.5) return POWDER_FALLING;
            if (canWalkOnPowderSnow && isAbove(1.0, y) && !descending) return BlockTable.FULL;
            return BlockTable.empty();
        }
        if (standOnLava) {
            int lavaSource = BlockTable.F_LIQUID_BLOCK | BlockTable.F_LAVA | BlockTable.F_FLUID_SOURCE;
            if ((f & lavaSource) == lavaSource && isAbove(0.5, y) && !table.has(state(x, y + 1, z), BlockTable.F_LAVA)) {
                return LIQUID_STABLE;
            }
        }
        if ((f & BlockTable.F_UNCERTAIN_SHAPE) != 0) touchedUncertain = true;
        double[] boxes = table.boxes(state);
        if ((f & BlockTable.F_OFFSET_SHAPE) != 0 && boxes.length > 0) {
            double[] off = table.offset(state, x, z);
            if (off != null) {
                double[] moved = boxes.clone();
                for (int i = 0; i < moved.length; i += 6) {
                    moved[i] += off[0]; moved[i + 1] += off[1]; moved[i + 2] += off[2];
                    moved[i + 3] += off[0]; moved[i + 4] += off[1]; moved[i + 5] += off[2];
                }
                return moved;
            }
        }
        return boxes;
    }

    private double[] yCoordsAt(int state, double[] shape) {
        if (shape == SCAFFOLD_STABLE) return SCAFFOLD_STABLE_Y;
        if (shape == SCAFFOLD_UNSTABLE_BOTTOM) return SCAFFOLD_UNSTABLE_Y;
        if (shape == POWDER_FALLING) return POWDER_FALLING_Y;
        if (shape == LIQUID_STABLE) return LIQUID_STABLE_Y;
        if (shape == BlockTable.FULL && table.has(state, BlockTable.F_POWDER_SNOW)) return FULL_Y;
        return table.yCoords(state);
    }

    /**
     * One collider = one block shape (or entity box) in world space, plus the lines of its vertical grid, and
     * of its grid along x and z when one of its boxes spans more than one cell that way (else null).
     */
    public record Collider(double[] boxes, double[] yCoords, double[] xCoords, double[] zCoords) {
    }

    private double[] sideCoords(int state, double[] shape, boolean x, int at) {
        double[] rel;
        if (shape == SCAFFOLD_STABLE) rel = SCAFFOLD_STABLE_XZ;
        else if (shape != table.boxes(state)) return null; // a context or offset shape: single cells
        else rel = x ? table.xCoords(state) : table.zCoords(state);
        if (rel == null) return null;
        double[] world = new double[rel.length];
        for (int k = 0; k < rel.length; k++) world[k] = rel[k] + at;
        return world;
    }

    /**
     * Vanilla {@code collectCollidersIgnoringWorldBorder}: entity colliders first, then every block
     * whose context-aware shape strictly intersects {@code area}.
     */
    public List<Collider> colliders(Box area) {
        List<Collider> out = new ArrayList<>(12);
        for (Box e : entityBoxes) {
            if (e.intersects(area)) {
                out.add(new Collider(new double[]{e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ()},
                        new double[]{e.minY(), e.maxY()}, null, null));
            }
        }
        int x0 = McMath.floor(area.minX() - 1.0E-7) - 1, x1 = McMath.floor(area.maxX() + 1.0E-7) + 1;
        int y0 = McMath.floor(area.minY() - 1.0E-7) - 1, y1 = McMath.floor(area.maxY() + 1.0E-7) + 1;
        int z0 = McMath.floor(area.minZ() - 1.0E-7) - 1, z1 = McMath.floor(area.maxZ() + 1.0E-7) + 1;
        if (tooLarge(area, x0, x1, y0, y1, z0, z1)) return out;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    int state = view.state(x, y, z);
                    if (state == BlockView.UNLOADED) {
                        touchedUnloaded = true;
                        break; // vanilla skips unloaded chunks entirely
                    }
                    double[] shape = shapeAt(state, x, y, z);
                    if (shape.length == 0) continue;
                    boolean hit = false;
                    for (int i = 0; i < shape.length && !hit; i += 6) {
                        hit = area.intersects(shape[i] + x, shape[i + 1] + y, shape[i + 2] + z, shape[i + 3] + x, shape[i + 4] + y, shape[i + 5] + z);
                    }
                    if (!hit) continue;
                    double[] world = new double[shape.length];
                    for (int i = 0; i < shape.length; i += 6) {
                        world[i] = shape[i] + x; world[i + 1] = shape[i + 1] + y; world[i + 2] = shape[i + 2] + z;
                        world[i + 3] = shape[i + 3] + x; world[i + 4] = shape[i + 4] + y; world[i + 5] = shape[i + 5] + z;
                    }
                    double[] yc = yCoordsAt(state, shape);
                    double[] wy = new double[yc.length];
                    for (int k = 0; k < yc.length; k++) wy[k] = yc[k] + y;
                    out.add(new Collider(world, wy, sideCoords(state, shape, true, x), sideCoords(state, shape, false, z)));
                }
            }
        }
        return out;
    }

    /** Blocks any one sweep may visit: far beyond any movement vanilla allows in a tick (elytra, riptide included). */
    private static final long MAX_SWEEP = 1L << 18;

    /**
     * A box no legitimate tick can sweep (non-finite, or a delta the client forced into our state): not scanned, so
     * the netty thread is never stuck on it. The tick counts as touching unloaded ground, so it is not judged.
     */
    private boolean tooLarge(Box area, int x0, int x1, int y0, int y1, int z0, int z1) {
        if (!Double.isFinite(area.minX() + area.minY() + area.minZ() + area.maxX() + area.maxY() + area.maxZ())
                || (long) (x1 - x0 + 1) * (long) (z1 - z0 + 1) * (long) (y1 - y0 + 1) > MAX_SWEEP
                || x1 < x0 || y1 < y0 || z1 < z0) {
            touchedUnloaded = true;
            return true;
        }
        return false;
    }

    public boolean noCollision(Box area) {
        for (Box e : entityBoxes) if (e.intersects(area)) return false;
        int x0 = McMath.floor(area.minX() - 1.0E-7) - 1, x1 = McMath.floor(area.maxX() + 1.0E-7) + 1;
        int y0 = McMath.floor(area.minY() - 1.0E-7) - 1, y1 = McMath.floor(area.maxY() + 1.0E-7) + 1;
        int z0 = McMath.floor(area.minZ() - 1.0E-7) - 1, z1 = McMath.floor(area.maxZ() + 1.0E-7) + 1;
        if (tooLarge(area, x0, x1, y0, y1, z0, z1)) return true;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    int state = view.state(x, y, z);
                    if (state == BlockView.UNLOADED) { touchedUnloaded = true; break; }
                    double[] shape = shapeAt(state, x, y, z);
                    for (int i = 0; i < shape.length; i += 6) {
                        if (area.intersects(shape[i] + x, shape[i + 1] + y, shape[i + 2] + z, shape[i + 3] + x, shape[i + 4] + y, shape[i + 5] + z)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    /** Vanilla {@code Level.containsAnyLiquid}. */
    public boolean containsAnyLiquid(Box area) {
        int x0 = McMath.floor(area.minX()), x1 = McMath.ceil(area.maxX());
        int y0 = McMath.floor(area.minY()), y1 = McMath.ceil(area.maxY());
        int z0 = McMath.floor(area.minZ()), z1 = McMath.ceil(area.maxZ());
        for (int x = x0; x < x1; x++) for (int y = y0; y < y1; y++) for (int z = z0; z < z1; z++) {
            if (table.isFluid(state(x, y, z))) return true;
        }
        return false;
    }

    /**
     * Vanilla {@code CollisionGetter.findSupportingBlock}: the colliding block closest to the entity
     * position (ties broken by the greater BlockPos). Returns null when none.
     */
    public int[] findSupportingBlock(Box testArea, double px, double py, double pz) {
        int[] best = null;
        double bestDist = Double.MAX_VALUE;
        int x0 = McMath.floor(testArea.minX() - 1.0E-7) - 1, x1 = McMath.floor(testArea.maxX() + 1.0E-7) + 1;
        int y0 = McMath.floor(testArea.minY() - 1.0E-7) - 1, y1 = McMath.floor(testArea.maxY() + 1.0E-7) + 1;
        int z0 = McMath.floor(testArea.minZ() - 1.0E-7) - 1, z1 = McMath.floor(testArea.maxZ() + 1.0E-7) + 1;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    int state = view.state(x, y, z);
                    if (state == BlockView.UNLOADED) break;
                    double[] shape = shapeAt(state, x, y, z);
                    boolean hit = false;
                    for (int i = 0; i < shape.length && !hit; i += 6) {
                        hit = testArea.intersects(shape[i] + x, shape[i + 1] + y, shape[i + 2] + z, shape[i + 3] + x, shape[i + 4] + y, shape[i + 5] + z);
                    }
                    if (!hit) continue;
                    double dx = x + 0.5 - px, dy = y + 0.5 - py, dz = z + 0.5 - pz;
                    double d = dx * dx + dy * dy + dz * dz;
                    if (d < bestDist || d == bestDist && (best == null || compare(best, x, y, z) < 0)) {
                        best = new int[]{x, y, z};
                        bestDist = d;
                    }
                }
            }
        }
        return best;
    }

    /** Vec3i.compareTo ordering: y, then z, then x. */
    private static int compare(int[] a, int x, int y, int z) {
        if (a[1] != y) return Integer.compare(a[1], y);
        if (a[2] != z) return Integer.compare(a[2], z);
        return Integer.compare(a[0], x);
    }
}
