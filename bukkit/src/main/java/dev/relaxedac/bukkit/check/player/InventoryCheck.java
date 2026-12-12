package dev.relaxedac.bukkit.check.player;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.inventory.ContainerInput;

/**
 * Screens (inventory, containers, sign editors) and everything a vanilla client cannot do while one is
 * open. When a screen opens the client releases every key ({@code KeyMapping.releaseAll}) and stops
 * running {@code handleKeybinds}, so with a screen open it cannot walk, jump, sprint, attack, mine,
 * place, use items, change hotbar slot, drop, swap hands or type chat/commands.
 * <p>
 * Screen state:
 * <ul>
 *   <li>server-opened containers and sign editors: open once the client confirmed it received the
 *   open packet (transaction), closed when the client sends a close or confirms the server's close;</li>
 *   <li>the player's own inventory sends nothing when opened, so a click in container 0 proves it is
 *   open; only a close packet (or a server close) ends it. Acting without that close is X-Carry or
 *   InventoryMove.</li>
 * </ul>
 * Compatible with ClientGuard's sign probe (editor opened and closed in one bundle) and every plugin
 * that opens or closes menus: the model follows what the client was actually sent.
 */
public final class InventoryCheck extends Check {
    public enum Screen { NONE, PLAYER_INVENTORY, CONTAINER, SIGN }

    private Screen screen = Screen.NONE;
    private int containerId;
    private int openedAtTick;
    private boolean serverOpened;
    /** Container ids the server sent an open for (not yet answered, or still open). */
    private final IntOpenHashSet knownContainers = new IntOpenHashSet();
    /** Sign editors sent to the client that it has not answered yet. */
    private int signGrants;
    // what the client's player inventory holds outside the 36 storage slots (X-Carry)
    private final boolean[] craftGrid = new boolean[5];
    private boolean cursor;
    private boolean forceCloseRequested;

    private Input lastInput = Input.EMPTY;
    private int clicksThisTick;
    private int clicksThisSecond;
    private int quickMovesThisTick;
    private double lastScreenH;
    /** Shift-clicks of the tick being handled: the slots, and the kinds of item they moved. */
    private final IntOpenHashSet quickSlots = new IntOpenHashSet();
    private final java.util.Set<Object> quickItems = new java.util.HashSet<>();
    private long lastSweepNanos = Long.MIN_VALUE;
    private boolean sweepCounted, sweepFlagged, sweepAfterStall;

    public InventoryCheck(RacPlayer p) {
        super(p, "inventory", "player");
    }

    public Screen screen() { return screen; }
    public boolean open() { return screen != Screen.NONE; }

    /** True once the open screen is certain on the client and its key release reached us. */
    private boolean settled() {
        if (screen == Screen.NONE) return false;
        if (!serverOpened) return true; // inferred from the client's own click: it was already open
        return player.clientTicks() - openedAtTick >= 2;
    }

    // ------------------------------------------------------------------------------------------
    // server side (called when the client confirmed the packet)
    // ------------------------------------------------------------------------------------------

    public void onServerOpenSent(int id) { knownContainers.add(id); }

    public void onServerOpenConfirmed(int id) {
        screen = Screen.CONTAINER;
        containerId = id;
        serverOpened = true;
        openedAtTick = player.clientTicks();
    }

    public void onServerSignSent() { signGrants++; }

    public void onServerSignConfirmed() {
        screen = Screen.SIGN;
        serverOpened = true;
        openedAtTick = player.clientTicks();
    }

    /** ClientboundContainerClosePacket closes whatever screen the client has (any id). */
    public void onServerCloseConfirmed() {
        closeAll();
    }

    /** Death, respawn, world change. */
    public void reset() {
        closeAll();
        knownContainers.clear();
        signGrants = 0;
    }

    /**
     * A sign editor the client never answered (auto sign, no-sign-GUI): flagged once, then taken as closed. The
     * client plainly has no editor open, and keeping ours open made every later step and click flag (and cancelled
     * the clicks).
     */
    private boolean signSkipped() {
        if (screen != Screen.SIGN) return false;
        closeAll();
        return true;
    }

