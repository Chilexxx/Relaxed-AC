package dev.relaxedac.bukkit.check.movement;

/**
 * Programs that jump off edges (parkour helpers) press the jump key for exactly one tick, just before the ground ends.
 * A finger stays on the key for three ticks and more, and is that quick only now and then. Minecraft's own auto-jump
 * presses for one tick as well, but in front of a step up, never where the ground ends.
 */
public final class EdgeTaps {
    private static final int LIMIT = 5;

    private double score;

    /**
     * A fresh press of the jump key that took off. {@code walkOff}: ticks until the ground would have ended (3 = not
     * near an edge), {@code oneTick}: the key was up again in the next tick. True when this one is a program's.
     */
    public boolean jump(int walkOff, boolean oneTick) {
        if (walkOff > 2) {
            if (!oneTick) score = Math.max(0, score - 0.5);
            return false;
        }
        if (!oneTick) {
            score = Math.max(0, score - 2);
            return false;
        }
        score = Math.min(LIMIT, score + 1);
        return score >= LIMIT;
    }
}
