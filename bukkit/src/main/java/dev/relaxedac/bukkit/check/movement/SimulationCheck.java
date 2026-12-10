package dev.relaxedac.bukkit.check.movement;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;

import java.util.Locale;

/**
 * Verdict on the 1:1 movement prediction. Every tick the predictor finds the legitimate movement
 * closest to what the client reported; this check turns the remaining offset into Fly / Speed / Step /
 * NoSlow / Velocity / Jesus / Spider / etc. flags. Small offsets accumulate as "advantage" so slow,
 * subtle cheats are caught as reliably as blatant ones.
 */
public final class SimulationCheck extends Check {
    private double advantage;

    public SimulationCheck(RacPlayer p) {
        super(p, "simulation", "movement");
    }

    /** Returns true if the player should be set back. */
    public boolean handle(double offset, String type, String candidate, boolean hasPos) {
        if (!active()) return false;
        boolean tolerant = !player.strictMovement();
        double immediate = tolerant ? config().num("tolerant-immediate-offset", 0.25) : config().num("immediate-offset", 0.03);
        double threshold = tolerant ? config().num("tolerant-advantage-threshold", 0.4) : config().num("advantage-threshold", 0.02);
        double maxAdvantage = config().num("max-advantage", 1.0);
        advantage = Math.min(maxAdvantage, advantage + offset);
        if (offset >= immediate || advantage >= threshold) {
            String details = String.format(Locale.ROOT, "offset=%.5f adv=%.4f via=%s", offset, advantage, candidate);
            double amount = Math.min(5.0, 1.0 + offset * 2.0);
            boolean sb = flag(type, amount, details);
            advantage = Math.max(0, advantage - threshold * 0.5);
            return sb;
        }
        return false;
    }

    public void afterTick() {
        advantage *= 0.98;
    }

    public double advantage() { return advantage; }
}
