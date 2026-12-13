package dev.relaxedac.bukkit.check;

import dev.relaxedac.bukkit.config.RacConfig;
import dev.relaxedac.bukkit.data.RacPlayer;

/**
 * Base class of every check. Checks run on the player's Netty thread (or the worker pool for Cortex
 * findings) and never touch the world directly; flags are handed to the alert pipeline which formats,
 * logs, relays and punishes asynchronously.
 */
public abstract class Check {
    protected final RacPlayer player;
    public final String name;
    public final String category;
    public double vl;
    public int flags;
    public long lastFlagMillis;
    protected double buffer;

    protected Check(RacPlayer player, String name, String category) {
        this.player = player;
        this.name = name;
        this.category = category;
    }

    public RacConfig.CheckConfig config() {
        return player.plugin().config().check(name);
    }

    /** Whether the check applies to this player right now (config, Bedrock policy, exemptions). */
    public boolean active() {
        RacConfig.CheckConfig c = config();
        if (!c.enabled()) return false;
        if (player.bedrock() && c.bedrock() == RacConfig.BedrockPolicy.OFF) return false;
        return !player.exempt() && !player.allowances().bypasses(name);
    }

    /**
     * Whether the player is allowed to do what a flag of this type describes (permissions: LuckPerms or
     * any Bukkit permissions plugin). Allowed behaviour is never flagged, set back or cancelled.
     */
    public boolean allowed(String type) {
        // A check that does not count for this player (switched off, off for Bedrock) may not cancel anything either:
        // Bedrock players lost a block when two placements of a fast bridge arrived in one tick.
        return player.allowances().allows(name, type) || !active() || !typeApplies(type);
    }

    /** Lenient mode for Bedrock players on checks whose policy is LENIENT. */
    protected boolean lenient() {
        return player.bedrock() && config().bedrock() == RacConfig.BedrockPolicy.LENIENT;
    }

    /**
     * Flag types that are sound for Bedrock players on a LENIENT policy: Geyser rebuilds their Java packets,
     * so rules about the Java client's packet structure, rotations and timing say nothing about them, while
     * these hold for any client. {@code null}: every type. Overridable per check with {@code bedrock-types}.
     */
    protected java.util.List<String> bedrockTypes() {
        return switch (name) {
            case "badpackets" -> java.util.List.of("Invalid", "Pitch");
            case "reach" -> java.util.List.of("Bedrock");
            case "multiaura" -> java.util.List.of("Bedrock", "Aura", "AutoClicker");
            case "nuker", "fastbreak" -> java.util.List.of("Bedrock");
            case "timer" -> java.util.List.of("Speed");
            case "interact" -> java.util.List.of("Scaffold");
            // what these look for is found by the Bedrock rules of envelope, multiaura and interact; their own need exact data
            case "simulation", "groundspoof", "hitbox", "place" -> java.util.List.of();
            case "inventory" -> java.util.List.of("Move");
            case "badattack" -> java.util.List.of("Self", "Spectator", "State");
            default -> null;
        };
    }

    /** Whether a flag of this type may be raised for this player (Bedrock players: only sound types). */
    protected boolean typeApplies(String type) {
        RacConfig.CheckConfig c = config();
        if (c.typeOff(type)) return false; // switched off on its own (settings menu): neither flags nor stops
        if (!player.bedrock()) return true;
        if (c.bedrock() != RacConfig.BedrockPolicy.LENIENT) return true;
        java.util.List<String> types = c.strings("bedrock-types", bedrockTypes());
        return types == null || types.contains(type);
    }

    /**
     * Records a violation. Returns true when the configured setback threshold is reached, so the
     * caller should prevent the action (setback, cancel, rewrite).
     */
    /** Whether what this check finds is undone for a Bedrock player (the owner can choose to only tell staff). */
    public boolean stopsBedrock(String type) {
        return player.bedrock() && player.plugin().config().bedrockStop && !allowed(type);
    }

    public boolean flag(String type, double amount, String details) {
        player.plugin().seenType(name, type); // listed in the settings menu from now on
        // a check that is switched off (or off for Bedrock, or bypassed by permission) neither flags nor acts
        if (!active() || allowed(type) || !typeApplies(type)) return false;
        RacConfig.CheckConfig c = config();
        vl += amount;
        flags++;
        lastFlagMillis = System.currentTimeMillis();
        player.plugin().alerts().flag(player, this, type, details, c);
        if (player.bedrock() && !player.plugin().config().bedrockStop) return false;
        return vl >= c.setbackVl();
    }

    /** Called once per second from the player's thread. */
    public void decay() {
        double perSecond = config().decayPerMinute() / 60.0;
        if (vl > 0 && System.currentTimeMillis() - lastFlagMillis > 5000) {
            vl = Math.max(0, vl - perSecond);
        }
    }

    public void reset() {
        vl = 0;
        buffer = 0;
    }
}
