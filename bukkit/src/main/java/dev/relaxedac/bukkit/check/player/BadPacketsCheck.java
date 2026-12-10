package dev.relaxedac.bukkit.check.player;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;

import java.util.Locale;

/**
 * Packets a vanilla 26.2 client can never send. Every rule here comes straight from the client code
 * ({@code LocalPlayer#sendPosition}, {@code Minecraft#tick}, {@code MultiPlayerGameMode}...), so a
 * single violation is proof of a modified client; buffers only absorb transport edge cases.
 * <p>
 * Tick phases (vanilla order inside one {@code Minecraft#tick}): 0 keybind actions (attack, use, dig,
 * swing, slot, pick, drop) &rarr; 1 aiStep (abilities, elytra start, riding jump) &rarr; 2 input &rarr;
 * 3 sprint command &rarr; 4 move &rarr; 5 tick end.
 */
public final class BadPacketsCheck extends Check {
    public static final int PHASE_ACTION = 0, PHASE_AISTEP = 1, PHASE_INPUT = 2, PHASE_SPRINT = 3, PHASE_MOVE = 4;

    // per tick
    private int phase;
    private int moves, inputs, sprints, abilities;
    private boolean interacted;
    // movement-packet invariants (client's xLast / yRotLast / lastOnGround)
    private boolean sentKnown;
    private double sentX, sentY, sentZ;
    private float sentYaw, sentPitch;
    private boolean rotKnown;
    private boolean sentGround, sentCollision;
    private boolean statusKnown;
    private int reminder;
    // sprint command alternation (client's wasSprinting)
    private boolean sprintSent;
    // block action sequence (BlockStatePredictionHandler)
    private int lastSequence = -1;
    private int transactionWarnings;

    public BadPacketsCheck(RacPlayer p) {
        super(p, "badpackets", "player");
    }

    private boolean strict() {
        return judged() && player.tickEndMode();
    }

    /**
     * Packet-structure rules only hold for native 26.2 clients: protocol translators (ViaVersion /
     * ViaBackwards, Geyser) synthesise packets a vanilla 26.2 client would never send. Right after
     * joining or respawning the client may still answer packets sent before we hooked in.
     */
    private boolean judged() {
        return active() && player.strictMovement() && player.settled();
    }

    private void violation(String type, String details) {
        if (!judged()) return;
        flag(type, 1.0, details);
    }

    // ------------------------------------------------------------------------------------------
    // tick structure
    // ------------------------------------------------------------------------------------------

    public void beginTick() {
        phase = PHASE_ACTION;
        moves = inputs = sprints = abilities = 0;
        interacted = false;
    }

    /**
     * Attack, interact, use item (on) and release-use: the client syncs its held slot right before each of them,
     * and the slot can no longer change in that tick (hotbar keys are handled before the mouse buttons).
     */
    public void onInteraction() {
        interacted = true;
    }

    /** A hotbar slot packet after such an interaction is a "silent" switch: swap, act and swap back in one tick. */
    public void onSlotChange() {
        if (strict() && interacted) violation("SilentSwitch", "hotbar slot changed after an interaction in the same tick");
    }

    /** Records a tick packet of the given phase; flags packets sent out of vanilla order. */
    public void phase(int p, String what, boolean passenger) {
        if (!strict()) return;
        if (passenger && p >= PHASE_SPRINT) return; // passengers send Rot + vehicle move before the sprint command
        if (p < phase) violation("Order", what + " after " + phaseName(phase) + " in the same tick");
        else phase = p;
    }

    private static String phaseName(int p) {
        return switch (p) {
            case PHASE_ACTION -> "action";
            case PHASE_AISTEP -> "abilities";
            case PHASE_INPUT -> "input";
            case PHASE_SPRINT -> "sprint";
            default -> "move";
        };
    }

    public void duplicateMove() {
        if (strict()) violation("DoubleMove", "two movement packets in one tick");
    }

    public void onInputPacket(boolean sameAsLast) {
        if (!strict()) return;
        if (++inputs > 1) violation("DoubleInput", "two input packets in one tick");
        if (sameAsLast) violation("Input", "input packet without a change");
    }

    public void onAbilitiesPacket(boolean flying, boolean clientAlreadyFlying, boolean certain) {
        if (!strict()) return;
        if (++abilities > 1) violation("DoubleAbilities", "two ability packets in one tick");
        if (certain && flying == clientAlreadyFlying) violation("Abilities", "fly toggle without a change (flying=" + flying + ")");
    }

    /** START/STOP_SPRINTING: the client only sends a change of its last sent state. */
    public void onSprintCommand(boolean start) {
        if (!judged()) {
            sprintSent = start;
            return;
        }
        if (player.tickEndMode() && ++sprints > 1) violation("DoubleSprint", "two sprint commands in one tick");
        if (start == sprintSent) violation("Sprint", (start ? "START" : "STOP") + "_SPRINTING repeated");
        sprintSent = start;
    }

    public void duplicateSprint() {
        // kept for callers that only know about START (handled by onSprintCommand)
    }

    // ------------------------------------------------------------------------------------------
    // movement packets (LocalPlayer#sendPosition)
    // ------------------------------------------------------------------------------------------

