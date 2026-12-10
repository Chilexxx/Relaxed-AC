package dev.relaxedac.velocity.config;

import java.util.Locale;

/** What a proxy check does when it flags. There is no ban: Relaxed AC never bans on its own. */
public enum CheckAction {
    ALERT, KICK;

    public static CheckAction parse(String s, CheckAction def) {
        if (s == null) return def;
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "alert", "notify", "none" -> ALERT;
            case "kick" -> KICK;
            default -> def;
        };
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
