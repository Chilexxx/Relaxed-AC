package dev.relaxedac.bukkit.check.combat;

/**
 * A program that hits once per tick. The network shakes when each hit arrives by half a tick, so single gaps say
 * little; over forty hits the shaking is gone and a program is at 50 ms a hit again and again. Two hundred hits
 * at exactly that pace: fingers are slower, and never hold one pace that long. Longer gaps (the mob was out of
 * reach) are left out.
 */
public final class ClickRate {
    private static final int BLOCK = 40, BLOCKS = 5;

    private double last = Double.NEGATIVE_INFINITY, time;
    private int hits, steady;
    /** Average gap of the last block of forty hits (for traces), set when a block is complete. */
    public double lastPace = -1;
    public boolean blockDone;

    /** A hit that arrived now. True when the pace has been a program's for long enough. */
    public boolean hitAt(double ms) {
        double gap = ms - last;
        last = ms;
        if (gap > 10_000) {
            time = hits = steady = 0;
            return false;
        }
        if (gap > 130) return false;
        time += gap;
        if (++hits < BLOCK) return false;
        double pace = time / BLOCK;
        lastPace = pace;
        blockDone = true;
        time = hits = 0;
        steady = pace >= 48.7 && pace <= 52.0 ? steady + 1 : 0;
        if (steady < BLOCKS) return false;
        steady = BLOCKS - 1; // again after the next forty
        return true;
    }
}
