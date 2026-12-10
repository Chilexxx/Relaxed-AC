package dev.relaxedac.common.cortex;

/**
 * A world interaction, for the freecam / ESP analysis.
 *
 * @param nanoTime        {@link System#nanoTime()}
 * @param kind            what was done
 * @param lineOfSight     true if <b>any</b> of several points of the target (centre, face centres, corners)
 *                        is visible from the server-side eye position, ignoring transparent blocks
 *                        (glass, leaves, fences …). Be generous: false only when clearly occluded.
 * @param angleError      degrees between the rotation the player sent and the eye→target-centre vector
 * @param distance        eye→target distance in blocks
 * @param bodyStationary  the player's server-side position has not changed for &ge; 20 ticks
 * @param targetHidden    (containers/spawners) the target was not visible from any position the player
 *                        occupied during the previous 60 s; false if unknown
 */
public record Interaction(long nanoTime, Kind kind, boolean lineOfSight, double angleError, double distance,
                          boolean bodyStationary, boolean targetHidden) {
    public enum Kind {
        BLOCK_BREAK_START, BLOCK_PLACE, CONTAINER_OPEN, ENTITY_ATTACK, ENTITY_INTERACT, BLOCK_USE
    }

    public Interaction {
        if (kind == null) kind = Kind.BLOCK_USE;
    }
}
