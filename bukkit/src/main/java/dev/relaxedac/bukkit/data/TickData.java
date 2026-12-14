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
    /** The hotbar slot held before the first slot change of this tick (-1: none changed). */
    public int slotFrom = -1;
    public boolean swung;
    public int digPackets;
    public int placePackets;
    public int clicks;
    public boolean inventoryClick;
    /** RELEASE_USE_ITEM with a Riptide trident (the launch happens only in water or rain: both are tried). */
    public boolean riptideRelease;
    /** Rotation carried by a UseItem packet (must equal the player's rotation). */
    public boolean hasUseRotation;
    public float useYaw, usePitch;
    /** Entities attacked this tick, in order. */
    public final it.unimi.dsi.fastutil.ints.IntArrayList attacked = new it.unimi.dsi.fastutil.ints.IntArrayList(2);
    public int interacted = -1;
    public net.minecraft.world.phys.Vec3 interactLocation;

    public void reset() {
        hasMove = hasPos = hasRot = false;
        startFallFlying = false;
        flyingToggle = -1;
        attacks = 0;
        usedItem = releasedItem = slotChanged = swung = false;
        slotFrom = -1;
        digPackets = placePackets = clicks = 0;
        inventoryClick = false;
        riptideRelease = false;
        hasUseRotation = false;
        attacked.clear();
        interacted = -1;
        interactLocation = null;
    }
}
