package dev.relaxedac.bukkit.replay;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.data.RacPlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerDropItemEvent;

/** Feeds what players really changed in the world (after every other plugin had its say) into their replay recorder. */
public final class ReplayEvents implements Listener {
    private final RelaxedAC plugin;

    public ReplayEvents(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    private ReplayRecorder recorder(Player p) {
        if (plugin.replays() == null || !plugin.replays().recording()) return null;
        RacPlayer rp = plugin.player(p.getUniqueId());
        return rp == null ? null : rp.replay;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent e) {
        ReplayRecorder r = recorder(e.getPlayer());
        if (r == null) return;
        Block b = e.getBlockPlaced();
        r.event(ReplayRecorder.EV_PLACE, b.getX(), b.getY(), b.getZ(), b.getBlockData().getAsString(),
                e.getBlockReplacedState().getBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent e) {
        ReplayRecorder r = recorder(e.getPlayer());
        if (r == null) return;
        Block b = e.getBlock();
        r.event(ReplayRecorder.EV_BREAK, b.getX(), b.getY(), b.getZ(), "minecraft:air", b.getBlockData().getAsString());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dig(BlockDamageEvent e) {
        ReplayRecorder r = recorder(e.getPlayer());
        if (r == null) return;
        Block b = e.getBlock();
        r.event(ReplayRecorder.EV_DIG, b.getX(), b.getY(), b.getZ(), "", "");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void digAbort(BlockDamageAbortEvent e) {
        ReplayRecorder r = recorder(e.getPlayer());
        if (r == null) return;
        Block b = e.getBlock();
        r.event(ReplayRecorder.EV_ABORT, b.getX(), b.getY(), b.getZ(), "", "");
    }

    /** A staff member leaving during a replay is put back where it stood (the free camera never moved it). */
    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent e) {
        if (plugin.replayViewer() != null) plugin.replayViewer().stop(e.getPlayer().getUniqueId(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent e) {
        ReplayRecorder r = recorder(e.getPlayer());
        if (r == null) return;
        var l = e.getPlayer().getLocation();
        r.event(ReplayRecorder.EV_DROP, l.getBlockX(), l.getBlockY(), l.getBlockZ(),
                e.getItemDrop().getItemStack().getType().getKey().toString(), "");
    }
}
