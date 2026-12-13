package dev.relaxedac.common.cortex;

/**
 * World access supplied by the platform. Implementations run on the thread that owns the blocks
 * (main thread on Paper, the owning region thread on Folia) and must never load or generate chunks:
 * return {@link BlockClass#UNKNOWN} for anything not loaded or not owned by the current thread.
 */
@FunctionalInterface
public interface BlockProbe {
    /** Base {@link BlockClass} code of the block at the position (no {@link BlockClass#EXPOSED} flag). */
    int classify(int x, int y, int z);

    /**
     * Id of the biome at the position (or of a group of biomes that generate ores alike), or -1 if unknown. Alternatives in another one than the
     * real dig are not comparable (badlands gold, mountain emeralds), so the x-ray test rejects them.
     */
    default int biome(int x, int y, int z) {
        return -1;
    }
}