    /** Validates a movement packet. Returns false to drop it (malformed). */
    public boolean checkMove(TickData t) {
        if (!Double.isFinite(t.x) || !Double.isFinite(t.y) || !Double.isFinite(t.z) || !Float.isFinite(t.yaw) || !Float.isFinite(t.pitch)
                || Math.abs(t.x) > 3.0E7 || Math.abs(t.z) > 3.0E7 || Math.abs(t.y) > 2.0E7) {
            violation("Invalid", "non-finite or out-of-world position");
            return false;
        }
        if (t.hasRot && Math.abs(t.pitch) > 90.0F) {
            violation("Pitch", String.format(Locale.ROOT, "pitch=%.2f", t.pitch));
            return false;
        }
        if (!strict() || player.vehicleId() >= 0 || !player.vehicleSettled()) {
            remember(t);
            return true;
        }
        if (t.hasPos && sentKnown && reminder < 19) {
            double dx = t.x - sentX, dy = t.y - sentY, dz = t.z - sentZ;
            if (dx * dx + dy * dy + dz * dz <= 4.0E-8) {
                violation("TinyMove", String.format(Locale.ROOT, "position packet for %.2e blocks after %d ticks",
                        Math.sqrt(dx * dx + dy * dy + dz * dz), reminder + 1));
            }
        }
        if (t.hasRot && rotKnown && t.yaw == sentYaw && t.pitch == sentPitch) {
            violation("SameRotation", "rotation packet without a rotation change");
        }
        if (!t.hasPos && !t.hasRot && statusKnown && t.onGround == sentGround && t.horizontalCollision == sentCollision) {
            violation("Status", "status packet without a status change");
        }
        remember(t);
        return true;
    }

    private void remember(TickData t) {
        if (t.hasPos) {
            sentX = t.x;
            sentY = t.y;
            sentZ = t.z;
            sentKnown = true;
            reminder = 0;
        }
        if (t.hasRot) {
            sentYaw = t.yaw;
            sentPitch = t.pitch;
            rotKnown = true;
        }
        sentGround = t.onGround;
        sentCollision = t.horizontalCollision;
        statusKnown = true;
    }

    /**
     * End of a tick: mirror the client's position reminder. It counts every tick the client runs
     * {@code sendPosition} (loaded, not riding), whether or not we are judging yet, and must fire by 20.
     */
    public void afterTick(TickData t) {
        if (!player.tickEndMode() || player.vehicleId() >= 0 || !sentKnown || !player.clientLoaded()) return;
        if (t.hasPos) return;
        reminder++;
        if (reminder >= 20) {
            if (strict()) violation("NoReminder", "no position packet for " + reminder + " ticks");
            reminder = 0;
        }
    }

    /** The predicted ground / collision state changed but the client sent nothing about it. */
    public void missingStatus(boolean ground, boolean collision) {
        if (!strict() || !statusKnown) return;
        if (ground != sentGround || collision != sentCollision) {
            violation("NoStatus", "ground/collision changed (ground=" + ground + ") without a packet");
            sentGround = ground;
            sentCollision = collision;
        }
    }

    /**
     * After a teleport the client keeps its old xLast / yRotLast and its position reminder keeps
     * counting (the echo PosRot is sent outside sendPosition), so nothing is reset here.
     */
    public void onTeleportAccepted() {
    }

    /** New LocalPlayer (login / respawn): all "last sent" fields start from scratch. */
    public void onNewPlayer() {
        sentKnown = rotKnown = statusKnown = false;
        sprintSent = false;
        lastSequence = -1;
        reminder = 0;
    }

    // ------------------------------------------------------------------------------------------
    // other invariants
    // ------------------------------------------------------------------------------------------

    /** Predicted block actions carry a strictly increasing sequence number (per client level). */
    public void sequence(int seq, String what) {
        if (seq <= 0) return; // ABORT and other unpredicted actions use 0
        if (judged() && seq <= lastSequence) violation("Sequence", what + " sequence " + seq + " after " + lastSequence);
        lastSequence = Math.max(lastSequence, seq);
    }

    public void illegalFly() { violation("Fly", "started flying without permission"); }

    public void unknownTeleport(int id) { violation("Teleport", "accepted unknown teleport " + id); }

    public void sameSlot() { violation("Slot", "selected the already selected hotbar slot"); }

    public void invalidSlot(int slot) { violation("Slot", "hotbar slot " + slot); }

    public void inputMismatch(String reported, String actual) {
        if (!judged()) return;
        buffer += 1;
        if (buffer > 3) {
            flag("Input", 0.5, "reported " + reported + " but moved like " + actual);
            buffer = 2;
        }
    }

    public void impossible(String type, String details) { violation(type, details); }

    /** Not a judgement of the client: the connection is closed whoever it is. */
    public void flood(int count, int limit) {
        flag("Flood", 5.0, count + " packets in one second (limit " + limit + "), connection closed");
    }

    public void missingTickEnd() {
        if (!judged()) return;
        buffer += 1;
        if (buffer > 5) {
            flag("TickEnd", 0.5, "tick packets without a tick end");
            buffer = 3;
        }
    }

    // ------------------------------------------------------------------------------------------
    // transactions
    // ------------------------------------------------------------------------------------------

    /** A pong arrived for one of our pings but not in the order they were sent. */
    public void transactionOrder(int id) {
        violation("Transaction", "answered ping " + id + " out of order");
    }

    /** Ticks keep arriving while our pings stay unanswered: pongs are being held (backtrack / ping spoof). */
    public void checkTransactionTimeout() {
        if (!active() || player.packGrace()) return;
        long oldest = player.latency().oldestPendingMillis();
        long limit = (long) Math.max(config().num("max-transaction-delay-ms", 8000), player.latency().rttMillis() * 4 + 1500);
        if (oldest > limit && player.timer().millisSinceTick() < 200) {
            if (++transactionWarnings >= 3) {
                flag("PingSpoof", 1.0, "holding transactions for " + oldest + "ms while ticking");
                transactionWarnings = 0;
            }
        } else if (transactionWarnings > 0) {
            transactionWarnings--;
        }
    }
}
