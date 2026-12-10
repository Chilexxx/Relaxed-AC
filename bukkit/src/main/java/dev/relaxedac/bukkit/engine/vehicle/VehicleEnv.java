package dev.relaxedac.bukkit.engine.vehicle;

/**
 * Server-known, slowly changing facts about a vehicle and its controller that the client also knows
 * (synced attributes, effects sent to passengers, equipment, entity flags). Attribute values are the
 * final {@code getAttributeValue} results as the client computes them. Mutable value object; build one
 * with {@link #defaults(VehicleKind)} and override what differs.
 */
public final class VehicleEnv implements Cloneable {
    // ---- attributes of the vehicle ----
    /**
     * MOVEMENT_SPEED. For striders this is the value <b>without</b> the transient "suffocating"
     * modifier; the simulator applies the modifier itself because the client toggles it every tick.
     */
    public double movementSpeed;
    /**
     * Strider MOVEMENT_SPEED <b>with</b> the suffocating modifier (-0.34 ADD_MULTIPLIED_BASE). NaN means
     * "derive": {@code movementSpeed + movementSpeed * (double) -0.34F}, which is exact only when the
     * attribute has no other modifiers. Pass the real value when it has.
     */
    public double movementSpeedSuffocating = Double.NaN;
    public double jumpStrength;
    public double stepHeight;
    public double flyingSpeed;
    /** GRAVITY attribute (living vehicles). Boats always use 0.04. */
    public double gravity = 0.08;
    public double scale = 1.0;
    public double bounciness = 0.0;
    public double airDragModifier = 1.0;
    public double frictionModifier = 1.0;
    public double movementEfficiency = 0.0;
    public double waterMovementEfficiency = 0.0;

    // ---- effects on the vehicle (-1 = absent, otherwise amplifier) ----
    public int jumpBoost = -1;
    public int levitation = -1;
    public boolean slowFalling;
    public boolean dolphinsGrace;
    public boolean weaving;

    // ---- entity state ----
    /** Entity NoGravity flag. */
    public boolean noGravity;
    /** Mob NoAI flag (disables client rearing and strider suffocation recomputation). */
    public boolean noAi;
    public boolean alive = true;
    public boolean baby;
    /** {@code Mob.isSaddled()} (valid saddle-slot item). */
    public boolean saddled;
    /** Happy ghast {@code isWearingBodyArmor()} (harness). */
    public boolean harnessed;
    /** Happy ghast synced STAYS_STILL flag ({@code isOnStillTimeout()} on the client). */
    public boolean staysStill;
    /** The predicted player is the vehicle's first passenger. */
    public boolean playerIsFirstPassenger = true;
    /** Pig: player holds a carrot on a stick; strider: warped fungus on a stick (either hand). */
    public boolean holdingSteerItem;
    /** Vehicle's own sprinting shared flag (normally false; affects water slow-down). */
    public boolean vehicleSprinting;
    /** {@code PowderSnowBlock.canEntityWalkOnPowderSnow(vehicle)} (leather boots in the FEET slot). */
    public boolean canWalkOnPowderSnow;
    /** Strider: synced DATA_SUFFOCATING, only used when {@link #noAi} (the client does not recompute it). */
    public boolean suffocatingSynced;

    // ---- world ----
    /** Dimension FAST_LAVA attribute (the nether). */
    public boolean fastLava;
    public int worldMinY = -64;

    public static VehicleEnv defaults(VehicleKind kind) {
        VehicleEnv e = new VehicleEnv();
        e.movementSpeed = kind.defaultMovementSpeed();
        e.jumpStrength = kind.defaultJumpStrength();
        e.stepHeight = kind.defaultStepHeight();
        e.flyingSpeed = kind.defaultFlyingSpeed();
        return e;
    }

    /** Strider movement speed with the suffocating modifier, see {@link #movementSpeedSuffocating}. */
    public double suffocatingSpeed() {
        if (!Double.isNaN(movementSpeedSuffocating)) return movementSpeedSuffocating;
        return movementSpeed + movementSpeed * (double) -0.34F;
    }

    @Override
    public VehicleEnv clone() {
        try {
            return (VehicleEnv) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }
}
