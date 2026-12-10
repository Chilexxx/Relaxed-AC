package dev.relaxedac.velocity.config;

import java.util.Locale;

/** What a proxy check does when it flags. */
public enum CheckAction {
    ALERT, KICK, BAN;

    public static CheckAction parse(String s, CheckAction def) {
        if (s == null) return def;
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "alert", "notify", "none" -> ALERT;
            case "kick" -> KICK;
            case "ban" -> BAN;
            default -> def;
        };
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
