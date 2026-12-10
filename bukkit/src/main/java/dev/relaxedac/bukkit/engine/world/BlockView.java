package dev.relaxedac.bukkit.engine.world;

/** Read access to block state ids. Returns {@link #UNLOADED} for chunks the client does not have. */
@FunctionalInterface
public interface BlockView {
    int UNLOADED = -2;

    int state(int x, int y, int z);
}
