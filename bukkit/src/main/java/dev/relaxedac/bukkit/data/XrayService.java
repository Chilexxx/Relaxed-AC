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
                    return oreGroup(w.getBiome(x, y, z).getKey().getKey());
                } catch (Throwable t) {
                    return -1;
                }
            }
        };
    }

    /**
     * Biomes grouped by what they change in ore generation; within a group ores generate alike. Exact biomes
     * are too strict: deep down the biome is often a small cave biome no spot nearby shares.
     */
    static int oreGroup(String biome) {
        if (biome.contains("badlands")) return 1; // extra gold
        if (biome.equals("dripstone_caves")) return 2; // extra copper
        if (biome.equals("basalt_deltas")) return 3; // extra Nether gold and quartz
        return switch (biome) { // emerald ore only here
            case "jagged_peaks", "frozen_peaks", "stony_peaks", "snowy_slopes", "grove", "meadow", "cherry_grove",
                 "windswept_hills", "windswept_gravelly_hills", "windswept_forest" -> 4;
            default -> 0;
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

    private static final int MAX_LOAD_CHUNKS = 400;
    private static final java.lang.reflect.Method CHUNK_AT_ASYNC = chunkAtAsync();

    private static java.lang.reflect.Method chunkAtAsync() {
        try {
            return World.class.getMethod("getChunkAtAsync", int.class, int.class, boolean.class);
        } catch (NoSuchMethodException e) {
            return null; // Spigot: only synchronous loading, which would stall the server
        }
    }

    /**
     * Fills a plan over several ticks, then hands it to the player's thread for evaluation. By the time a
     * session is judged the player has often left (a /home after mining), so the chunks the comparison needs
     * are first loaded in the background (Paper/Folia) and held until the probing is done.
     */
    public void fill(RacPlayer p, XrayTrialPlan plan) {
        World w = Bukkit.getWorld(plan.world());
        if (w == null) return;
        Location anchor = new Location(w, plan.anchorX(), 64, plan.anchorZ());
        plugin.scheduler().runAtLocation(anchor, () -> load(p, plan, w, anchor));
    }

    /** On the thread owning the anchor: loads what the comparison needs, then probes. */
    private void load(RacPlayer p, XrayTrialPlan plan, World w, Location anchor) {
        java.util.Set<Long> need = CHUNK_AT_ASYNC == null ? java.util.Set.of() : unloadedChunks(w, plan);
        if (need.isEmpty() || need.size() > MAX_LOAD_CHUNKS) {
            probe(p, plan, w, anchor, java.util.List.of());
            return;
        }
        java.util.List<long[]> held = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.List<java.util.concurrent.CompletableFuture<?>> loads = new java.util.ArrayList<>();
        try {
            for (long k : need) {
                int cx = (int) (k >> 32), cz = (int) k;
                Object f = CHUNK_AT_ASYNC.invoke(w, cx, cz, false);
                if (!(f instanceof java.util.concurrent.CompletableFuture<?> cf)) continue;
                loads.add(cf.thenAccept(c -> {
                    if (c instanceof org.bukkit.Chunk ch && ch.addPluginChunkTicket(plugin)) held.add(new long[]{cx, cz});
                }));
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            plugin.debugError(p.name, e);
        }
        java.util.concurrent.CompletableFuture.allOf(loads.toArray(new java.util.concurrent.CompletableFuture[0]))
                .orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .whenComplete((v, t) -> plugin.scheduler().runAtLocation(anchor, () -> probe(p, plan, w, anchor, held)));
    }

    /** Chunks of the plan's alternatives that are not loaded now. */
    private static java.util.Set<Long> unloadedChunks(World w, XrayTrialPlan plan) {
        int fp = plan.footprint();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (int j = 0; j < fp; j++) {
            minX = Math.min(minX, plan.x(j));
            maxX = Math.max(maxX, plan.x(j));
            minZ = Math.min(minZ, plan.z(j));
            maxZ = Math.max(maxZ, plan.z(j));
        }
        java.util.Set<Long> out = new java.util.HashSet<>();
        for (int c = 0; c < plan.candidates(); c++) {
            int dx = plan.x(c * fp) - plan.x(0), dz = plan.z(c * fp) - plan.z(0);
            for (int cx = (minX + dx) >> 4; cx <= (maxX + dx) >> 4; cx++) {
                for (int cz = (minZ + dz) >> 4; cz <= (maxZ + dz) >> 4; cz++) {
                    long k = ((long) cx << 32) | (cz & 0xFFFFFFFFL);
                    if (!out.contains(k) && !w.isChunkLoaded(cx, cz)) out.add(k);
                }
            }
            if (out.size() > MAX_LOAD_CHUNKS) return out;
        }
        return out;
    }

    private void probe(RacPlayer p, XrayTrialPlan plan, World w, Location anchor, java.util.List<long[]> held) {
        BlockProbe probe = probe(w);
        Runnable release = () -> {
            synchronized (held) {
                for (long[] c : held) w.removePluginChunkTicket((int) c[0], (int) c[1], plugin);
                held.clear();
            }
        };
        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            boolean done;
            try {
                done = plan.fill(probe, BUDGET_NANOS);
            } catch (Throwable t) {
                release.run();
                plugin.debugError(p.name, t);
                return;
            }
            if (done) {
                release.run();
                p.execute(() -> p.cortex().evaluate(plan));
            } else {
                plugin.scheduler().runAtLocationLater(anchor, step[0], 1);
            }
        };
        step[0].run();
    }
}
