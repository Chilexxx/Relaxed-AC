package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.common.cortex.BlockClass;
import dev.relaxedac.common.cortex.BlockProbe;
import dev.relaxedac.common.cortex.Dimension;
import dev.relaxedac.common.cortex.XrayTrialPlan;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

import java.util.EnumMap;
import java.util.Map;

/**
 * Runs Cortex x-ray counterfactual probes against the real server world (not the player's replica, so
 * anti-xray obfuscation cannot fool it). Probing happens on the thread that owns the region, a little
 * every tick (bounded time budget), never loading chunks; the result is evaluated on the player's thread.
 */
public final class XrayService {
    private static final long BUDGET_NANOS = 1_000_000L; // 1 ms per tick per plan
    private final RelaxedAC plugin;
    private final Map<Material, Integer> classes = new EnumMap<>(Material.class);

    public XrayService(RelaxedAC plugin) {
        this.plugin = plugin;
        for (Material m : Material.values()) {
            if (m.isLegacy() || !m.isBlock()) continue;
            classes.put(m, BlockClass.fromKey(m.getKey().toString()));
        }
    }

    public int classify(Material m) {
        Integer c = classes.get(m);
        return c == null ? BlockClass.OTHER : c;
    }

    /** Block probe over a server world; must only be used on the thread owning the probed region. */
    public BlockProbe probe(World w) {
        return new BlockProbe() {
            @Override
            public int classify(int x, int y, int z) {
                if (y < w.getMinHeight() || y >= w.getMaxHeight()) return BlockClass.UNKNOWN;
                if (!w.isChunkLoaded(x >> 4, z >> 4)) return BlockClass.UNKNOWN;
                Block b = w.getBlockAt(x, y, z);
                return XrayService.this.classify(b.getType());
            }

            @Override
            public int biome(int x, int y, int z) {
                if (y < w.getMinHeight() || y >= w.getMaxHeight()) return -1;
                if (!w.isChunkLoaded(x >> 4, z >> 4)) return -1;
                try {
                    return w.getBiome(x, y, z).getKey().toString().hashCode() & 0x7FFFFFFF;
                } catch (Throwable t) {
                    return -1;
                }
            }
        };
    }

    public static Dimension dimension(World w) {
        return switch (w.getEnvironment()) {
            case NORMAL -> Dimension.OVERWORLD;
            case NETHER -> Dimension.NETHER;
            case THE_END -> Dimension.END;
            default -> Dimension.OTHER;
        };
    }

    /** Fills a plan over several ticks, then hands it to the player's thread for evaluation. */
    public void fill(RacPlayer p, XrayTrialPlan plan) {
        World w = Bukkit.getWorld(plan.world());
        if (w == null) return;
        Location anchor = new Location(w, plan.anchorX(), 64, plan.anchorZ());
        BlockProbe probe = probe(w);
        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            boolean done;
            try {
                done = plan.fill(probe, BUDGET_NANOS);
            } catch (Throwable t) {
                plugin.debugError(p.name, t);
                return;
            }
            if (done) p.execute(() -> p.cortex().evaluate(plan));
            else plugin.scheduler().runAtLocationLater(anchor, step[0], 1);
        };
        plugin.scheduler().runAtLocation(anchor, step[0]);
    }
}
