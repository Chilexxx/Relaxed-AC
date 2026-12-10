package dev.relaxedac.bukkit.check;

import dev.relaxedac.bukkit.data.RacPlayer;

/** A check whose logic lives in a dispatcher (combat, world, packets); this only carries VL state. */
public final class SimpleCheck extends Check {
    public SimpleCheck(RacPlayer player, String name, String category) {
        super(player, name, category);
    }

    /** Adds to the buffer and flags once it exceeds {@code limit}. Returns true if flagged. */
    public boolean buffered(double add, double limit, String type, double vl, String details) {
        if (allowed(type)) return false;
        buffer += add;
        if (buffer > limit) {
            buffer = limit;
            return flag(type, vl, details);
        }
        return false;
    }

    public void relax(double amount) {
        buffer = Math.max(0, buffer - amount);
    }

    public double buffer() { return buffer; }
}
