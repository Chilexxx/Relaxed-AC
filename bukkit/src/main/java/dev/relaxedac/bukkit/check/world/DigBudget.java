package dev.relaxedac.bukkit.check.world;

/**
 * How many blocks a Bedrock player can have started to break, by time instead of per tick. A player who sweeps
 * over leaves starts about one block per client tick, but several client ticks can arrive together; saved-up time
 * pays for such a bunch. A nuker starts more than that all the time and runs out.
 */
public final class DigBudget {
    /** Saved-up time, in ticks: the longest hiccup that is paid for. */
    private static final double SAVED_TICKS = 10;

    private double credit = Double.NaN;
    private long last;

    /** One more block started; {@code perTick} is how many a tick allows. False when there is no credit left for it. */
    public boolean start(long nanos, double perTick) {
        double cap = perTick * SAVED_TICKS;
        credit = Double.isNaN(credit) ? cap : Math.min(cap, credit + (nanos - last) / 50_000_000.0 * perTick);
        last = nanos;
        if (credit < 1) return false;
        credit -= 1;
        return true;
    }
}
