package dev.relaxedac.common.cortex;

/**
 * A jump from the ground, for the edge-jump (auto-parkour) analysis. Computed by the platform's
 * movement simulation in the tick the jump happened.
 *
 * @param nanoTime          {@link System#nanoTime()}
 * @param walkOffTicks      had the player NOT jumped, in how many ticks the player's box would have left
 *                          the supporting block(s) (0 = this very tick, i.e. the last possible tick;
 *                          1, 2 = later). Use 3 (or more) when no drop is within 3 ticks.
 * @param groundTicks       consecutive ticks on ground before this jump
 * @param edgeDistance      horizontal distance from the box to the edge in the movement direction (blocks)
 * @param horizontalSpeed   horizontal speed in blocks/tick at the jump
 * @param sneaking          sneaking (cannot walk off edges)
 */
public record JumpSample(long nanoTime, int walkOffTicks, int groundTicks, double edgeDistance,
                         double horizontalSpeed, boolean sneaking) {
}
