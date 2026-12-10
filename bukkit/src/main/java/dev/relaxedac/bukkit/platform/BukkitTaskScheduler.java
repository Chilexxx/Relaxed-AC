package dev.relaxedac.bukkit.platform;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.event.player.PlayerTeleportEvent;

/** Paper / Spigot / Purpur: everything world-related runs on the main thread. */
public final class BukkitTaskScheduler implements TaskScheduler {
    private final Plugin plugin;

    public BukkitTaskScheduler(Plugin plugin) {
        this.plugin = plugin;
    }

    private void run(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    @Override
    public void runAtEntity(Entity entity, Runnable task) { run(task); }

    @Override
    public void runAtLocation(Location location, Runnable task) { run(task); }

    @Override
    public void runAtLocationLater(Location location, Runnable task, long delayTicks) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTaskLater(plugin, task, Math.max(1, delayTicks));
    }

    @Override
    public void runGlobal(Runnable task) { run(task); }

    @Override
    public Cancellable repeatGlobal(Runnable task, long delayTicks, long periodTicks) {
        BukkitTask t = Bukkit.getScheduler().runTaskTimer(plugin, task, Math.max(1, delayTicks), Math.max(1, periodTicks));
        return t::cancel;
    }

    @Override
    public void teleport(Entity entity, Location location) {
        runAtEntity(entity, () -> entity.teleport(location, PlayerTeleportEvent.TeleportCause.PLUGIN));
    }

    @Override
    public boolean isFolia() { return false; }
}
