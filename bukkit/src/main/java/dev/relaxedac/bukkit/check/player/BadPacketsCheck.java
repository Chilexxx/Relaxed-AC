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

    private boolean entityClick, blockClick, acted;
    /** Bit k: forward was held (and backward not) k + 1 ticks ago. */
    private int forwardHistory;
    private boolean partialTick;
    private int sprintQuiet = 20, serverSprintPending, serverSprintUntil = Integer.MIN_VALUE;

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

    /** What held-back movement also sets off, while it is held and when it is all released in one tick. */
    private static final java.util.Set<String> BLINK_NOISE = java.util.Set.of("NoStatus", "Status", "SameRotation", "TinyMove", "DoubleMove");

    private void violation(String type, String details) {
        // a non-finite position or a pitch past ±90° is impossible for any client, translated ones included,
        // and no packet from before we hooked in can carry one either
        boolean universal = type.equals("Invalid") || type.equals("Pitch");
        if (universal ? !active() : !judged()) return;
        if (blinkedRecently() && BLINK_NOISE.contains(type)) return; // all of it comes from the blink, already flagged
        flag(type, 1.0, details);
    }

    // ------------------------------------------------------------------------------------------
    // tick structure
    // ------------------------------------------------------------------------------------------

    /** Extra movement packets in the tick being read, and the tick Blink was last seen in. */
    private int extraMoves;
    private int blinkTick = Integer.MIN_VALUE / 2;

    /** Movement was held back until a moment ago: what comes now is the rest of the blink. */
    public boolean blinkedRecently() { return player.clientTicks() - blinkTick <= 40; }

    public void beginTick() {
        if (extraMoves > 0) {
            // one flag for the whole tick: a click teleport or the end of a blink sends dozens at once
            String what = (extraMoves + 1) + " movement packets in one tick";
            if (blinkedRecently()) violation("Blink", "released the movement it held back: " + what);
            else if (extraMoves >= 3) violation("Teleport", what);
            else violation("DoubleMove", "two movement packets in one tick");
            extraMoves = 0;
        }
        phase = PHASE_ACTION;
        moves = inputs = sprints = abilities = 0;
        interacted = false;
        entityClick = blockClick = acted = false;
    }

    /**
     * Attack or interact. The client picks what is under the crosshair once per tick, before it handles the mouse
     * buttons (Minecraft.tick: pick, then handleKeybinds), and every click of that tick goes to that one target:
     * an entity (attack, interact) or a block (use item on, start or finish digging), never both.
     */
    public void onEntityClick() {
        if (strict() && blockClick && !entityClick) {
            violation("MultiTarget", "clicked a block and an entity in the same tick (one crosshair target per tick)");
        }
        entityClick = acted = true;
    }

    /** Use item on a block, start or finish digging: see {@link #onEntityClick()}. */
    public void onBlockClick() {
        if (strict() && entityClick && !blockClick) {
            violation("MultiTarget", "clicked an entity and a block in the same tick (one crosshair target per tick)");
        }
        blockClick = acted = true;
    }

    /** Use item, release use, spear stab: an action of the mouse buttons that names no target. */
    public void onAction() {
        acted = true;
    }

    /**
     * Swap-to-offhand and drop are sent by their keys, which the client handles before the mouse buttons
     * (Minecraft.handleKeybinds). After an attack, a use or a dig of the same tick they are a swap made around it.
     */
    public void onSwapOrDrop(String what) {
        if (strict() && acted) violation("Order", what + " after an action in the same tick");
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
        if (p < phase) violation(p == PHASE_ACTION && bridgesLate() ? "Scaffold" : "Order", what + " after " + phaseName(phase) + " in the same tick");
        else phase = p;
    }

    private final java.util.ArrayDeque<Integer> lateUnderFeet = new java.util.ArrayDeque<>();

    /** A block clicked under the player's feet after this tick's movement went out (called before phase()). */
    public void blockClicked(double x, double y, double z) {
        var m = player.movement();
        if (phase <= PHASE_ACTION || y > m.lastY - 0.9 || Math.abs(x + 0.5 - m.lastX) > 2.6 || Math.abs(z + 0.5 - m.lastZ) > 2.6) return;
        lateUnderFeet.addLast(player.clientTicks());
        if (lateUnderFeet.size() > 8) lateUnderFeet.removeFirst();
    }

    /** Clicks and swings after the movement, three or more of them on blocks under the feet within ten seconds. */
    private boolean bridgesLate() {
        int now = player.clientTicks();
        lateUnderFeet.removeIf(t -> now - t > 200);
        return lateUnderFeet.size() >= 3 && now - lateUnderFeet.peekLast() <= 2;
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

    /**
     * A second movement packet in one tick. Returns true when the earlier one should be dropped: only the last
     * is simulated, so anything the earlier one claimed (a hop for a critical hit, a ground flag that clears
     * fall distance, a look for a placement) would reach the server unchecked.
     */
    public boolean duplicateMove() {
        if (!strict()) return false;
        extraMoves++;
        return true;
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
        if (start) sprintStart();
    }

    /**
     * The client starts sprinting in two places only (LocalPlayer.aiStep): the sprint key is down, or forward is
     * pressed again within the sprint window (at most 10 ticks) of an earlier press. Both show in the input
     * packets, which a tick sends before its sprint command. The third way is the server setting the sprint flag
     * on the player's own entity data, which the client then reports back.
     */
    private void sprintStart() {
        if (!strict() || partialTick || sprintQuiet > 0 || serverSprintPending > 0
                || player.clientTicks() <= serverSprintUntil || player.vehicleId() >= 0 || !player.vehicleSettled()) return;
        var m = player.movement();
        boolean forward = m.kForward && !m.kBackward;
        boolean doubleTap = forward && (forwardHistory & 1) == 0 && (forwardHistory & 0x1FFE) != 0;
        if (!m.kSprint && !doubleTap) violation("Sprint", "started sprinting without the sprint key or a double tap of forward");
    }

    /** The server wrote the sprint flag into the player's own entity data. */
    public void serverSprintSent() {
        serverSprintPending++;
    }

    /** The client has read that entity data. */
    public void serverSprintApplied() {
        if (serverSprintPending > 0) serverSprintPending--;
        serverSprintUntil = player.clientTicks() + 3;
    }

    /**
     * End of the packets handled as one tick. A tick that was cut in two (a stalled connection is forwarded
     * after a second) has no input history that can be trusted for its second half.
     */
    public void endTick(boolean complete) {
        if (!complete) {
            partialTick = true;
            return;
        }
        partialTick = false;
        var m = player.movement();
        forwardHistory = (forwardHistory << 1) | (m.kForward && !m.kBackward ? 1 : 0);
        if (sprintQuiet > 0) sprintQuiet--;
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
        if (t.hasPos && sentKnown && reminder < 19 && extraMoves == 0) {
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

    // the looks of the last 30 s, to tell when a held item use was really clicked
    private static final int LOOKS = 600;
    private final float[] lookYaw = new float[LOOKS], lookPitch = new float[LOOKS];
    private int looks;

    /**
     * An item use carries the look of the tick it was clicked in, and the movement packet of that tick follows it.
     * A look from many ticks ago, while the movement of all the ticks since came through, means the use was held back
     * on its own; lag holds everything. Returns true if it was judged (and flagged) as that.
     */
    public boolean heldUse(float useYaw, float usePitch) {
        // silent aim: the camera stays put while the sent look turns, so use after use carries the very same old look
        boolean sameAsLastUse = staleUses > 0 && useYaw == staleUseYaw && usePitch == staleUsePitch;
        for (int back = 3; back <= Math.min(looks, LOOKS); back++) {
            int i = Math.floorMod(looks - back, LOOKS);
            if (lookYaw[i] != useYaw || lookPitch[i] != usePitch) continue;
            if (sameAsLastUse) {
                staleUses++;
                violation("SilentAim", String.format(Locale.ROOT, "item used %d times with the same look from %.1f s ago while"
                        + " the look it sent kept turning: it aims without moving the camera", staleUses, (back - 1) / 20.0));
            } else {
                staleUses = 1;
                staleUseYaw = useYaw;
                staleUsePitch = usePitch;
                violation("DelayPackets", String.format(Locale.ROOT, "item use carried the look from %.1f s ago while newer looks"
                        + " came through (a held-back use, or aim that does not move the camera)", (back - 1) / 20.0));
            }
            return true;
        }
        return false;
    }

    // the look of the last item use that carried an old look (see heldUse)
    private float staleUseYaw, staleUsePitch;
    private int staleUses;

    /** End of every client tick, after {@link #heldUse}. */
    public void look(float yaw, float pitch) {
        int i = looks % LOOKS;
        lookYaw[i] = yaw;
        lookPitch[i] = pitch;
        if (++looks >= 2 * LOOKS) looks -= LOOKS;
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
        if (player.cameraElsewhere() || player.dead()) { // a dead player is gone on its own client after a second
            reminder = 0; // sendPosition only runs while the player is its own camera
            return;
        }
        reminder++;
        if (reminder >= 20) {
            var m = player.movement();
            if (strict() && (blinkedRecently() || m.kForward ^ m.kBackward || m.kLeft ^ m.kRight || m.kJump)) {
                // The client runs its ticks and the player holds the movement keys, yet no position comes, not even
                // the one vanilla sends every second when it cannot move: the movement is held back. The player is
                // put back now, while it happens, so there is nothing to gain from releasing it later.
                blinkTick = player.clientTicks();
                if (flag("Blink", 1.0, "held back its movement: no position for " + reminder + " ticks")) m.requestSetback();
            } else if (strict()) {
                violation("NoReminder", "no position packet for " + reminder + " ticks (freecam or blink)");
            }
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
        forwardHistory = 0;
        sprintQuiet = 20;
        lastSequence = -1;
        reminder = 0;
    }

    // ------------------------------------------------------------------------------------------
    // other invariants
    // ------------------------------------------------------------------------------------------

    /**
     * Predicted block actions carry a strictly increasing sequence number (per client level), given out as they are
     * sent. The connection keeps every packet in order, so lag makes them late but never swaps two of them: an older
     * number after a newer one means the client itself held the older click back.
     */
    public void sequence(int seq, String what) { sequence(seq, what, null); }

    private Object lastHand;
    private int lastSequenceTick;

    /** {@code hand}: which hand clicked, or null for mining. */
    public void sequence(int seq, String what, Object hand) {
        if (seq <= 0) return; // ABORT and other unpredicted actions use 0
        if (judged() && seq <= lastSequence) {
            if (seq == lastSequence) violation("Sequence", what + " sequence " + seq + " sent twice");
            else if (seq == lastSequence - 1 && hand != null && lastHand != null && hand != lastHand && lastSequenceTick == player.clientTicks()) {
                // the second click was made inside the first one: a module that lets the other hand click along
                violation("OffhandInteract", "both hands clicked at once, the second before the first (" + seq + " after " + lastSequence + ")");
            } else violation("DelayPackets", what + " held back: click " + seq + " arrived after click " + lastSequence
                    + " (lag keeps clicks in order)");
        }
        lastSequence = Math.max(lastSequence, seq);
        lastHand = hand;
        lastSequenceTick = player.clientTicks();
    }

    public void illegalFly() { violation("Fly", "started flying without permission"); }

    private final java.util.ArrayDeque<Long> fullBooks = new java.util.ArrayDeque<>();

    /**
     * Book bots (spam, chunk-ban or lag books) fill many full pages, often with random characters from all over
     * Unicode, book after book. A person types a page at a time: several thousand characters in one edit, or
     * a stream of full books, cannot be typed. Returns true when the book must not be written (the packet is
     * dropped): block-book-bots, on by default.
     */
    public boolean onEditBook(java.util.List<String> pages, boolean signing) {
        int chars = 0, wide = 0;
        for (String page : pages) {
            chars += page.length();
            for (int i = 0; i < page.length(); i++) if (page.charAt(i) > 0x7FF) wide++;
        }
        long now = System.nanoTime();
        while (!fullBooks.isEmpty() && now - fullBooks.peekFirst() > 60_000_000_000L) fullBooks.pollFirst();
        boolean full = chars >= 4000 || pages.size() >= 50 && chars >= 2000;
        if (full) fullBooks.addLast(now);
        String what = String.format(java.util.Locale.ROOT, "%s a book: %d pages, %d characters", signing ? "signed" : "edited", pages.size(), chars);
        if (chars >= 400 && wide * 2 > chars) {
            return bookBot(what + ", " + (100 * wide / chars) + "% random wide characters");
        } else if (fullBooks.size() >= 2) {
            return bookBot(what + " (" + fullBooks.size() + " full books in a minute)");
        }
        return false;
    }

    /** What a book says does not depend on the client's version or movement: judged for every Java client. */
    private boolean bookBot(String details) {
        return active() && flag("BookBot", 1.0, details) && config().bool("block-book-bots", true);
    }

    public void unknownTeleport(int id) { violation("Teleport", "accepted unknown teleport " + id); }

    public void sameSlot() { violation("Slot", "selected the already selected hotbar slot"); }

    public void invalidSlot(int slot) { violation("Slot", "hotbar slot " + slot); }

    public void inputMismatch(String reported, String actual) {
        if (!judged()) return;
        buffer += 1;
        if (buffer > 3) {
            flag(actual.contains(" sprint") && !reported.contains(" sprint") ? "AntiHunger"
                    : actual.contains(" jump") && !reported.contains(" jump") ? "AutoJump" : "Input", 0.5, "reported " + reported + " but moved like " + actual);
            buffer = 2;
        }
    }

    public void impossible(String type, String details) { violation(type, details); }

    /** Not a judgement of the client: the connection is closed whoever it is. */
    private long lastTimeoutCheck;

    public void flood(String what) {
        flag("Flood", 5.0, what + ", connection closed");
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
        // judged once a second (the heartbeat runs every server tick): three slow checks are three seconds
        long now = System.nanoTime();
        if (now - lastTimeoutCheck < 1_000_000_000L) return;
        lastTimeoutCheck = now;
        long oldest = player.latency().oldestPendingMillis();
        // The round trip is measured with our own pings, which a pong-holder controls: it may widen the limit
        // for a truly slow connection, but never past one and a half times the configured limit.
        double base = config().num("max-transaction-delay-ms", 8000);
        long limit = (long) Math.max(base, Math.min(player.latency().rttMillis() * 4 + 1500, base * 1.5));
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
