package dev.relaxedac.velocity.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses and formats human durations such as {@code 7d}, {@code 12h}, {@code 1d12h}, {@code perm}. */
public final class Durations {
    /** Returned by {@link #parse} for "permanent". */
    public static final long PERMANENT = 0;
    /** Returned by {@link #parse} when the text is not a duration. */
    public static final long INVALID = -1;

    private static final Pattern FULL = Pattern.compile("^(\\d{1,6}(mo|[smhdwy]))+$");
    private static final Pattern PART = Pattern.compile("(\\d{1,6})(mo|[smhdwy])");
    private static final long SECOND = 1000, MINUTE = 60 * SECOND, HOUR = 60 * MINUTE, DAY = 24 * HOUR;

    private Durations() {
    }

    public static long parse(String text) {
        if (text == null) return INVALID;
        String s = text.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "perm", "permanent", "forever", "never", "0" -> {
                return PERMANENT;
            }
            default -> {
            }
        }
        if (!FULL.matcher(s).matches()) return INVALID;
        Matcher m = PART.matcher(s);
        long total = 0;
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            long unit = switch (m.group(2)) {
                case "s" -> SECOND;
                case "m" -> MINUTE;
                case "h" -> HOUR;
                case "d" -> DAY;
                case "w" -> 7 * DAY;
                case "mo" -> 30 * DAY;
                case "y" -> 365 * DAY;
                default -> 0;
            };
            total += n * unit;
            if (total > 100L * 365 * DAY) return 100L * 365 * DAY;
        }
        return total > 0 ? total : INVALID;
    }

    /** Compact duration: the two largest units, e.g. {@code 6d 23h}, {@code 4m 10s}. */
    public static String format(long millis) {
        if (millis < SECOND) return "0s";
        long d = millis / DAY, h = (millis % DAY) / HOUR, m = (millis % HOUR) / MINUTE, s = (millis % MINUTE) / SECOND;
        if (d > 0) return h > 0 ? d + "d " + h + "h" : d + "d";
        if (h > 0) return m > 0 ? h + "h " + m + "m" : h + "h";
        if (m > 0) return s > 0 ? m + "m " + s + "s" : m + "m";
        return s + "s";
    }

    public static String ago(long since, long now) {
        return format(Math.max(0, now - since)) + " ago";
    }
}
