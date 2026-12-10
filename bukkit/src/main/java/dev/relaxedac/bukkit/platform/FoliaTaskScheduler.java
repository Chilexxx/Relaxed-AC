package dev.relaxedac.bukkit.platform;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Consumer;

/**
 * Folia region-threaded scheduling, bound reflectively so the plugin compiles against the plain
 * Spigot API and still runs on Folia.
 */
public final class FoliaTaskScheduler implements TaskScheduler {
    private final Plugin plugin;
    private final Object globalScheduler;
    private final Object regionScheduler;
    private final MethodHandle globalExecute;    // (GlobalRegionScheduler, Plugin, Runnable)
    private final MethodHandle globalRepeat;     // (GlobalRegionScheduler, Plugin, Consumer, long, long) -> ScheduledTask
    private final MethodHandle regionExecute;    // (RegionScheduler, Plugin, Location, Runnable)
    private final MethodHandle regionDelayed;    // (RegionScheduler, Plugin, Location, Consumer, long) -> ScheduledTask
    private final MethodHandle entityGetScheduler; // (Entity) -> EntityScheduler
    private final MethodHandle entityExecute;    // (EntityScheduler, Plugin, Runnable, Runnable, long) -> boolean
    private final MethodHandle taskCancel;       // (ScheduledTask) -> CancelledState
    private final MethodHandle teleportAsync;    // (Entity, Location) -> CompletableFuture

    public FoliaTaskScheduler(Plugin plugin) throws ReflectiveOperationException {
        this.plugin = plugin;
        MethodHandles.Lookup l = MethodHandles.publicLookup();
        Server server = Bukkit.getServer();
        Class<?> globalCls = Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler");
        Class<?> regionCls = Class.forName("io.papermc.paper.threadedregions.scheduler.RegionScheduler");
        Class<?> entitySchedCls = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
        Class<?> taskCls = Class.forName("io.papermc.paper.threadedregions.scheduler.ScheduledTask");
        this.globalScheduler = server.getClass().getMethod("getGlobalRegionScheduler").invoke(server);
        this.regionScheduler = server.getClass().getMethod("getRegionScheduler").invoke(server);
        this.globalExecute = l.findVirtual(globalCls, "execute", MethodType.methodType(void.class, Plugin.class, Runnable.class));
        this.globalRepeat = l.findVirtual(globalCls, "runAtFixedRate",
                MethodType.methodType(taskCls, Plugin.class, Consumer.class, long.class, long.class));
        this.regionExecute = l.findVirtual(regionCls, "execute", MethodType.methodType(void.class, Plugin.class, Location.class, Runnable.class));
        this.regionDelayed = l.findVirtual(regionCls, "runDelayed",
                MethodType.methodType(taskCls, Plugin.class, Location.class, Consumer.class, long.class));
        this.entityGetScheduler = l.findVirtual(Entity.class, "getScheduler", MethodType.methodType(entitySchedCls));
        this.entityExecute = l.findVirtual(entitySchedCls, "execute",
                MethodType.methodType(boolean.class, Plugin.class, Runnable.class, Runnable.class, long.class));
        this.taskCancel = l.findVirtual(taskCls, "cancel", MethodType.methodType(Class.forName(taskCls.getName() + "$CancelledState")));
        this.teleportAsync = l.findVirtual(Entity.class, "teleportAsync",
                MethodType.methodType(java.util.concurrent.CompletableFuture.class, Location.class));
    }

    public static boolean detect() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @Override
    public void runAtEntity(Entity entity, Runnable task) {
        try {
            Object sched = entityGetScheduler.invoke(entity);
            entityExecute.invoke(sched, plugin, task, (Runnable) () -> { }, 1L);
        } catch (Throwable t) {
            plugin.getLogger().warning("Folia entity schedule failed: " + t);
        }
    }

    @Override
    public void runAtLocation(Location location, Runnable task) {
        try {
            regionExecute.invoke(regionScheduler, plugin, location, task);
        } catch (Throwable t) {
            plugin.getLogger().warning("Folia region schedule failed: " + t);
        }
    }

    @Override
    public void runAtLocationLater(Location location, Runnable task, long delayTicks) {
        try {
            Consumer<Object> c = ignored -> task.run();
            regionDelayed.invoke(regionScheduler, plugin, location, c, Math.max(1, delayTicks));
        } catch (Throwable t) {
            plugin.getLogger().warning("Folia delayed region schedule failed: " + t);
        }
    }

    @Override
    public void runGlobal(Runnable task) {
        try {
            globalExecute.invoke(globalScheduler, plugin, task);
        } catch (Throwable t) {
            plugin.getLogger().warning("Folia global schedule failed: " + t);
        }
    }

    @Override
    public Cancellable repeatGlobal(Runnable task, long delayTicks, long periodTicks) {
        try {
            Consumer<Object> c = ignored -> task.run();
            Object scheduled = globalRepeat.invoke(globalScheduler, plugin, c, Math.max(1, delayTicks), Math.max(1, periodTicks));
            return () -> {
                try {
                    taskCancel.invoke(scheduled);
                } catch (Throwable ignored) {
                    // best effort
                }
            };
        } catch (Throwable t) {
            throw new IllegalStateException("Folia repeat schedule failed", t);
        }
    }

    @Override
    public void teleport(Entity entity, Location location) {
        try {
            teleportAsync.invoke(entity, location);
        } catch (Throwable t) {
            plugin.getLogger().warning("Folia teleport failed: " + t);
        }
    }

    @Override
    public boolean isFolia() { return true; }
}
