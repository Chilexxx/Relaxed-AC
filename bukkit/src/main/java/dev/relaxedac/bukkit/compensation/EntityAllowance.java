package dev.relaxedac.bukkit.compensation;

/**
 * How far a movement may differ from the prediction because something we cannot place exactly (an entity the
 * client is still interpolating, a mob pushing the player) was in the way.
 * <p>
 * Such a thing can only take movement away: on every axis the client ends up somewhere between not moving
 * and the predicted movement (vanilla clips a movement axis by axis). What it can add is small and rare: a
 * step up onto it, a jump off its top, the better grip of standing on it. That is paid from a small budget
 * which refills slowly, so being near an entity explains being stopped or held up by it, and never flying
 * or speeding next to it.
 */
public final class EntityAllowance {
    private static final double CAPACITY = 2.0;
    private static final double REFILL_PER_TICK = 0.08;

    private double used;

    public void tick() {
        if (used > 0) used = Math.max(0, used - REFILL_PER_TICK);
    }

    /** Blocks of movement, summed over the axes, beyond anything between standing still and the prediction. */
    public static double gain(double rx, double ry, double rz, double px, double py, double pz) {
        return outside(rx, px) + outside(ry, py) + outside(rz, pz);
    }

    private static double outside(double reported, double predicted) {
        double lo = Math.min(0.0, predicted), hi = Math.max(0.0, predicted);
        return reported < lo ? lo - reported : reported > hi ? reported - hi : 0.0;
    }

    /** True when the budget covers {@code gain} (and it was taken). */
    public boolean take(double gain) {
        if (used + gain > CAPACITY) return false;
        used += gain;
        return true;
    }

    public void reset() { used = 0; }
}
