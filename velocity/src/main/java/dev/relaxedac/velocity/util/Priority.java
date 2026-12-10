package dev.relaxedac.velocity.util;

/**
 * Event handler priorities for {@code @Subscribe(priority = ...)} (higher runs earlier; 0 means
 * "normal"). Mirror the values Velocity uses for the deprecated {@code PostOrder} constants.
 */
public final class Priority {
    public static final short FIRST = 32_000;
    public static final short EARLY = 16_000;
    public static final short LAST = -32_000;

    private Priority() {
    }
}