    private void closeAll() {
        if (screen == Screen.CONTAINER) knownContainers.remove(containerId);
        screen = Screen.NONE;
        serverOpened = false;
        cursor = false;
        java.util.Arrays.fill(craftGrid, false);
        forceCloseRequested = false;
    }

    /** Server-side view of the player inventory's crafting grid / cursor (container 0). */
    public void onServerSlot(int container, int slot, boolean empty) {
        if (container == 0 && slot >= 1 && slot <= 4) craftGrid[slot] = !empty;
    }

    public void onServerCursor(boolean empty) { cursor = !empty; }

    // ------------------------------------------------------------------------------------------
    // client packets
    // ------------------------------------------------------------------------------------------

    public void onClientClose(int id) {
        trace("close " + id);
        closeAll();
    }

    /** Returns false to drop the packet. */
    public boolean onClick(ServerboundContainerClickPacket click, TickData tick) {
        int id = click.containerId();
        // One mouse release in vanilla sends a whole batch in one frame: every slot of a drag (QUICK_CRAFT, one
        // packet per slot between the start and end packets) and every stack a shift-double-click moves
        // (QUICK_MOVE per slot). Those count as the one click they are; a QUICK_MOVE stealer is quickMoved's job.
        boolean batched = click.containerInput() == ContainerInput.QUICK_CRAFT
                ? (click.buttonNum() & 3) == 1
                : click.containerInput() == ContainerInput.QUICK_MOVE && quickMovesThisTick++ > 0;
        if (!batched) {
            clicksThisTick++;
            clicksThisSecond++;
        }
        boolean allow = true;
        trace("click " + id + " " + click.containerInput() + " slot=" + click.slotNum());
        if (screen == Screen.NONE) {
            if (id == 0) {
                screen = Screen.PLAYER_INVENTORY;
                containerId = 0;
                serverOpened = false;
                openedAtTick = player.clientTicks();
            } else if (!knownContainers.contains(id)) {
                violation("ClosedContainer", "clicked container " + id + " that is not open");
                allow = false;
            }
        } else if (screen == Screen.CONTAINER && id != containerId && knownContainers.contains(containerId)) {
            if (!knownContainers.contains(id)) {
                violation("WrongContainer", "clicked container " + id + " while " + containerId + " is open");
                allow = false;
            }
        } else if (screen == Screen.SIGN) {
            violation("SignClick", "clicked a container while editing a sign");
        }
        validateClick(click);
        // keys are released when a screen opens; holding them while clicking is InventoryMove
        if (settled() && player.strictMovement()) {
            String held = heldMovementKeys(lastInput);
            if (held != null) violation("Move", "clicked with " + held + " held");
            if (player.movement().sprinting) violation("Sprint", "clicked while sprinting");
        }
        // track the crafting grid and cursor as the client predicts them
        if (id == 0) {
            click.changedSlots().forEach((slot, stack) -> {
                if (slot >= 1 && slot <= 4) craftGrid[slot] = stack != HashedStack.EMPTY;
            });
        }
        cursor = click.carriedItem() != HashedStack.EMPTY;
        if (click.containerInput() == ContainerInput.QUICK_MOVE && player.strictMovement()) quickMoved(click);
        if (clicksThisTick > config().num("max-clicks-per-tick", 12)) {
            violation("ClickSpeed", clicksThisTick + " inventory clicks in one tick");
        }
        return allow;
    }

    /**
     * One mouse press shift-clicks one slot. The only thing that shift-clicks several slots at once is the double
     * click that gathers every stack of the item just moved, and that is one kind of item. Three slots holding
     * three different items in a single tick are three presses at three places within 50 ms: a chest stealer.
     * A client that froze sends everything it queued in one tick, so the first time only counts as a warning.
     */
    private void quickMoved(ServerboundContainerClickPacket click) {
        Object item = null;
        for (HashedStack stack : click.changedSlots().values()) {
            if (stack instanceof HashedStack.ActualItem actual) {
                item = actual.item().value();
                break;
            }
        }
        if (item == null) return; // nothing moved
        // the clicks a frozen client queued reach us after a silence as long as the freeze
        if (quickSlots.isEmpty()) sweepAfterStall = player.timer().millisSinceTick() >= 300;
        quickSlots.add(click.slotNum());
        quickItems.add(item);
        // Six places within one running tick is not a person at all, frozen screen or not: nobody aims six
        // blind clicks at six slots in the fraction of a second a stall without a silence could hide.
        if (!sweepFlagged && !sweepAfterStall && quickSlots.size() >= 6 && quickItems.size() >= 3) {
            sweepFlagged = true;
            lastSweepNanos = System.nanoTime();
            violation("Steal", "shift-clicked " + quickSlots.size() + " slots with " + quickItems.size() + " different items in one tick");
            return;
        }
        if (sweepCounted || quickSlots.size() < 3 || quickItems.size() < 3) return;
        sweepCounted = true;
        long now = System.nanoTime();
        boolean again = lastSweepNanos != Long.MIN_VALUE && now - lastSweepNanos < 300_000_000_000L;
        lastSweepNanos = now;
        if (again && !sweepFlagged) violation("Steal", "shift-clicked slots with " + quickItems.size() + " different items in one tick");
    }

