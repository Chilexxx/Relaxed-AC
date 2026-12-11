package dev.relaxedac.bukkit.engine.player;

/**
 * Everything about the player that the server controls and the client has (latency-compensated)
 * been told: attributes, effects, abilities and equipment. Immutable snapshot per tick candidate.
 */
public final class PlayerEnv implements Cloneable {
    // attributes (final computed values; movementSpeed excludes the client-side sprint modifier)
    public double movementSpeed = 0.1;
    public double jumpStrength = 0.42;
    public double gravity = 0.08;
    public double stepHeight = 0.6;
    public double sneakingSpeed = 0.3;
    public double waterMovementEfficiency = 0.0;
    public double movementEfficiency = 0.0;
    public double scale = 1.0;
    public double frictionModifier = 1.0;
    public double airDragModifier = 1.0;
    /** The bounciness attribute: how much of its speed the player keeps, reversed, when it hits a block. */
    public double bounciness = 0.0;
    public double entityInteractionRange = 3.0;
    public double blockInteractionRange = 4.5;
    public double safeFallDistance = 3.0;
    public double blockBreakSpeed = 1.0;
    public double miningEfficiency = 0.0;
    public double submergedMiningSpeed = 0.2;
    public double attackSpeed = 4.0;

    // effects (-1 = absent, otherwise amplifier)
    public int jumpBoost = -1;
    public int levitation = -1;
    /** Firework rockets attached to the player in the client's world (each pushes while gliding). */
    public int fireworks;
    public boolean slowFalling;
    public boolean dolphinsGrace;
    public boolean weaving;
    /** An active geyser (potent sulfur) is somewhere under the player: the simulator looks for its column. */
    public boolean geyserNear;
    public int haste = -1;
    public int conduitPower = -1;
    public int miningFatigue = -1;

    // abilities
    public boolean mayfly;
    public boolean serverFlying;
    public float flySpeed = 0.05F;
    public boolean instabuild;
    public boolean spectator;
    public boolean creative;
    /** Adventure mode: no building (Abilities.mayBuild is false). */
    public boolean adventure;

    // equipment
    public boolean canGlide;
    public boolean leatherBoots;
    /** Fast lava dimension attribute (the Nether). */
    public boolean fastLava;
    public boolean hasEnoughFood = true;
    /** Lowest block Y of the current dimension. */
    public int worldMinY = -64;
    /** Riptide launch strength of the trident in use (0 = none). */
    public float riptideStrength;

    @Override
    public PlayerEnv clone() {
        try {
            return (PlayerEnv) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    /** Vanilla sprint modifier: ADD_MULTIPLIED_TOTAL +0.3, applied client-side while sprinting. */
    public float speed(boolean sprinting) {
        double v = movementSpeed;
        if (sprinting) v *= 1.3;
        return (float) Math.max(0, Math.min(1024, v));
    }
}
