package dev.relaxedac.bukkit.engine.player;

import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.Vec3d;

/**
 * The client-side physical state of a player that persists between ticks (what vanilla keeps in
 * fields of Entity / LivingEntity / Player / LocalPlayer). Copied for every prediction candidate.
 */
public final class PlayerBody implements Cloneable {
    public double x, y, z;
    public Vec3d delta = Vec3d.ZERO;
    public boolean onGround;
    public boolean horizontalCollision;
    public boolean verticalCollision;
    public boolean verticalCollisionBelow;
    public boolean minorHorizontalCollision;
    /** Stuck multiplier set by cobweb/berry/powder snow during the previous tick, consumed by move(). */
    public Vec3d stuck = Vec3d.ZERO;
    public double fallDistance;
    /** mainSupportingBlockPos (null = none). */
    public int[] supportingBlock;
    public boolean onGroundNoBlocks;

    public boolean wasTouchingWater;
    public boolean inLava;
    public double waterHeight;
    public double lavaHeight;
    public boolean eyesInWater;
    public boolean wasEyeInWater;
    public boolean isInPowderSnow;
    public boolean wasInPowderSnow;

    public boolean swimming;
    public boolean fallFlying;
    public boolean sprinting;
    public boolean crouching;
    public boolean flying;
    public Pose pose = Pose.STANDING;
    public int noJumpDelay;
    public int autoSpinAttackTicks;
    public float yRot, xRot;
    /** Modified movement input of the last tick (LivingEntity.xxa / zza). */
    public float xxa, zza;
    public boolean jumping;
    /** True while the player is inside a block that the client would push it out of (random push). */
    public boolean pushedOutOfBlocks;

    public Box box(float scale) {
        float w = pose.width(scale);
        float h = pose.height(scale);
        float hw = w / 2.0F;
        return new Box(x - hw, y, z - hw, x + hw, y + h, z + hw);
    }

    public Box boxFor(Pose p, float scale) {
        float hw = p.width(scale) / 2.0F;
        return new Box(x - hw, y, z - hw, x + hw, y + p.height(scale), z + hw);
    }

    public double eyeY(float scale) { return y + pose.eye(scale); }

    @Override
    public PlayerBody clone() {
        try {
            PlayerBody b = (PlayerBody) super.clone();
            b.supportingBlock = supportingBlock == null ? null : supportingBlock.clone();
            return b;
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    public void setPos(double nx, double ny, double nz) {
        x = nx;
        y = ny;
        z = nz;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT, "pos=(%.4f, %.4f, %.4f) v=%s ground=%s pose=%s", x, y, z, delta, onGround, pose);
    }
}
