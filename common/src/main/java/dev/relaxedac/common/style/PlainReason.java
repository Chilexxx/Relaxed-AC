package dev.relaxedac.common.style;

import java.util.Locale;

/**
 * What a flag means in one plain sentence, for moderators: no check names, statistics or units to look up.
 * The technical details of every flag stay in {@code flags.log} and in {@code /rac cortex}.
 */
public final class PlainReason {
    private static final int MAX = 90;

    private PlainReason() {
    }

    public static String of(String check, String type, String details) {
        String c = check == null ? "" : check.toLowerCase(Locale.ROOT), t = type == null ? "" : type;
        String s = switch (c) {
            case "cortex" -> cortex(t);
            case "badpackets", "badattack" -> packets(t);
            case "simulation", "envelope" -> movement(t);
            case "groundspoof" -> t.equals("NoFall") ? "Lied about standing on the ground to take no fall damage"
                    : t.equals("Criticals") ? "Lied about being in the air to land critical hits"
                    : t.equals("AntiHunger") ? "Pretends not to walk or sprint, to lose no hunger" : "Lied about standing on the ground";
            case "vehicle" -> "Moved a boat or mount in a way the game does not allow";
            case "timer" -> t.equals("PingSpoof") || t.equals("Blink") ? "Held back the connection while still playing"
                    : "Played faster than normal game speed";
            case "reach" -> "Hit or used something from too far away";
            case "wallhit" -> "Hit someone through a wall";
            case "hitbox" -> "Hit someone without looking at them";
            case "noswing" -> "Hit without swinging their arm";
            case "multiaura" -> "Hit several targets at the same moment";
            case "fastbreak" -> t.equals("BreakDelay") ? "Skipped the short pause between breaking blocks" : "Broke a block much faster than possible";
            case "nuker" -> t.equals("Multi") ? "Broke several blocks at the same moment" : "Broke blocks in a way the game does not allow";
            case "interact" -> interact(t);
            case "place" -> t.equals("FastUse") ? "Placed blocks or used items too fast"
                    : t.equals("WhileBreaking") ? "Used an item while still breaking a block" : "Placed a block in a way the game does not allow";
            case "inventory" -> inventory(t);
            default -> null;
        };
        if (s != null) return s;
        // a check without a sentence of its own: its details, unless they read like statistics
        if (details == null || details.isEmpty() || details.contains("p=") || details.length() > MAX) {
            return "Did something a normal game cannot do";
        }
        return Character.toUpperCase(details.charAt(0)) + details.substring(1);
    }

    private static String cortex(String t) {
        return switch (t) {
            case "Xray" -> "Keeps digging straight to hidden ores (x-ray)";
            case "AutoClicker" -> "Clicks like a machine, not like a hand";
            case "Aim" -> "The aim moves like a program, not like a mouse";
            case "AutoFish" -> "Fishes like a bot";
            case "Macro" -> "Repeats the same moves with exactly the same timing (macro)";
            case "Bot" -> "Mines or walks like a bot";
            case "EdgeJump" -> "Jumps at the very edge every time, like a program";
            case "Freecam" -> "Clicks on things they cannot see (freecam or ESP)";
            case "KillAura" -> "Turns to targets and hits them like a program";
            case "CrystalAura" -> "Places and blows up crystals like a program";
            default -> "Plays like a program, not like a person";
        };
    }

    private static String packets(String t) {
        return switch (t) {
            case "DelayPackets" -> "Held back clicks and sent them later (not lag)";
            case "Sequence", "Order", "Reorder" -> "Sent actions in an impossible order";
            case "Scaffold" -> "Places blocks under their feet like a program (scaffold)";
            case "Rotation", "SameRotation", "Pitch" -> "Looked two ways at once";
            case "MultiTarget" -> "Hit several targets at the same moment";
            case "Teleport" -> "Tried to teleport or answered a teleport wrongly";
            case "Blink" -> "Held back their movement to jump ahead later (blink)";
            case "NoReminder" -> "Stopped sending their position (freecam, blink or a freeze)";
            case "Sprint", "DoubleSprint" -> "Sprinted in a way the game does not allow";
            case "AntiHunger" -> "Pretends not to walk or sprint, to lose no hunger";
            case "Input", "DoubleInput" -> "The keys pressed do not match the movement";
            case "DoubleMove" -> "Moved twice in one moment";
            case "Abilities", "DoubleAbilities", "Fly" -> "Tried to fly without permission";
            case "AutoJump" -> "Jumps without pressing the jump key (auto jump)";
            case "BookBot" -> "Filled a book like a spam bot";
            case "Using" -> "Attacked while eating or blocking";
            case "SilentSwitch", "Slot" -> "Switched items in a way the game does not allow";
            case "Invalid" -> "Sent a broken message that can crash servers";
            default -> "Sent something a normal game never sends";
        };
    }

    private static String movement(String t) {
        return switch (t) {
            case "Speed" -> "Moved faster than possible";
            case "Fly" -> "Flew or hovered";
            case "FastFall" -> "Fell faster than possible";
            case "Parkour" -> "Jumps off edges by itself";
            case "AirJump" -> "Jumped in mid-air";
            case "NoJumpDelay" -> "Jumped again too quickly";
            case "Step" -> "Stepped up too high";
            case "NoSlow" -> "Did not slow down while eating or blocking";
            case "Velocity" -> "Took less knockback than they should";
            case "Jesus" -> "Walked on water";
            case "Spider" -> "Climbed a wall";
            case "HighJump" -> "Jumped higher than possible";
            case "FastClimb" -> "Climbed a ladder or vines too fast";
            case "Teleport" -> "Jumped several blocks in an instant (click teleport)";
            case "Blink" -> "Held back their movement to jump ahead later (blink)";
            case "DelayPackets" -> "Ate or blocked while hiding it from the server (not lag)";
            case "NoPush" -> "Cannot be pushed by mobs or players";
            case "NoMove" -> "Said they stood still but moved";
            default -> "Moved in a way the game does not allow";
        };
    }

    private static String interact(String t) {
        return switch (t) {
            case "Reach" -> "Used a block from too far away";
            case "AutoBuild" -> "Keeps placing blocks without looking at them (auto builder or printer)";
            case "Scaffold" -> "Places blocks under their feet without looking at them (scaffold)";
            case "AutoCrystal" -> "Placed a crystal without looking at the spot";
            case "Place" -> "Placed a block without looking at the spot";
            default -> "Clicked something they were not looking at";
        };
    }

    private static String inventory(String t) {
        return switch (t) {
            case "SignMove" -> "Walked while writing a sign";
            case "Move", "InvWalk", "Sprint" -> "Walked while a menu was open";
            case "X-Carry" -> "Hid items in the crafting grid";
            case "Action" -> "Used items or blocks while a menu was open";
            case "Sign", "SignClick" -> "Finished a sign without opening it (auto sign)";
            case "ClickSpeed", "Steal" -> "Moved items faster than a hand can";
            default -> "Used a menu in a way the game does not allow";
        };
    }
}
