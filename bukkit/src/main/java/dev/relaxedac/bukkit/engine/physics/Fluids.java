package dev.relaxedac.bukkit.engine.physics;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;

/**
 * Port of vanilla {@code EntityFluidInteraction} and {@code FlowingFluid.getFlow/getHeight}.
 */
public final class Fluids {
    public static final int WATER = 0;
    public static final int LAVA = 1;

    private Fluids() {
    }

    /** Result of a fluid scan for one fluid type. */
    public static final class Tracker {
        public double height;
        public boolean eyesInside;
        public Vec3d current = Vec3d.ZERO;
        public int currentCount;

        public boolean inFluid() { return height > 0.0; }

        /** {@code Tracker.applyCurrentTo} for players (averaged current). */
        public Vec3d applyCurrent(Vec3d delta, double scale) {
            if (currentCount == 0 || current.lengthSqr() < 1.0E-5F) return delta;
            Vec3d impulse = current.scale(1.0 / currentCount).scale(scale);
            if (Math.abs(delta.x()) < 0.003 && Math.abs(delta.z()) < 0.003 && impulse.length() < 0.0045000000000000005) {
                impulse = impulse.normalize().scale(0.0045000000000000005);
            }
            return delta.add(impulse);
        }

        /** Non-player variant (normalized current), used by vehicles/mobs. */
        public Vec3d applyCurrentNonPlayer(Vec3d delta, double scale) {
            if (currentCount == 0 || current.lengthSqr() < 1.0E-5F) return delta;
            Vec3d impulse = current.normalize().scale(scale);
            if (Math.abs(delta.x()) < 0.003 && Math.abs(delta.z()) < 0.003 && impulse.length() < 0.0045000000000000005) {
                impulse = impulse.normalize().scale(0.0045000000000000005);
            }
            return delta.add(impulse);
        }
    }

    public static boolean isType(BlockTable t, int state, int type) {
        return t.has(state, type == WATER ? BlockTable.F_WATER : BlockTable.F_LAVA);
    }

    public static float ownHeight(BlockTable t, int state) {
        return t.fluidOwnHeight(state);
    }

    /** {@code FluidState.getHeight(level,pos)}: 1.0 when the same fluid is above. */
    public static float height(CollisionWorld w, int state, int x, int y, int z) {
        BlockTable t = w.table();
        int type = t.has(state, BlockTable.F_WATER) ? WATER : LAVA;
        int above = w.state(x, y + 1, z);
        return isType(t, above, type) ? 1.0F : t.fluidOwnHeight(state);
    }

    /**
     * Scans the entity's fluid interaction box (bounding box deflated by 0.001) for both fluids,
     * exactly like {@code EntityFluidInteraction.update}.
     */
    public static Tracker[] scan(CollisionWorld w, Box bb, double eyeY, int eyeBlockX, int eyeBlockZ, boolean ignoreCurrent) {
        Tracker[] out = {new Tracker(), new Tracker()};
        Box box = bb.deflate(0.001);
        BlockTable t = w.table();
        int x0 = McMath.floor(box.minX()), y0 = McMath.floor(box.minY()), z0 = McMath.floor(box.minZ());
        int x1 = McMath.ceil(box.maxX()) - 1, y1 = McMath.ceil(box.maxY()) - 1, z1 = McMath.ceil(box.maxZ()) - 1;
        double entityY = bb.minY();
        // a box no entity can have (non-finite, or so far out the int loop bounds overflow): nothing to scan
        if (!Double.isFinite(box.minX() + box.maxX() + box.minY() + box.maxY() + box.minZ() + box.maxZ())
                || Math.abs(box.minX()) > 3.1E7 || Math.abs(box.maxX()) > 3.1E7 || Math.abs(box.minZ()) > 3.1E7
                || Math.abs(box.maxZ()) > 3.1E7 || Math.abs(box.minY()) > 2.1E7 || Math.abs(box.maxY()) > 2.1E7
                || (long) (x1 - x0 + 1) * (z1 - z0 + 1) * (y1 - y0 + 1) > 4096) {
            return out;
        }
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    int s = w.state(x, y, z);
                    if (!t.isFluid(s)) continue;
                    double bottom = y;
                    double top = bottom + height(w, s, x, y, z);
                    if (top < box.minY()) continue;
                    Tracker tr = out[t.has(s, BlockTable.F_WATER) ? WATER : LAVA];
                    if (x == eyeBlockX && z == eyeBlockZ && eyeY >= bottom && eyeY <= top) tr.eyesInside = true;
                    tr.height = Math.max(top - entityY, tr.height);
                    if (!ignoreCurrent) {
                        Vec3d flow = flow(w, s, x, y, z);
                        if (tr.height < 0.4) flow = flow.scale(tr.height);
                        tr.current = tr.current.add(flow);
                        tr.currentCount++;
                    }
                }
            }
        }
        return out;
    }

    private static final int[][] HORIZONTAL = {{0, -1, 2}, {1, 0, 5}, {0, 1, 3}, {-1, 0, 4}}; // N, E, S, W (dx,dz,dirOrdinal)

    /** {@code FlowingFluid.getFlow}. Horizontal plane order in vanilla: NORTH, EAST, SOUTH, WEST. */
    public static Vec3d flow(CollisionWorld w, int state, int x, int y, int z) {
        BlockTable t = w.table();
        int type = t.has(state, BlockTable.F_WATER) ? WATER : LAVA;
        double fx = 0, fz = 0;
        float own = t.fluidOwnHeight(state);
        for (int[] d : HORIZONTAL) {
            int nx = x + d[0], nz = z + d[1];
            int ns = w.state(nx, y, nz);
            if (!affectsFlow(t, ns, type)) continue;
            float nh = t.fluidOwnHeight(ns);
            float dist = 0.0F;
            if (nh == 0.0F) {
                if (!t.has2(ns, BlockTable.G_BLOCKS_MOTION)) {
                    int below = w.state(nx, y - 1, nz);
                    if (affectsFlow(t, below, type)) {
                        nh = t.fluidOwnHeight(below);
                        if (nh > 0.0F) dist = own - (nh - 0.8888889F);
                    }
                }
            } else if (nh > 0.0F) {
                dist = own - nh;
            }
            if (dist != 0.0F) {
                fx += d[0] * dist;
                fz += d[1] * dist;
            }
        }
        Vec3d flow = new Vec3d(fx, 0, fz);
        if (t.has(state, BlockTable.F_FLUID_FALLING)) {
            for (int[] d : HORIZONTAL) {
                int nx = x + d[0], nz = z + d[1];
                if (isSolidFace(t, w.state(nx, y, nz), type, d[2]) || isSolidFace(t, w.state(nx, y + 1, nz), type, d[2])) {
                    flow = flow.normalize().add(0.0, -6.0, 0.0);
                    break;
                }
            }
        }
        return flow.normalize();
    }

    private static boolean affectsFlow(BlockTable t, int s, int type) {
        return !t.isFluid(s) || isType(t, s, type);
    }

    private static boolean isSolidFace(BlockTable t, int s, int type, int dirOrdinal) {
        if (isType(t, s, type)) return false;
        // IceBlock instances only: ice and frosted ice (FrostedIceBlock extends IceBlock)
        if (t.has(s, BlockTable.F_ICE) && (t.name(s).equals("ice") || t.name(s).equals("frosted_ice"))) return false;
        return t.sturdy(s, dirOrdinal);
    }
}
