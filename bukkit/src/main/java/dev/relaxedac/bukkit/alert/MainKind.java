package dev.relaxedac.bukkit.alert;

import java.util.Locale;
import java.util.Map;

/**
 * Of several kinds of flags at one moment, the one that names it: what the cheat most likely was. A flight sets off
 * Fly, AirJump, Step, Speed, FastFall, NoMove and tiny-move packets at once, and it is a flight; side effects
 * (packets, ground spoofing) name a moment only when nothing else flagged.
 */
public final class MainKind {
    private MainKind() {
    }

    /** Higher names the moment first. */
    public static int rank(String check, String type) {
        String c = check == null ? "" : check.toLowerCase(Locale.ROOT);
        String t = type == null ? "" : type;
        return switch (c) {
            case "simulation" -> switch (t) {
                case "Fly" -> 60;
                case "Speed" -> 50;
                default -> 35;
            };
            case "badpackets" -> 10;
            case "groundspoof" -> 20;
            case "envelope" -> 30;
            default -> 45; // combat, blocks, inventory: a cheat of its own
        };
    }

    /** {@code kinds}: "check|type" to {count}. The key of the kind that names them all (by rank, then count). */
    public static String pick(Map<String, int[]> kinds) {
        String best = null;
        int bestRank = -1, bestCount = -1;
        for (Map.Entry<String, int[]> e : kinds.entrySet()) {
            String[] ct = e.getKey().split("\\|", 2);
            int r = rank(ct[0], ct.length > 1 ? ct[1] : "");
            int n = e.getValue()[0];
            if (r > bestRank || (r == bestRank && n > bestCount)) {
                best = e.getKey();
                bestRank = r;
                bestCount = n;
            }
        }
        return best == null ? "" : best;
    }
}
