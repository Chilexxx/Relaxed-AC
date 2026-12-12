package dev.relaxedac.bukkit.check.world;

/**
 * Scaffolds of Bedrock players. A Bedrock player may put a block in front of the one they stand on without aiming at
 * it, and on a touch screen taps anywhere, so a click beside the crosshair means nothing by itself. But somebody whose
 * other clicks all meet the crosshair has one, and then places against the sides of blocks with it as well.
 */
public final class BedrockAim {
    private static final double AIMED = 0.25, OFF = 0.4, BEHIND = 75;

    private double aimed, elsewhere, suspicion;
    private int lastTick;

    /** A click that says how this player aims: digging, or a block put on top of another. */
    public void click(double offRay) {
        if (offRay < AIMED) aimed++;
        else elsewhere++;
        if (aimed + elsewhere > 200) {
            aimed /= 2;
            elsewhere /= 2;
        }
    }

    private double blindHits;
    private int lastHitTick;

    /**
     * A hit on a mob {@code angle} degrees away from the look. A finger on a screen only reaches what is on the screen,
     * somebody with a crosshair only what is near it. True when it keeps happening.
     */
    public boolean hit(double angle, int tick) {
        blindHits = Math.max(0, blindHits - (tick - lastHitTick) / 200.0);
        lastHitTick = tick;
        if (angle > BEHIND || angle > 20 && hasCrosshair()) blindHits++;
        else if (angle < 8) blindHits = Math.max(0, blindHits - 0.5);
        if (blindHits < 4 || angle < 20) return false;
        blindHits = 3.5;
        return true;
    }

    /** Plays with a mouse or a controller, which always aim with the crosshair. */
    public volatile boolean pointer;

    /** Known from the input device, or learned from the clicks; clicks that say otherwise win over the device. */
    public boolean hasCrosshair() {
        if (pointer && aimed + elsewhere < 10) return elsewhere < 3 || aimed >= 4 * elsewhere;
        return aimed >= 10 && aimed >= 4 * elsewhere || pointer && aimed >= 4 * elsewhere;
    }

    /**
     * A block placed against the side of another. {@code offRay}: how far the click is from the line of sight in blocks,
     * {@code angle}: between the look and the nearest part of the clicked block, {@code reachAround}: it went where the
     * game itself puts a block without aiming. True when there were too many that nobody can have made by hand.
     */
    public boolean side(double offRay, double angle, boolean reachAround, int tick) {
        suspicion = Math.max(0, suspicion - (tick - lastTick) / 100.0);
        lastTick = tick;
        boolean behind = angle > BEHIND; // not on the screen at all
        if (behind || offRay > OFF && !reachAround && hasCrosshair()) suspicion++;
        else if (offRay < AIMED) suspicion = Math.max(0, suspicion - 1);
        else return false;
        if (suspicion < 4) return false;
        suspicion = 3.5;
        return true;
    }
}
