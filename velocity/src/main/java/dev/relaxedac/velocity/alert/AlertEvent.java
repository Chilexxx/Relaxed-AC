package dev.relaxedac.velocity.alert;

import dev.relaxedac.common.style.AlertFormat;

import java.util.UUID;

/**
 * One sanitised alert as seen by the proxy, from a zone or from a proxy check.
 *
 * @param zone      zone that flagged (the authenticated sender, never the name inside the message),
 *                  or {@code "proxy"} for proxy checks
 * @param fromProxy true for proxy-side checks (relayed to staff on every zone)
 */
public record AlertEvent(UUID player, String name, String zone, boolean fromProxy, String check, String type,
                         String category, double vl, double maxVl, int count, String details, boolean bedrock,
                         int ping, boolean punished, long time) {

    public static final String PROXY_ZONE = "proxy";

    public AlertEvent withCount(int newCount) {
        return new AlertEvent(player, name, zone, fromProxy, check, type, category, vl, maxVl, newCount, details,
                bedrock, ping, punished, time);
    }

    /** The colored line, formatted exactly like the backends format theirs. */
    public String line() {
        return AlertFormat.alert(zone, name, bedrock, check, type, category, vl, maxVl, count, details, ping, punished);
    }

    /** The line staff see: what happened in one plain sentence (the technical details are in alerts.log). */
    public String staffLine() {
        return AlertFormat.alert(zone, name, bedrock, check, type, category, vl, maxVl, count,
                dev.relaxedac.common.style.PlainReason.of(check, type, details), ping, punished);
    }

    /** Plain line for alerts.log (no colors, no severity bar, with the UUID). */
    public String plain() {
        String s = AlertFormat.strip(line());
        if (s.startsWith("[RelaxedAC] ")) s = s.substring("[RelaxedAC] ".length());
        return s.replace("▌", "").replaceAll(" {2,}", " ") + " [" + player + "]";
    }
}
