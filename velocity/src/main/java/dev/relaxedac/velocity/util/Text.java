package dev.relaxedac.velocity.util;

import dev.relaxedac.common.style.AlertFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

import java.util.Locale;

/** Text helpers: legacy colors to Components, and sanitising of untrusted strings. */
public final class Text {
    public static final char S = AlertFormat.S;
    public static final String BRAND = S + "b" + S + "lRelaxed" + S + "3" + S + "lAC";
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();
    private static final String CODES = "0123456789abcdefklmnorABCDEFKLMNOR";

    private Text() {
    }

    /** Legacy section-sign string to a Component (renders in chat, and as ANSI in the console). */
    public static Component legacy(String s) {
        return LEGACY.deserialize(s == null ? "" : s);
    }

    /** Translates {@code &}-codes from the config into section-sign codes. */
    public static String color(String s) {
        if (s == null) return "";
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length - 1; i++) {
            if (c[i] == '&' && CODES.indexOf(c[i + 1]) >= 0) {
                c[i] = S;
                c[i + 1] = Character.toLowerCase(c[i + 1]);
            }
        }
        return new String(c);
    }

    /**
     * Makes untrusted text safe to print: removes color codes and control characters and caps
     * the length, so nobody can inject formatting or fake lines into consoles and chat.
     */
    public static String clean(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), max));
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char ch = s.charAt(i);
            if (ch == S) {
                i++;
                continue;
            }
            if (Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT
                    || ch == ' ' || ch == ' ') {
                sb.append(' ');
                continue;
            }
            sb.append(ch);
        }
        return sb.toString().trim();
    }

    /** Player names: Java names are [A-Za-z0-9_]; Floodgate adds a prefix such as '.'. UUIDs (36) fit too. */
    public static String name(String s) {
        String c = clean(s, 36);
        StringBuilder sb = new StringBuilder(c.length());
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            sb.append(Character.isLetterOrDigit(ch) || ch == '_' || ch == '.' || ch == '*' || ch == '-' ? ch : '_');
        }
        return sb.isEmpty() ? "unknown" : sb.toString();
    }

    /** Identifiers such as check names / types / categories. */
    public static String token(String s, int max) {
        String c = clean(s, max);
        StringBuilder sb = new StringBuilder(c.length());
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            sb.append(Character.isLetterOrDigit(ch) || " _-.:/()+#".indexOf(ch) >= 0 ? ch : '_');
        }
        return sb.toString();
    }

    public static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    public static String fmt(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    public static String fmt2(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    /** "§a✔" / "§c✘" marker. */
    public static String mark(boolean ok) {
        return ok ? S + "a✔" : S + "c✘";
    }
}
