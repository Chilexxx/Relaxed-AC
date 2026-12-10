package dev.relaxedac.bukkit.engine.player;

/** One candidate interpretation of what the client did during a tick. */
public final class TickInput implements Cloneable {
    public boolean forward, backward, left, right, jump, shift, sprintKey;
    /** Jump key state on the previous tick (edge detection for elytra start / fly toggle). */
    public boolean wasJumping;
    /** Shift key state on the previous tick: vanilla computes {@code crouching} before ticking input. */
    public boolean wasShift;
    public boolean sprinting;
    public boolean usingItem;
    public float itemUseSpeedMultiplier = 0.2F;
    public float yRot, xRot;
    public boolean startFallFlying;
    public boolean flying;
    /** Player attacked with knockback this tick (sprint hit): delta *= (0.6, 1, 0.6). */
    public boolean attackSlowdown;
    /** Riptide launch applied this tick. */
    public boolean riptide;
    /** Number of firework rockets boosting this tick while gliding (applied before travel). */
    public int fireworkBoosts;

    @Override
    public TickInput clone() {
        try {
            return (TickInput) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    public String describe() {
        StringBuilder sb = new StringBuilder();
        if (forward) sb.append('W');
        if (left) sb.append('A');
        if (backward) sb.append('S');
        if (right) sb.append('D');
        if (jump) sb.append(" jump");
        if (shift) sb.append(" sneak");
        if (sprinting) sb.append(" sprint");
        if (usingItem) sb.append(" use");
        if (sb.isEmpty()) sb.append("none");
        return sb.toString();
    }
}
