package dev.relaxedac.velocity.punish;

import java.util.UUID;

/**
 * A network ban.
 *
 * @param until epoch millis when it ends, or 0 for permanent
 * @param by    who issued it (staff name, CONSOLE, or the zone that requested it)
 * @param time  when it was issued
 */
public record Ban(String id, UUID uuid, String name, String reason, long until, String by, long time) {

    public boolean permanent() {
        return until <= 0;
    }

    public boolean expired(long now) {
        return until > 0 && now >= until;
    }

    public long remaining(long now) {
        return permanent() ? Long.MAX_VALUE : Math.max(0, until - now);
    }
}
