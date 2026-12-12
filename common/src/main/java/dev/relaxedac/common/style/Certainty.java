package dev.relaxedac.common.style;

import java.util.Locale;

/**
 * How sure an alert is that it is a cheat, as one 0-99 % number that means the same for every check.
 *
 * <p>A violation level cannot say that: one impossible packet is proof at VL 1, while a movement check collects VL 10
 * from a few bad ticks of lag. Every check therefore has a weight, the chance that ONE violation point of it is a
 * cheat and not lag or a rare vanilla case, and the points add up: {@code 1 - (1 - weight) ^ VL}. As the VL decays
 * the number goes down again. It stops at 99: no single check can rule out everything.
 *
 * <p>The weights are judgement (what can trigger the check without a cheat), not measured on a live server.
 */
public final class Certainty {
    /** From here on an alert says CHEAT. */
    public static final int SURE = 90;
    public static final int LIKELY = 50;

    private Certainty() {
    }

    public static int percent(String check, String type, double vl) {
        if (!(vl > 0)) return 0;
        double left = Math.pow(1 - weight(check.toLowerCase(Locale.ROOT), type == null ? "" : type), vl);
        return (int) Math.min(99, Math.round((1 - left) * 100));
    }

    public static String word(int percent) {
        return percent >= SURE ? "CHEAT" : percent >= LIKELY ? "likely" : "maybe";
    }

    /** e.g. "97% CHEAT", coloured yellow / orange / red. */
    public static String label(String check, String type, double vl) {
        int p = percent(check, type, vl);
        String color = p >= SURE ? "c" + AlertFormat.S + "l" : p >= LIKELY ? "6" : "e";
        return AlertFormat.S + color + p + "% " + word(p) + AlertFormat.S + "r";
    }

    private static double weight(String check, String type) {
        if (type.equals("Blink") && !check.equals("timer")) return 0.60; // its ticks kept coming: not a frozen game
        switch (type) {
            // a frozen game, a dropped connection or a rejoin does this too
            case "NoReminder", "PingSpoof", "Blink", "TickEnd", "Input", "AntiHunger" -> {
                return 0.10;
            }
            // packets in an order no connection can produce
            case "Reach" -> {
                if (check.equals("interact")) return 0.60;
            }
            case "DelayPackets" -> {
                return check.equals("simulation") ? 0.60 : 0.95;
            }
            default -> {
            }
        }
        return switch (check) {
            // only alerts once chance is ruled out to one in a million
            case "cortex" -> 0.95;
            // packets and clicks the game itself never sends
            case "badpackets", "badattack", "multiaura", "inventory", "place", "nuker" -> 0.60;
            case "reach", "wallhit" -> 0.45;
            case "hitbox", "interact", "noswing", "vehicle", "groundspoof" -> 0.30;
            case "fastbreak", "timer", "envelope" -> 0.25;
            // rebuilds the movement tick by tick: a single odd tick says little, a row of them a lot
            case "simulation" -> 0.20;
            default -> 0.30;
        };
    }
}
