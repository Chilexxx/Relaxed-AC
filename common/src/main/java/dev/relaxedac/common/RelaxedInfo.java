package dev.relaxedac.common;

/** Static product information shared by every platform module. */
public final class RelaxedInfo {
    public static final String NAME = "Relaxed AC";
    public static final String VERSION = "1.0.0";
    /** Plugin-message channel used between the Velocity proxy and backend servers. */
    public static final String CHANNEL = "relaxedac:net";

    private RelaxedInfo() {
    }
}
