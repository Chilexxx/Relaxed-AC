package dev.relaxedac.bukkit.data;

/** Everything the client told us during one client tick (between two ClientTickEnd packets). */
public final class TickData {
    public boolean hasMove;
    public boolean hasPos;
    public boolean hasRot;
    public double x, y, z;
    public float yaw, pitch;
    public boolean onGround;
    public boolean horizontalCollision;

    public boolean startFallFlying;
    public int flyingToggle = -1; // -1 none, 0 stopped, 1 started
    public int attacks;
    public boolean usedItem;
    public boolean releasedItem;
    public boolean slotChanged;
    public boolean swung;
    public int digPackets;
    public int placePackets;
    public int clicks;
    public boolean inventoryClick;

    public void reset() {
        hasMove = hasPos = hasRot = false;
        startFallFlying = false;
        flyingToggle = -1;
        attacks = 0;
        usedItem = releasedItem = slotChanged = swung = false;
        digPackets = placePackets = clicks = 0;
        inventoryClick = false;
    }
}
