package dev.relaxedac.bukkit.check.combat;

/**
 * A program that hits once per tick. Fingers can be as fast, but their rhythm drifts against the ticks: now and then
 * a tick gets two hits and another one none. A mob that is out of reach for a moment only makes longer pauses.
 */
public final class ClickRate {
    private static final int HITS = 50;

    private int steady, pauses, slips, last = Integer.MIN_VALUE / 2;

    private double phase;
    private boolean started;

    /** A hit that arrived now: the ticks of the game itself are found from the rhythm of its packets. */
    public boolean hitAt(double ms) {
        if (!started) phase = ms;
        started = true;
        int slot = (int) Math.round((ms - phase) / 50);
        phase += (ms - phase - slot * 50.0) * 0.15;
        return hit(slot);
    }

    /** A hit in this tick. True when some fifty hits came one per tick, without the slips of a finger. */
    public boolean hit(int tick) {
        int gap = tick - last;
        last = tick;
        if (gap == 1) steady++;
        else if (gap == 2 || gap == 3) slips++;
        else pauses++;
        if (gap <= 0 || slips > 1 || pauses > 4 || gap > 100) {
            steady = pauses = slips = 0;
            return false;
        }
        if (steady < HITS) return false;
        steady = HITS - 10; // again after ten more
        pauses = slips = 0;
        return true;
    }
}
