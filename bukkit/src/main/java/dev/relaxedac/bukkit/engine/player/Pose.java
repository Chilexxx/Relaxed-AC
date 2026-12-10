package dev.relaxedac.bukkit.engine.player;

/** Player poses with vanilla {@code Avatar.POSES} dimensions (before the SCALE attribute). */
public enum Pose {
    STANDING(0.6F, 1.8F, 1.62F),
    CROUCHING(0.6F, 1.5F, 1.27F),
    SWIMMING(0.6F, 0.6F, 0.4F),
    FALL_FLYING(0.6F, 0.6F, 0.4F),
    SPIN_ATTACK(0.6F, 0.6F, 0.4F),
    SLEEPING(0.2F, 0.2F, 0.2F);

    public final float width;
    public final float height;
    public final float eyeHeight;

    Pose(float width, float height, float eyeHeight) {
        this.width = width;
        this.height = height;
        this.eyeHeight = eyeHeight;
    }

    public float width(float scale) { return width * scale; }
    public float height(float scale) { return height * scale; }
    public float eye(float scale) { return eyeHeight * scale; }

    /** Maps a vanilla pose name; null for poses the player simulation does not use. */
    public static Pose fromVanilla(String name) {
        for (Pose p : values()) if (p.name().equals(name)) return p;
        return null;
    }
}
