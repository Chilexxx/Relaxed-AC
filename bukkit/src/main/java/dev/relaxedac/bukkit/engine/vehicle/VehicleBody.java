package dev.relaxedac.bukkit.engine.vehicle;

import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.Vec3d;

/**
 * Persistent client-side state of one vehicle entity, carried from tick to tick. Field names follow
 * the vanilla fields they mirror. {@link #clone()} gives an independent copy (all fields are
 * primitives, immutable values or arrays that are replaced rather than mutated).
 */
public final class VehicleBody implements Cloneable {
    /** Boat status ({@code AbstractBoat.Status}). */
    public enum BoatStatus { IN_WATER, UNDER_WATER, UNDER_FLOWING_WATER, ON_LAND, IN_AIR }

    public VehicleKind kind;

    // ---- Entity ----
    public double x, y, z;
    public Vec3d delta = Vec3d.ZERO;
    public float yRot, xRot;
    public boolean onGround;
    public boolean horizontalCollision, verticalCollision, verticalCollisionBelow;
    public double fallDistance;
    /** {@code mainSupportingBlockPos} as {x,y,z}, or null. */
    public int[] supportingBlock;
    public boolean onGroundNoBlocks;
    public Vec3d stuck = Vec3d.ZERO;
    /** {@code wasTouchingWater} (= isInWater). */
    public boolean wasTouchingWater;
    public double waterHeight, lavaHeight;
    /** Water tracker eyesInside from the latest fluid update. */
    public boolean eyesInWater;
    public boolean wasEyeInWater;
    public boolean isInPowderSnow, wasInPowderSnow;
    /** Entity.firstTick: true only before the entity's first tick on the client. */
    public boolean firstTick;

    // ---- LivingEntity ----
    /** {@code LivingEntity.speed} (set from getRiddenSpeed every ridden tick). */
    public float speed;

    // ---- AbstractBoat ----
    public BoatStatus status, oldStatus;
    public float outOfControlTicks;
    public float deltaRotation;
    public double waterLevel;
    public float landFriction;
    public double lastYd;
    public boolean paddleLeft, paddleRight;

    // ---- AbstractHorse / AbstractNautilus (PlayerRideableJumping) ----
    public float jumpPendingScale;
    public boolean allowStandSliding;
    /** Horse FLAG_STANDING (rearing). */
    public boolean standing;
    public int standCounter;

    // ---- Camel / AbstractNautilus ----
    public int dashCooldown;
    /** Synced DASH flag. */
    public boolean dashing;
    /** Camel LAST_POSE_CHANGE_TICK (negative = sitting). */
    public long lastPoseChangeTick;
    /** Camel entity pose is SITTING (selects sitting dimensions). */
    public boolean sittingPose;

    // ---- Pig / Strider (ItemBasedSteering) ----
    public boolean boosting;
    public int boostTime;
    /** Synced DATA_BOOST_TIME. */
    public int boostTimeTotal;
    /** Strider DATA_SUFFOCATING as last computed by the client. */
    public boolean suffocating;

    public VehicleBody(VehicleKind kind, double x, double y, double z) {
        this.kind = kind;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public void setPos(double nx, double ny, double nz) {
        x = nx;
        y = ny;
        z = nz;
    }

    /** {@code Entity.isInLava()}. */
    public boolean isInLava() {
        return !firstTick && lavaHeight > 0.0;
    }

    /** Bounding box for the current dimensions, built like {@code EntityDimensions.makeBoundingBox}. */
    public Box box(VehicleEnv env) {
        float[] d = kind.dimensions(env, sittingPose);
        float w = d[0] / 2.0F;
        return new Box(x - w, y, z - w, x + w, y + d[1], z + w);
    }

    @Override
    public VehicleBody clone() {
        try {
            return (VehicleBody) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public String toString() {
        return kind + "{pos=(" + x + ", " + y + ", " + z + "), delta=" + delta + ", yRot=" + yRot + ", onGround=" + onGround + "}";
    }
}
