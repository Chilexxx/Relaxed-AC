package dev.relaxedac.bukkit.engine.vehicle;

import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;

/**
 * Everything the vehicle tick of client tick T depends on that the server learns from packets.
 * <p>
 * <b>Timing.</b> In {@code Minecraft.tick} the vehicle ticks first ({@code ClientLevel.tickNonPassenger}),
 * then the player's {@code rideTick} runs {@code LocalPlayer.aiStep} and sends, in this order:
 * [{@code START_RIDING_JUMP}], [{@code ServerboundPlayerInputPacket}] (if keys changed),
 * {@code MovePlayer.Rot}, {@code ServerboundMoveVehiclePacket} (the vehicle position after its tick T),
 * [{@code START/STOP_SPRINTING}]. Hence, for the tick that produced {@code MoveVehicle(T)}:
 * <ul>
 * <li>key fields = the latest {@code PlayerInput} state received before {@code MoveVehicle(T-1)}
 *     (keys read in aiStep of T-1; boats get them through {@code LocalPlayer.rideTick -> setInput});</li>
 * <li>{@link #yRot}/{@link #xRot} = the {@code Rot} packet immediately preceding {@code MoveVehicle(T)}
 *     (mouse turning happens between ticks; nothing rotates the player between the vehicle tick and
 *     sendPosition, boats rotate the player only after the packet is built);</li>
 * <li>{@link #ridingJump} = data of a {@code START_RIDING_JUMP} sent before {@code MoveVehicle(T-1)};</li>
 * <li>{@link #controllerSprinting} = sprint state after aiStep T-1 (latest sprint command before
 *     {@code MoveVehicle(T)});</li>
 * <li>the "sync" fields = clientbound packets the client processed between tick T-1 and T, which the
 *     caller must place using its own transaction/ping bookkeeping.</li>
 * </ul>
 */
public final class VehicleInput implements Cloneable {
    /** Sentinel for {@link #ridingJump}: no riding jump. */
    public static final int NO_JUMP = Integer.MIN_VALUE;

    // ---- keys (KeyboardInput.keyPresses of aiStep T-1) ----
    public boolean forward, backward, left, right, jump, shift, sprintKey;

    // ---- controller rotation used by tickRidden ----
    public float yRot, xRot;

    /** Controller {@code isSprinting()} (camel sprint bonus). */
    public boolean controllerSprinting;

    /** {@code START_RIDING_JUMP} data ({@code floor(jumpRidingScale * 100)}), or {@link #NO_JUMP}. */
    public int ridingJump = NO_JUMP;

    /** Client game time during tick T (camel pose timing). */
    public long gameTime;

    // ---- clientbound events processed before tick T (applied in this order) ----
    /** {@code ClientboundSetEntityMotion} for the vehicle ({@code lerpMotion = setDeltaMovement}), or null. */
    public Vec3d motionOverride;
    /** Horse FLAG_STANDING from a {@code SetEntityData} packet, or null. */
    public Boolean standingSync;
    /** Camel/nautilus DASH from a {@code SetEntityData} packet, or null (any arrival runs onSyncedDataUpdated). */
    public Boolean dashSync;
    /** Camel LAST_POSE_CHANGE_TICK from a {@code SetEntityData} packet, or null. */
    public Long lastPoseChangeTickSync;
    /** Camel pose (true = SITTING) from a {@code SetEntityData} packet, or null. */
    public Boolean sittingPoseSync;
    /** Pig/strider DATA_BOOST_TIME arrived ({@code ItemBasedSteering.onSynced}); value in {@link #boostTimeTotal}. */
    public boolean boostSync;
    public int boostTimeTotal;

    /** {@code KeyboardInput} move vector after {@code LocalPlayer.modifyInput}: {xxa, zza}. */
    public float[] moveInput() {
        float fwd = forward == backward ? 0.0F : (forward ? 1.0F : -1.0F);
        float lft = left == right ? 0.0F : (left ? 1.0F : -1.0F);
        // Vec2.normalized
        float vx = lft, vy = fwd;
        float dist = McMath.sqrt(vx * vx + vy * vy);
        if (dist < 1.0E-4F) {
            vx = 0.0F;
            vy = 0.0F;
        } else {
            vx = vx / dist;
            vy = vy / dist;
        }
        if (vx * vx + vy * vy == 0.0F) return new float[]{vx, vy};
        // modifyInput: passengers get no item-use slow-down and never crouch/crawl
        vx *= 0.98F;
        vy *= 0.98F;
        // modifyInputSpeedForSquareMovement
        float length = McMath.sqrt(vx * vx + vy * vy);
        if (length > 0.0F) {
            float sx = 1.0F / length;
            float dx = vx * sx, dy = vy * sx;
            float ax = Math.abs(dx), ay = Math.abs(dy);
            float tan = ay > ax ? ax / ay : ay / ax;
            float toSquare = McMath.sqrt(1.0F + tan * tan);
            float modified = Math.min(length * toSquare, 1.0F);
            vx = dx * modified;
            vy = dy * modified;
        }
        return new float[]{vx, vy};
    }

    /** Clears the one-shot event fields (call after a tick when reusing the instance). */
    public void clearEvents() {
        ridingJump = NO_JUMP;
        motionOverride = null;
        standingSync = null;
        dashSync = null;
        lastPoseChangeTickSync = null;
        sittingPoseSync = null;
        boostSync = false;
    }

    @Override
    public VehicleInput clone() {
        try {
            return (VehicleInput) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