    private void validateClick(ServerboundContainerClickPacket c) {
        ContainerInput type = c.containerInput();
        int b = c.buttonNum();
        boolean ok = switch (type) {
            case PICKUP, QUICK_MOVE, THROW -> b == 0 || b == 1;
            case SWAP -> (b >= 0 && b <= 8) || b == 40;
            case CLONE -> b == 2 && player.compensated().env().instabuild;
            case PICKUP_ALL -> b == 0;
            case QUICK_CRAFT -> {
                int stage = b & 3, kind = (b >> 2) & 3;
                yield stage <= 2 && (kind == 0 || kind == 1 || (kind == 2 && player.compensated().env().instabuild));
            }
        };
        if (!ok) violation("ClickType", type + " with button " + b);
        if (c.slotNum() < -999 || (c.slotNum() < -1 && c.slotNum() != -999)) violation("ClickSlot", "slot " + c.slotNum());
    }

    public void onPlaceRecipe(int id) {
        if (screen == Screen.NONE && id == 0) {
            screen = Screen.PLAYER_INVENTORY;
            containerId = 0;
            serverOpened = false;
            openedAtTick = player.clientTicks();
        }
    }

    /** A sign edit can only answer a sign editor the server opened. Returns false to drop. */
    public boolean onSignUpdate() {
        if (signGrants <= 0) {
            violation("Sign", "sign text sent without a sign editor");
            return false;
        }
        signGrants--;
        if (screen == Screen.SIGN) closeAll();
        return true;
    }

    public void onInput(Input in) {
        if (settled() && player.strictMovement()) {
            String pressed = newlyPressed(lastInput, in);
            if (pressed != null) leftOpen("Move", "pressed " + pressed + " with " + describe() + " open");
        }
        lastInput = in;
    }

    /** An action that needs {@code handleKeybinds} (no screen open). Returns false to cancel it. */
    public boolean action(String what) {
        if (!settled()) return true;
        boolean xcarry = screen == Screen.PLAYER_INVENTORY && hasCarriedItems() && !player.compensated().env().instabuild;
        if (allowed(xcarry ? "X-Carry" : "Action") || player.bedrock() && (!active() || !typeApplies("Action"))) return true;
        violation(xcarry ? "X-Carry" : "Action", what + " with " + describe() + " open");
        if (signSkipped()) return true;
        if (xcarry && !forceCloseRequested) {
            forceCloseRequested = true;
            player.forceCloseInventory(); // the server closes the inventory: crafting grid items go back
        }
        return false;
    }

    /** Chat or a command typed while a container / sign editor is open. */
    public boolean chat(boolean command) {
        if (!settled()) return true;
        violation(command ? "Command" : "Chat", (command ? "command" : "chat message") + " sent with " + describe() + " open");
        return true; // never block chat: flag only
    }

    public void sprintStarted() {
        if (settled() && player.strictMovement()) leftOpen("Sprint", "started sprinting with " + describe() + " open");
    }

