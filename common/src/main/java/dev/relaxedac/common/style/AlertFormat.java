package dev.relaxedac.common.style;

import java.util.Locale;

/**
 * Builds the colored alert lines shown in consoles and to staff. Uses legacy section-sign
 * color codes because Spigot, Paper, Folia and (via the legacy serializer) Velocity all render
 * them, in game and as ANSI colors in the console.
 */
public final class AlertFormat {
    public static final char S = '§';
    public static final String PREFIX = S + "8[" + S + "b" + S + "lRelaxed" + S + "3" + S + "lAC" + S + "8] ";

    private AlertFormat() {
    }

    /** Severity bar: five cells, filled proportionally to vl/maxVl, colored by severity. */
    public static String bar(double vl, double maxVl) {
        double ratio = maxVl <= 0 ? 1 : Math.min(1, vl / maxVl);
        if (!(ratio >= 0)) ratio = 0; // negative or NaN VL: an empty bar, never a negative loop count
        int filled = (int) Math.ceil(ratio * 5);
        String color = ratio >= 0.8 ? "4" : ratio >= 0.5 ? "c" : ratio >= 0.25 ? "6" : "e";
        StringBuilder sb = new StringBuilder();
        sb.append(S).append(color);
        for (int i = 0; i < filled; i++) sb.append('▌');
        sb.append(S).append('8');
        for (int i = filled; i < 5; i++) sb.append('▌');
        return sb.toString();
    }

    public static String categoryColor(String category) {
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "movement" -> S + "b";
            case "combat" -> S + "c";
            case "world" -> S + "a";
            case "cortex" -> S + "d";
            case "network" -> S + "9";
            default -> S + "e";
        };
    }

    public static String pingColor(int ping) {
        return ping < 80 ? S + "a" : ping < 180 ? S + "e" : ping < 300 ? S + "6" : S + "c";
    }

    /**
     * Full alert line, e.g.
     * {@code [RelaxedAC] survival ▸ Steve ✖ Fly (Prediction) x3 ▌▌▌▌▌ 97% CHEAT VL 12.5 │ offset=0.42 │ 45ms}
     */
    public static String alert(String server, String player, boolean bedrock, String check, String type, String category,
                               double vl, double maxVl, int count, String details, int ping, boolean punished) {
        StringBuilder sb = new StringBuilder(PREFIX);
        if (server != null && !server.isEmpty()) {
            sb.append(S).append("7").append(server).append(S).append("8 ▸ ");
        }
        sb.append(S).append("f").append(player);
        if (bedrock) sb.append(' ').append(S).append("2[BE]");
        sb.append(' ').append(S).append("8✖ ");
        sb.append(categoryColor(category)).append(S).append("l").append(check);
        if (type != null && !type.isEmpty()) sb.append(S).append("r").append(S).append("7 (").append(type).append(')');
        if (count > 1) sb.append(' ').append(S).append("8x").append(S).append("f").append(count);
        sb.append(' ').append(bar(Certainty.percent(check, type, vl), 100));
        sb.append(' ').append(Certainty.label(check, type, vl));
        sb.append(' ').append(S).append("8VL ").append(String.format(Locale.ROOT, "%.1f", vl));
        if (details != null && !details.isEmpty()) {
            sb.append(' ').append(S).append("8│ ").append(S).append("7").append(details);
        }
        sb.append(' ').append(S).append("8│ ").append(pingColor(ping)).append(ping).append("ms");
        if (punished) sb.append(' ').append(S).append("4").append(S).append("l⚠ PUNISHED");
        return sb.toString();
    }

    public static String strip(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == S && i + 1 < s.length()) { i++; continue; }
            sb.append(c);
        }
        return sb.toString();
    }

    /** Converts legacy color codes into ANSI escape sequences (for log files / raw consoles). */
    public static String toAnsi(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 32);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == S && i + 1 < s.length()) {
                char code = Character.toLowerCase(s.charAt(++i));
                sb.append(switch (code) {
                    case '0' -> "\u001b[0;30m"; case '1' -> "\u001b[0;34m"; case '2' -> "\u001b[0;32m";
                    case '3' -> "\u001b[0;36m"; case '4' -> "\u001b[0;31m"; case '5' -> "\u001b[0;35m";
                    case '6' -> "\u001b[0;33m"; case '7' -> "\u001b[0;37m"; case '8' -> "\u001b[0;90m";
                    case '9' -> "\u001b[0;94m"; case 'a' -> "\u001b[0;92m"; case 'b' -> "\u001b[0;96m";
                    case 'c' -> "\u001b[0;91m"; case 'd' -> "\u001b[0;95m"; case 'e' -> "\u001b[0;93m";
                    case 'f' -> "\u001b[0;97m"; case 'l' -> "\u001b[1m"; case 'o' -> "\u001b[3m";
                    case 'n' -> "\u001b[4m"; case 'r' -> "\u001b[0m";
                    default -> "";
                });
                continue;
            }
            sb.append(c);
        }
        return sb.append("\u001b[0m").toString();
    }
}
