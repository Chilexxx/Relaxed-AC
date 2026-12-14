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
        if (!active() || allowed(type)) return false; // allowed behaviour builds no advantage either
        if (!Double.isFinite(offset)) return false; // never reached with a valid tick; NaN would disable the check
        boolean tolerant = !player.strictMovement();
        double immediate = tolerant ? config().num("tolerant-immediate-offset", 0.25) : config().num("immediate-offset", 0.03);
        double threshold = tolerant ? config().num("tolerant-advantage-threshold", 0.4) : config().num("advantage-threshold", 0.02);
        double maxAdvantage = config().num("max-advantage", 1.0);
        advantage = Math.min(maxAdvantage, advantage + offset);
        if (offset >= immediate || advantage >= threshold) {
            String details = describe(type, offset);
            if (player.plugin().config().debug) {
                details += String.format(Locale.ROOT, " [offset=%.5f adv=%.4f via=%s]", offset, advantage, candidate);
            }
            double amount = Math.min(5.0, 1.0 + offset * 2.0);
            boolean sb = flag(type, amount, details);
            advantage = Math.max(0, advantage - threshold * 0.5);
            return sb;
        }
        return false;
    }

    /** Mobs certainly stood inside the player for {@code total} ticks and it was not pushed in {@code unpushed}. */
    public void noPush(int unpushed, int total) {
        // off until verified in game against a NoPush client (checks.simulation.nopush: true to try it)
        if (!active() || allowed("NoPush") || !config().bool("nopush", false)) return;
        flag("NoPush", 2.0, "not pushed by mobs standing inside the player in " + unpushed + " of " + total + " ticks");
    }

    /** Plain-language explanation for staff. */
    static String describe(String type, double offset) {
        // a vanilla tick moves at most a few blocks (elytra + rockets ~3.5): anything far beyond is a
        // teleport-style position the client could never reach
        if (offset > 100.0 || Double.isNaN(offset)) return "sent an impossible position (teleport / packet exploit)";
        String d = String.format(Locale.ROOT, "%.2f", offset);
        return switch (type) {
            case "Speed" -> "moved " + d + " blocks further than vanilla allows";
            case "Fly" -> "rose or hovered " + d + " blocks more than gravity allows";
            case "FastFall" -> "fell " + d + " blocks faster than vanilla";
            case "Parkour" -> "jumped off an edge without pressing the jump key";
            case "AutoJump" -> "jumped without pressing the jump key";
            case "AirJump" -> "jumped in mid-air (" + d + " blocks off; air jump or no jump delay)";
            case "NoJumpDelay" -> "jumped again before vanilla's jump cooldown ended (" + d + " blocks off)";
            case "Step" -> "stepped " + d + " blocks higher than vanilla";
            case "Spider" -> "climbed a wall without a ladder (" + d + " blocks higher than vanilla)";
            case "HighJump" -> "jumped " + d + " blocks higher than vanilla";
            case "FastClimb" -> "climbed " + d + " blocks faster than vanilla";
            case "NoSlow" -> "moved " + d + " blocks too fast while using an item";
            case "Velocity" -> "ignored knockback by " + d + " blocks";
            case "Jesus" -> "stayed on top of a fluid (" + d + " blocks off)";
            case "DelayPackets" -> "walks at eating / blocking speed but never sent the use (lag keeps packets in order)";
            case "Teleport", "Blink" -> d + " blocks away from where it should be";
            case "NoMove" -> "position " + d + " blocks off while claiming to stand still";
            default -> "movement " + d + " blocks off vanilla physics";
        };
    }

    public void afterTick() {
        advantage *= 0.98;
    }

    public double advantage() { return advantage; }
}