    /** Movement continued long after a screen opened (clients without input packets, e.g. via translators). */
    public void afterTick(TickData t) {
        clicksThisTick = 0;
        quickMovesThisTick = 0;
        if (!quickSlots.isEmpty()) {
            quickSlots.clear();
            quickItems.clear();
            sweepCounted = false;
            sweepFlagged = false;
        }
        if (!settled() || player.strictMovement() || !t.hasPos) return;
        double h = Math.hypot(t.x - player.movement().lastX, t.z - player.movement().lastZ);
        double prevH = lastScreenH;
        lastScreenH = h;
        // carried, not walked: gliding, a vehicle, knockback
        if (player.movement().body.fallFlying || player.vehicleId() >= 0 || player.recentlyKnockedBack()) return;
        if (player.clientTicks() - openedAtTick > 10) {
            // momentum (ice, a jump) only fades with the keys released; walking keeps the speed up
            if (h > 0.15 && h > prevH * 0.95) {
                buffer += 1;
                if (buffer > 10) {
                    violation("Move", String.format(java.util.Locale.ROOT, "moving %.2f b/t with %s open", h, describe()));
                    buffer = 5;
                }
            }
        }
    }

    public void everySecond() {
        if (clicksThisSecond > config().num("max-clicks-per-second", 60)) {
            violation("ClickSpeed", clicksThisSecond + " inventory clicks in one second");
        }
        clicksThisSecond = 0;
        buffer = Math.max(0, buffer - 1);
    }

    /**
     * Walking or sprinting while the screen is still open for us. For the player's own inventory that means the
     * client never sent its close: X-Carry (items kept in the crafting grid or on the cursor) or an inventory
     * walk. Named X-Carry when it holds items there, and the server closes the inventory at once: the items go
     * back and the open state matches the client again, instead of every later step flagging.
     */
    private void leftOpen(String type, String details) {
        if (screen == Screen.PLAYER_INVENTORY) {
            boolean survival = !player.compensated().env().instabuild;
            boolean grid = false;
            for (int i = 1; i <= 4; i++) grid |= craftGrid[i];
            // an item on the cursor exists only while the screen is open: that is walking with the inventory open,
            // not X-Carry (which closes the screen on the client and keeps the crafting grid)
            if (survival && cursor) {
                type = "InvWalk";
                details += " (holding an item on the cursor: inventory open)";
            } else if (survival && grid) {
                type = "X-Carry";
                details += " (items kept in the crafting grid)";
            } else {
                details += " (inventory never closed: X-Carry or inventory walk)";
            }
            if (allowed(type)) return;
            violation(type, details);
            if (!forceCloseRequested) {
                forceCloseRequested = true;
                player.forceCloseInventory();
            }
            return;
        }
        // a server-opened container (chest, furnace...) or sign editor: named so, not taken for the inventory
        if (screen == Screen.CONTAINER) type = "Container" + type;
        else if (screen == Screen.SIGN) type = "Sign" + type;
        violation(type, details);
        signSkipped();
    }

    private void trace(String what) {
        if (player.traced()) {
            player.plugin().getLogger().info("[trace-inv] " + player.name + " t=" + player.clientTicks() + " " + what
                    + " screen=" + screen + " carried=" + hasCarriedItems());
        }
    }

    private boolean hasCarriedItems() {
        if (cursor) return true;
        for (int i = 1; i <= 4; i++) if (craftGrid[i]) return true;
        return false;
    }

    private String describe() {
        return switch (screen) {
            case PLAYER_INVENTORY -> "inventory";
            case CONTAINER -> "container " + containerId;
            case SIGN -> "sign editor";
            default -> "nothing";
        };
    }

    private static String heldMovementKeys(Input in) {
        StringBuilder sb = new StringBuilder();
        if (in.forward()) sb.append("W");
        if (in.left()) sb.append("A");
        if (in.backward()) sb.append("S");
        if (in.right()) sb.append("D");
        if (in.jump()) sb.append(" jump");
        return sb.isEmpty() ? null : sb.toString().trim();
    }

    private static String newlyPressed(Input a, Input b) {
        StringBuilder sb = new StringBuilder();
        if (b.forward() && !a.forward()) sb.append("W");
        if (b.left() && !a.left()) sb.append("A");
        if (b.backward() && !a.backward()) sb.append("S");
        if (b.right() && !a.right()) sb.append("D");
        if (b.jump() && !a.jump()) sb.append(" jump");
        return sb.isEmpty() ? null : sb.toString().trim();
    }

    private void violation(String type, String details) {
        if (!active() || !player.settled()) return;
        flag(type, 1.0, details);
    }
}
