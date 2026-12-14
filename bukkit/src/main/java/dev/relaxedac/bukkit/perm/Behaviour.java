package dev.relaxedac.bukkit.perm;

import java.util.Locale;

/**
 * Things a server can allow a player to do. Every flag of every check belongs to exactly one behaviour,
 * so granting {@code relaxedac.allow.<behaviour>} (or a permission of another plugin listed for it in
 * config.yml) means the player is never flagged, set back or cancelled for it. Groups cover their members:
 * {@code relaxedac.allow.movement} allows fly, speed, step, ...
 */
public enum Behaviour {
    MOVEMENT(null, "All movement (fly, speed, step, no-slow, knockback, no-fall, timer, vehicles)"),
    FLY(MOVEMENT, "Flying, hovering, gliding, walking on water, climbing walls, fast falling"),
    SPEED(MOVEMENT, "Moving faster than vanilla"),
    STEP(MOVEMENT, "Stepping up / jumping higher than vanilla"),
    NOSLOW(MOVEMENT, "Full speed while eating, blocking or drawing a bow"),
    KNOCKBACK(MOVEMENT, "Taking less or no knockback"),
    NOFALL(MOVEMENT, "Avoiding fall damage by claiming to be on the ground"),
    TIMER(MOVEMENT, "Running the game faster than 20 ticks per second, holding and flushing movement"),
    VEHICLE(MOVEMENT, "Boats, horses and other rideables moving or flying beyond vanilla"),
    EDGEJUMP(MOVEMENT, "Pixel-perfect edge jumps (parkour assist)"),

    COMBAT(null, "All combat (reach, kill aura, criticals, auto clicker, aim)"),
    REACH(COMBAT, "Hitting from further than vanilla, through walls, outside the hitbox"),
    KILLAURA(COMBAT, "Several targets per tick, no swing, impossible attack states, kill-aura turn and timing patterns"),
    CRITICALS(COMBAT, "Critical hits without falling"),
    AUTOCLICKER(COMBAT, "Machine-like click timing"),
    AIM(COMBAT, "Aim assist / aimbot rotation patterns"),

    WORLD(null, "All world interaction (fast break, nuker, building, x-ray)"),
    FASTBREAK(WORLD, "Breaking blocks faster than vanilla"),
    NUKER(WORLD, "Breaking several blocks at once"),
    BUILD(WORLD, "Impossible placements and interactions (scaffold, fast place)"),
    XRAY(WORLD, "Mining straight to hidden ores"),

    INVENTORY(null, "Inventory moves, X-Carry, moving / chatting with a container open"),
    PACKETS(null, "Malformed, out-of-order or held packets, ping spoofing"),
    AUTOFISH(null, "Automatic fishing"),
    BOT(null, "Automated play (auto mine, AFK bots)"),
    FREECAM(null, "Interacting with things the camera cannot see (freecam)");

    public final Behaviour group;
    public final String description;
    public final String id;

    Behaviour(Behaviour group, String description) {
        this.group = group;
        this.description = description;
        this.id = name().toLowerCase(Locale.ROOT);
    }

    public String node() { return "relaxedac.allow." + id; }

    public static Behaviour byId(String id) {
        for (Behaviour b : values()) if (b.id.equalsIgnoreCase(id)) return b;
        return null;
    }

    /** The behaviour a flag of {@code check} with {@code type} represents. Never null. */
    public static Behaviour of(String check, String type) {
        String t = type == null ? "" : type;
        return switch (check) {
            case "simulation", "envelope" -> switch (t) {
                case "Fly", "HighJump", "FastFall", "Gravity", "Vertical", "Elytra", "Glide", "Spider", "FastClimb", "AirJump", "NoJumpDelay" -> FLY;
                case "Speed" -> SPEED;
                case "Step" -> STEP;
                case "NoSlow" -> NOSLOW;
                case "Velocity", "NoPush" -> KNOCKBACK;
                case "NoFall" -> NOFALL;
                default -> MOVEMENT;
            };
            case "groundspoof" -> "Criticals".equals(t) ? CRITICALS : NOFALL;
            case "timer" -> TIMER;
            case "vehicle" -> VEHICLE;
            // toggling flight is part of flying
            case "badpackets" -> switch (t) {
                case "Fly", "Abilities", "DoubleAbilities" -> FLY;
                default -> PACKETS;
            };
            case "inventory" -> INVENTORY;
            case "reach", "hitbox", "wallhit" -> REACH;
            case "multiaura", "noswing", "badattack" -> KILLAURA;
            case "fastbreak" -> FASTBREAK;
            case "nuker" -> NUKER;
            case "interact", "place" -> BUILD;
            case "cortex" -> switch (t) {
                case "Xray" -> XRAY;
                case "AutoClicker" -> AUTOCLICKER;
                case "Aim" -> AIM;
                case "KillAura", "CrystalAura" -> KILLAURA;
                case "AutoFish" -> AUTOFISH;
                case "EdgeJump", "Parkour" -> EDGEJUMP;
                case "Freecam" -> FREECAM;
                default -> BOT;
            };
            default -> PACKETS;
        };
    }
}
