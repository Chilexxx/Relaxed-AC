package dev.relaxedac.bukkit.data;

/**
 * Blocks a Bedrock player placed a moment ago. The client stands on such a block at once, while the world we know
 * gets it only when the server answered. Spamming clicks that never become a block does not carry anybody for long:
 * every stand on a block that is not there costs credit, which comes back slowly.
 */
public final class RecentPlaces {
    private static final int SIZE = 16, TICKS = 12;
    private static final double MAX_CREDIT = 12, PER_TICK = 0.1;

    private final int[] xs = new int[SIZE], ys = new int[SIZE], zs = new int[SIZE], at = new int[SIZE];
    private int count;
    private double credit = MAX_CREDIT;
    private int creditTick;

    public void note(int x, int y, int z, int tick) {
        int i = count++ % SIZE;
        xs[i] = x;
        ys[i] = y;
        zs[i] = z;
        at[i] = tick;
    }

    /** Whether feet at this position stand on top of a block placed just now (half width {@code hw}). */
    public boolean under(double x, double y, double z, double hw, int tick) {
        return under(x, y, z, hw, tick, 0.0625);
    }

    /** The same with how far above (or in) the block's top the feet may be. */
    public boolean under(double x, double y, double z, double hw, int tick, double gap) {
        for (int i = 0; i < Math.min(count, SIZE); i++) {
            int age = tick - at[i];
            if (age < 0 || age > TICKS) continue;
            if (Math.abs(y - (ys[i] + 1)) < gap && x + hw > xs[i] && x - hw < xs[i] + 1 && z + hw > zs[i] && z - hw < zs[i] + 1) return true;
        }
        return false;
    }

    /** Like {@link #under}, and pays for it: false when too many of these blocks never came. */
    public boolean standsOn(double x, double y, double z, double hw, int tick) {
        if (!under(x, y, z, hw, tick)) return false;
        credit = Math.min(MAX_CREDIT, credit + (tick - creditTick) * PER_TICK);
        creditTick = tick;
        if (credit < 1) return false;
        credit -= 1;
        return true;
    }
}
