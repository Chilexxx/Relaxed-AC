package dev.relaxedac.common.cortex;

/**
 * One block broken by the player in survival/adventure (not creative, not player-placed blocks when
 * the platform knows them).
 *
 * @param nanoTime          {@link System#nanoTime()} when the break completed
 * @param world             world identity (name or UUID string); sessions never span worlds
 * @param dimension         dimension type
 * @param x                 block x
 * @param y                 block y
 * @param z                 block z
 * @param blockClass        {@link BlockClass} of the broken block (base code)
 * @param faces             6 face-neighbour codes from {@link BlockClass#describeFaces}, taken before removal
 * @param digStartNanos     nanoTime the player started digging this block (START_DESTROY), or -1
 * @param centerAngleError  degrees between the player's look vector and the eye→block-centre vector when
 *                          digging started; {@code NaN} if unknown
 */
public record BlockBreak(long nanoTime, String world, Dimension dimension, int x, int y, int z, int blockClass,
                         int[] faces, long digStartNanos, float centerAngleError) {
    public BlockBreak {
        if (world == null) world = "";
        if (dimension == null) dimension = Dimension.OTHER;
        if (faces == null || faces.length != 6) faces = new int[6];
    }
}
