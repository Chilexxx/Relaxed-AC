package dev.relaxedac.bukkit.platform;

import org.bukkit.Location;
import org.bukkit.entity.Entity;

/**
 * Scheduler abstraction over the Bukkit main-thread scheduler and Folia's region/entity schedulers.
 * Relaxed AC does almost all of its work on Netty threads and its own worker pool; this is only used
 * for the few operations that must touch the world (setbacks, kicks, world probes).
 */
public interface TaskScheduler {
    /** Runs on the thread that owns the entity (main thread on Paper/Spigot, entity region on Folia). */
    void runAtEntity(Entity entity, Runnable task);

    /** Runs on the thread that owns the location (main thread, or the region on Folia). */
    void runAtLocation(Location location, Runnable task);

    /** Runs on the thread that owns the location after a delay in ticks. */
    void runAtLocationLater(Location location, Runnable task, long delayTicks);

    /** Runs on the global thread (main thread, or Folia's global region). */
    void runGlobal(Runnable task);

    /** Repeating task on the global thread. */
    Cancellable repeatGlobal(Runnable task, long delayTicks, long periodTicks);

    /** Teleports an entity using whichever API the platform requires. */
    void teleport(Entity entity, Location location);

    boolean isFolia();

    interface Cancellable {
        void cancel();
    }
}
