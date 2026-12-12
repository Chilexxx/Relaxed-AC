package dev.relaxedac.common.cortex;

/** Cortex detectors. {@link #type} is the alert "type" shown next to the check name "Cortex". */
public enum Detector {
    XRAY("Xray"),
    AUTO_CLICKER("AutoClicker"),
    AIM("Aim"),
    AUTO_FISH("AutoFish"),
    BOT("Bot"),
    EDGE_JUMP("EdgeJump"),
    FREECAM("Freecam"),
    KILL_AURA("KillAura"),
    CRYSTAL_AURA("CrystalAura");

    public static final int COUNT = values().length;
    private static final Detector[] VALUES = values();

    public final String type;

    Detector(String type) {
        this.type = type;
    }

    public static Detector byOrdinal(int i) {
        return VALUES[i];
    }

    /** Key used in {@code checkVl} maps of the network profile, e.g. {@code Cortex.Xray}. */
    public String vlKey() {
        return "Cortex." + type;
    }
}
