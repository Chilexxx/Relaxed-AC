package dev.relaxedac.bukkit.engine.physics;

import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.Vec3d;

import java.util.Arrays;
import java.util.List;

/**
 * Ports of vanilla {@code Entity.collide}, {@code collideWithShapes}, {@code Shapes.collide},
 * {@code VoxelShape.collideX} and {@code collectCandidateStepUpHeights}.
 */
public final class Collisions {
    private static final double EPS = 1.0E-7;

    private Collisions() {
    }

    /** Vanilla {@code Direction.axisStepOrder}: Y first, then the smaller horizontal axis last. */
    private static int[] axisOrder(Vec3d m) {
        return Math.abs(m.x()) < Math.abs(m.z()) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
    }

    public static Vec3d collideWithShapes(Vec3d movement, Box box, List<CollisionWorld.Collider> colliders) {
        if (colliders.isEmpty()) return movement;
        Vec3d resolved = Vec3d.ZERO;
        for (int axis : axisOrder(movement)) {
            double axisMovement = movement.get(axis);
            if (axisMovement != 0.0) {
                double collision = collideAxis(axis, box.move(resolved), colliders, axisMovement);
                resolved = resolved.with(axis, collision);
            }
        }
        return resolved;
    }

    /** {@code Shapes.collide}: iterates colliders, short-circuiting once the distance is ~0. */
    public static double collideAxis(int axis, Box moving, List<CollisionWorld.Collider> colliders, double distance) {
        for (CollisionWorld.Collider c : colliders) {
            if (Math.abs(distance) < EPS) return 0.0;
            distance = collideShape(axis, moving, c.boxes(), axis == 1 ? c.yCoords() : axis == 0 ? c.xCoords() : c.zCoords(), distance);
        }
        return distance;
    }

    /**
     * {@code VoxelShape.collideX} for one shape given as boxes.
     * <p>
     * A vanilla shape is a grid of cells, and a cell stops an entity that is past its near face even when the
     * entity is inside the shape: a mob standing in snow that just grew a layer rests on the layer below its
     * feet. {@code coords} are the grid lines of the shape along the axis (ascending, world space; null when no
     * box spans more than one cell), so a box the moving face is inside stops it at the next grid line.
     */
    static double collideShape(int axis, Box moving, double[] boxes, double[] coords, double distance) {
        if (boxes.length == 0) return distance;
        if (Math.abs(distance) < EPS) return 0.0;
        int b = (axis + 1) % 3, c = (axis + 2) % 3;
        double minA = moving.min(axis), maxA = moving.max(axis);
        double minB = moving.min(b) + EPS, maxB = moving.max(b) - EPS;
        double minC = moving.min(c) + EPS, maxC = moving.max(c) - EPS;
        double result = distance;
        for (int i = 0; i < boxes.length; i += 6) {
            double bMinA = boxes[i + axis], bMaxA = boxes[i + 3 + axis];
            double bMinB = boxes[i + b], bMaxB = boxes[i + 3 + b];
            double bMinC = boxes[i + c], bMaxC = boxes[i + 3 + c];
            if (!(bMaxB > minB && bMinB <= maxB && bMaxC > minC && bMinC <= maxC)) continue;
            if (distance > 0.0) {
                double face = bMinA;
                if (!(face > maxA - EPS)) {
                    if (coords == null || !(bMaxA > maxA - EPS)) continue;
                    face = Double.NaN;
                    for (double line : coords) {
                        if (line > maxA - EPS && line > bMinA && line < bMaxA) {
                            face = line;
                            break;
                        }
                    }
                    if (face != face) continue;
                }
                double nd = face - maxA;
                if (nd >= -EPS) result = Math.min(result, nd);
            } else if (distance < 0.0) {
                double face = bMaxA;
                if (!(face <= minA + EPS)) {
                    if (coords == null || !(bMinA < minA + EPS)) continue;
                    face = Double.NaN;
                    for (int k = coords.length - 1; k >= 0; k--) {
                        double line = coords[k];
                        if (line <= minA + EPS && line > bMinA && line < bMaxA) {
                            face = line;
                            break;
                        }
                    }
                    if (face != face) continue;
                }
                double nd = face - minA;
                if (nd <= EPS) result = Math.max(result, nd);
            }
        }
        return result;
    }

    /**
     * {@code Entity.collide}: collides the movement, then tries every vanilla step-up candidate
     * height when the entity is (or ends up) grounded and hit something horizontally.
     */
    public static Vec3d collide(CollisionWorld world, Box aabb, Vec3d movement, boolean onGround, float maxUpStep) {
        Vec3d step = movement;
        if (movement.lengthSqr() != 0.0) {
            List<CollisionWorld.Collider> colliders = world.colliders(aabb.expandTowards(movement));
            step = collideWithShapes(movement, aabb, colliders);
        }
        boolean xCollision = movement.x() != step.x();
        boolean yCollision = movement.y() != step.y();
        boolean zCollision = movement.z() != step.z();
        boolean onGroundAfter = yCollision && movement.y() < 0.0;
        if (maxUpStep > 0.0F && (onGroundAfter || onGround) && (xCollision || zCollision)) {
            Box grounded = onGroundAfter ? aabb.move(0.0, step.y(), 0.0) : aabb;
            Box stepUp = grounded.expandTowards(movement.x(), maxUpStep, movement.z());
            if (!onGroundAfter) stepUp = stepUp.expandTowards(0.0, -1.0E-5F, 0.0);
            List<CollisionWorld.Collider> colliders = world.colliders(stepUp);
            float skip = (float) step.y();
            float[] candidates = candidateStepUpHeights(grounded, colliders, maxUpStep, skip);
            for (float h : candidates) {
                Vec3d fromGround = collideWithShapes(new Vec3d(movement.x(), h, movement.z()), grounded, colliders);
                if (fromGround.horizontalDistanceSqr() > step.horizontalDistanceSqr()) {
                    double toGround = aabb.minY() - grounded.minY();
                    return fromGround.subtract(0.0, toGround, 0.0);
                }
            }
        }
        return step;
    }

    static float[] candidateStepUpHeights(Box box, List<CollisionWorld.Collider> colliders, float maxStep, float skip) {
        float[] tmp = new float[8];
        int n = 0;
        for (CollisionWorld.Collider c : colliders) {
            for (double coord : c.yCoords()) {
                float rel = (float) (coord - box.minY());
                if (rel < 0.0F || rel == skip) continue;
                if (rel > maxStep) break;
                boolean dup = false;
                for (int i = 0; i < n; i++) if (tmp[i] == rel) { dup = true; break; }
                if (dup) continue;
                if (n == tmp.length) tmp = Arrays.copyOf(tmp, n * 2);
                tmp[n++] = rel;
            }
        }
        float[] out = Arrays.copyOf(tmp, n);
        Arrays.sort(out);
        return out;
    }
}
