package dev.relaxedac.bukkit;

import dev.relaxedac.bukkit.alert.AlertManager;
import dev.relaxedac.bukkit.command.RacCommand;
import dev.relaxedac.bukkit.config.RacConfig;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.XrayService;
import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.world.SectionCache;
import dev.relaxedac.bukkit.history.FlagStore;
import dev.relaxedac.bukkit.integration.ClientGuardBridge;
import dev.relaxedac.bukkit.net.NetworkBridge;
import dev.relaxedac.bukkit.net.RacHandler;
import dev.relaxedac.bukkit.nms.BlockTableBuilder;
import dev.relaxedac.bukkit.nms.Nms;
import dev.relaxedac.bukkit.nms.VanillaData;
import dev.relaxedac.bukkit.platform.BukkitTaskScheduler;
import dev.relaxedac.bukkit.platform.ClientDetector;
import dev.relaxedac.bukkit.platform.FoliaTaskScheduler;
import dev.relaxedac.bukkit.platform.TaskScheduler;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.cortex.BlockBreak;
import dev.relaxedac.common.cortex.BlockClass;
import dev.relaxedac.common.cortex.CortexConfig;
import dev.relaxedac.common.cortex.CortexEngine;
import dev.relaxedac.common.cortex.PlayerCortex;
import dev.relaxedac.common.cortex.PlayerProfile;
import dev.relaxedac.common.net.NetMessage;
import io.netty.channel.Channel;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;

/**
 * Relaxed AC for Paper, Spigot, Purpur and Folia (Minecraft 26.2). One jar for all four: everything
 * heavy runs on each player's Netty thread or the worker pool; the server thread is only used for the
 * few things that must touch the world (setbacks, equipment snapshots, x-ray probes).
 */
public final class RelaxedAC extends JavaPlugin implements Listener {
    private volatile RacConfig config;
    private BlockTable blockTable;
    private SectionCache sectionCache;
    private TaskScheduler scheduler;
    private AlertManager alerts;
    private volatile FlagStore history;
    private String historyKey = "";
    private NetworkBridge network;
    private ClientDetector clients;

    public ClientDetector clients() { return clients; }
    private ClientGuardBridge clientGuard;
    private CortexEngine cortexEngine;
    private XrayService xray;
    private dev.relaxedac.bukkit.gui.HistoryMenus historyMenus;
    private dev.relaxedac.bukkit.gui.SettingsMenus settingsMenus;
    private ExecutorService io;
    private dev.relaxedac.bukkit.perm.PermissionService permissions;
    private final Map<UUID, RacPlayer> players = new ConcurrentHashMap<>();
    private TaskScheduler.Cancellable ticker, concealTicker;
    private dev.relaxedac.bukkit.hide.Concealer concealer;
    private volatile long tickCounter;

    /** Server ticks since the plugin started (any thread). */
    public long serverTicks() { return tickCounter; }
    private final long calibrationStart = System.currentTimeMillis();

    /** Tasks waiting for the anticheat's worker threads. */
    public int ioQueue() {
        return io instanceof java.util.concurrent.ThreadPoolExecutor tpe ? tpe.getQueue().size() : -1;
    }

    @Override
    public void onEnable() {
        long t0 = System.nanoTime();
        saveDefaultConfig();
        reloadConfig();
        loadState();
        config = new RacConfig(getConfig());
        snapshotSettings();
        logVehicleOffsets = getConfig().getBoolean("testing.log-vehicle-offsets", false);
        String trace = getConfig().getString("testing.trace-movement", "");
        traceMovementPrefix = trace == null || trace.isEmpty() ? null : trace;
        io = Executors.newFixedThreadPool(Math.max(1, config.workerThreads), r -> {
            Thread t = new Thread(r, "RelaxedAC-IO");
            t.setDaemon(true);
            return t;
        });
        try {
            scheduler = FoliaTaskScheduler.detect() ? new FoliaTaskScheduler(this) : new BukkitTaskScheduler(this);
        } catch (ReflectiveOperationException e) {
            getLogger().log(Level.SEVERE, "Folia detected but its scheduler could not be bound", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        blockTable = BlockTableBuilder.build(getLogger());
        dev.relaxedac.bukkit.nms.EntityDims.init(getLogger());
        sectionCache = new SectionCache();
        network = new NetworkBridge(this);
        network.enable();
        alerts = new AlertManager(this);
        history = new FlagStore(this);
        historyKey = FlagStore.settingsKey(getConfig());
        history.start();
        clients = new ClientDetector();
        clientGuard = new ClientGuardBridge();
        xray = new XrayService(this);
        concealer = new dev.relaxedac.bukkit.hide.Concealer(this);
        concealer.load(getConfig());
        replays = new dev.relaxedac.bukkit.replay.ReplayStore(this);
        replays.load(getConfig());
        replayViewer = new dev.relaxedac.bukkit.replay.ReplayViewer(this);
        dev.relaxedac.api.RelaxedACApi.bind(this);
        cortexEngine = new CortexEngine(cortexConfig());
        Path state = getDataFolder().toPath().resolve("cortex").resolve("engine.bin");
        io.execute(() -> {
            try {
                cortexEngine.loadState(state);
            } catch (Throwable ignored) {
                // first start
            }
        });

        permissions = new dev.relaxedac.bukkit.perm.PermissionService(this);
        permissions.load(getConfig());
        permissions.registerNodes();
        historyMenus = new dev.relaxedac.bukkit.gui.HistoryMenus(this);
        settingsMenus = new dev.relaxedac.bukkit.gui.SettingsMenus(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(concealer, this);
        getServer().getPluginManager().registerEvents(new dev.relaxedac.bukkit.replay.ReplayEvents(this), this);
        getServer().getPluginManager().registerEvents(new dev.relaxedac.bukkit.gui.Menu.Listen(), this);
        PluginCommand cmd = getCommand("relaxedac");
        if (cmd != null) {
            RacCommand rc = new RacCommand(this);
            cmd.setExecutor(rc);
            cmd.setTabCompleter(rc);
            // players without any of these do not even see that the command exists
            cmd.setPermission(RacCommand.permissions());
            spellName();
        }
        // after every plugin is enabled: bind optional integrations
        scheduler.runGlobal(() -> {
            clientGuard.refresh();
            permissions.hookLuckPerms();
        });
        for (Player p : Bukkit.getOnlinePlayers()) scheduler.runAtEntity(p, () -> inject(p, true));
        ticker = scheduler.repeatGlobal(this::tick, 1, 1);
        concealTicker = scheduler.repeatGlobal(concealer::tick, 2, 2);
        dev.relaxedac.bukkit.hide.ServerAdvice.log(this);

        getLogger().info(String.format("%s %s enabled on %s (%s) in %d ms: %d block states, %s scheduler",
                RelaxedInfo.NAME, RelaxedInfo.VERSION, Bukkit.getName(), Bukkit.getBukkitVersion(), (System.nanoTime() - t0) / 1_000_000,
                blockTable.size, scheduler.isFolia() ? "Folia region" : "main-thread"));
        if (calibrating()) {
            getLogger().info("Cortex heuristics are calibrating to this server (" + getConfig().getInt("cortex.calibration-hours", 48)
                    + " h): exact checks are active, heuristic findings are only logged until calibration completes.");
        }
    }

    @Override
    public void onDisable() {
        if (ticker != null) ticker.cancel();
        if (concealTicker != null) concealTicker.cancel();
        // Profiles are not sent from here: Bukkit refuses plugin messages from a disabled plugin. The proxy keeps
        // the last periodic update (at most a minute old).
        closeMenus();
        for (RacPlayer p : players.values()) {
            try {
                eject(p, true);
            } catch (Throwable t) {
                getLogger().warning("Could not unhook " + p.name + ": " + t);
            }
        }
        players.clear();
        dev.relaxedac.api.RelaxedACApi.bind(null);
        if (replayViewer != null) replayViewer.shutdown();
        if (alerts != null) alerts.shutdown(); // first: flags still queued there are recorded into the history
        if (replays != null) replays.shutdown();
        if (history != null) history.shutdown();
        if (network != null) network.disable();
        if (io != null) {
            io.shutdown(); // the periodic engine save may be running: let it finish before the final one
            try {
                io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (cortexEngine != null) {
            try {
                cortexEngine.saveState(getDataFolder().toPath().resolve("cortex").resolve("engine.bin"));
            } catch (Throwable ignored) {
            }
        }
    }

    /** Menus stay open when the plugin goes away, and nothing would then stop items being taken out of them. */
    private void closeMenus() {
        for (Player online : getServer().getOnlinePlayers()) {
            try {
                if (online.getOpenInventory().getTopInventory().getHolder() instanceof dev.relaxedac.bukkit.gui.Menu) {
                    online.closeInventory();
                }
            } catch (Throwable ignored) {
                // Folia: not this player's thread; the listener below still cancels clicks until we are gone
            }
        }
    }

    private CortexConfig cortexConfig() {
        CortexConfig cfg = new CortexConfig();
        ConfigurationSection s = getConfig().getConfigurationSection("cortex.tuning");
        if (s != null) {
            Map<String, Object> values = new HashMap<>();
            for (String k : s.getKeys(false)) values.put(k, s.get(k));
            for (String unknown : cfg.apply(values)) getLogger().warning("Unknown cortex.tuning key: " + unknown);
        }
        return cfg;
    }

    /** Test servers: log every certain vehicle tick the simulator does not reproduce exactly. */
    public volatile boolean logVehicleOffsets;
    /** Test servers: per-tick movement trace for players whose name starts with this prefix. */
    public volatile String traceMovementPrefix;

    /** Held while the config is edited, saved or reloaded. */
    public static final Object CONFIG_LOCK = new Object();

    /** Settings read off the main thread (Netty, history writer), copied here when the config is (re)loaded. */
    private volatile boolean forceStrict, historyOn = true, calibrationOn = true;
    private volatile long calibrationHours = 48;
    private volatile boolean calibratedDone;

    private void snapshotSettings() {
        forceStrict = getConfig().getBoolean("testing.force-strict", false);
        historyOn = getConfig().getBoolean("history.enabled", true);
        calibrationOn = getConfig().getBoolean("cortex.calibration", true);
        calibrationHours = getConfig().getLong("cortex.calibration-hours", 48);
    }

    public boolean historyOn() { return historyOn; }

    public void reload() {
        synchronized (CONFIG_LOCK) {
            reloadLocked();
        }
    }

    private void reloadLocked() {
        reloadConfig();
        snapshotSettings();
        config = new RacConfig(getConfig());
        logVehicleOffsets = getConfig().getBoolean("testing.log-vehicle-offsets", false);
        String trace = getConfig().getString("testing.trace-movement", "");
        traceMovementPrefix = trace == null || trace.isEmpty() ? null : trace;
        cortexEngine.reload(cortexConfig());
        concealer.load(getConfig());
        if (replays != null) replays.load(getConfig());
        permissions.load(getConfig());
        permissions.hookLuckPerms();
        permissions.refreshAll();
        network.disable();
        network.enable();
        String key = FlagStore.settingsKey(getConfig());
        if (!key.equals(historyKey)) {
            // history settings changed (turned on, sqlite to mysql, retention): a store built from them
            historyKey = key;
            FlagStore old = history;
            FlagStore fresh = new FlagStore(this);
            fresh.start();
            history = fresh;
            if (old != null) {
                Thread t = new Thread(old::shutdown, "RelaxedAC-History-Close");
                t.setDaemon(true);
                t.start();
            }
        }
        clientGuard.refresh();
        for (RacPlayer rp : players.values()) {
            scheduler.runAtEntity(rp.bukkit, () -> rp.setWorldExempt(config.exemptWorlds.contains(rp.bukkit.getWorld().getName())));
        }
    }

    // ------------------------------------------------------------------------------------------
    // accessors
    // ------------------------------------------------------------------------------------------

    public RacConfig config() { return config; }
    public BlockTable blockTable() { return blockTable; }
    public SectionCache sectionCache() { return sectionCache; }
    public TaskScheduler scheduler() { return scheduler; }
    public AlertManager alerts() { return alerts; }
    public FlagStore history() { return history; }
    public NetworkBridge network() { return network; }
    public ClientGuardBridge clientGuard() { return clientGuard; }
    public CortexEngine cortexEngine() { return cortexEngine; }
    public XrayService xray() { return xray; }
    public dev.relaxedac.bukkit.hide.Concealer concealer() { return concealer; }

    private volatile dev.relaxedac.bukkit.replay.ReplayStore replays;
    private volatile dev.relaxedac.bukkit.replay.ReplayViewer replayViewer;

    public dev.relaxedac.bukkit.replay.ReplayStore replays() { return replays; }

    public dev.relaxedac.bukkit.replay.ReplayViewer replayViewer() { return replayViewer; }

    /** Kinds of flags each check has raised on this server (types.yml): listed in the settings menu to switch off. */
    private final java.util.Map<String, java.util.Set<String>> seenTypes = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean typesLoaded;

    public java.util.Set<String> seenTypes(String check) {
        loadTypes();
        return seenTypes.getOrDefault(check, java.util.Set.of());
    }

    public void seenType(String check, String type) {
        loadTypes();
        if (seenTypes.computeIfAbsent(check, k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(type)) {
            java.util.concurrent.CompletableFuture.runAsync(this::saveTypes);
        }
    }

    private void loadTypes() {
        if (typesLoaded) return;
        synchronized (seenTypes) {
            if (typesLoaded) return;
            java.io.File f = new java.io.File(getDataFolder(), "types.yml");
            org.bukkit.configuration.file.YamlConfiguration y = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(f);
            for (String check : y.getKeys(false)) {
                seenTypes.computeIfAbsent(check, k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).addAll(y.getStringList(check));
            }
            typesLoaded = true;
        }
    }

    private void saveTypes() {
        synchronized (seenTypes) {
            org.bukkit.configuration.file.YamlConfiguration y = new org.bukkit.configuration.file.YamlConfiguration();
            seenTypes.forEach((check, types) -> y.set(check, new java.util.ArrayList<>(new java.util.TreeSet<>(types))));
            try {
                y.save(new java.io.File(getDataFolder(), "types.yml"));
            } catch (java.io.IOException ignored) {
                // only the menu's list; it is rebuilt as flags come in
            }
        }
    }
    public dev.relaxedac.bukkit.gui.HistoryMenus historyMenus() { return historyMenus; }
    public dev.relaxedac.bukkit.gui.SettingsMenus settingsMenus() { return settingsMenus; }
    public dev.relaxedac.bukkit.perm.PermissionService permissions() { return permissions; }
    public RacPlayer player(UUID uuid) { return players.get(uuid); }
    public Collection<RacPlayer> players() { return players.values(); }

    private final java.util.Properties state = new java.util.Properties();

    private void loadState() {
        java.io.File f = new java.io.File(getDataFolder(), "state.properties");
        if (!f.exists()) return;
        try (var in = new java.io.FileInputStream(f)) {
            state.load(in);
        } catch (java.io.IOException e) {
            getLogger().warning("Cannot read state.properties: " + e);
        }
    }

    private void saveState() {
        // written whole to a temporary file and moved over: a crash mid-write never leaves a cut-off file
        java.nio.file.Path f = getDataFolder().toPath().resolve("state.properties");
        java.nio.file.Path tmp = getDataFolder().toPath().resolve("state.properties.tmp");
        synchronized (state) {
            try (var out = java.nio.file.Files.newOutputStream(tmp)) {
                state.store(out, "Relaxed AC runtime state (not configuration)");
            } catch (java.io.IOException e) {
                getLogger().warning("Cannot write state.properties: " + e);
                return;
            }
            try {
                java.nio.file.Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.io.IOException e) {
                try {
                    java.nio.file.Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.io.IOException e2) {
                    getLogger().warning("Cannot write state.properties: " + e2);
                }
            }
        }
    }

    public long calibrationStarted() {
        try {
            return Long.parseLong(state.getProperty("calibration-started", "0").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Heuristics stay silent until they have learned this server's normal behaviour. */
    public boolean calibrating() {
        if (!calibrationOn || calibratedDone) return false;
        synchronized (state) {
            return calibratingLocked();
        }
    }

    private boolean calibratingLocked() {
        if (Boolean.parseBoolean(state.getProperty("calibrated", "false"))) {
            calibratedDone = true;
            return false;
        }
        long hours = calibrationHours;
        long since = calibrationStarted();
        if (since == 0) {
            since = calibrationStart;
            state.setProperty("calibration-started", Long.toString(since));
            saveState();
        }
        if (System.currentTimeMillis() - since < hours * 3_600_000L) return true;
        state.setProperty("calibrated", "true");
        calibratedDone = true;
        saveState();
        getLogger().info("Cortex calibration complete: heuristic findings now alert staff.");
        return false;
    }

    public void debugError(String who, Throwable t) {
        if (config != null && config.debug) getLogger().log(Level.WARNING, "[" + who + "] internal error", t);
    }

    // ------------------------------------------------------------------------------------------
    // players
    // ------------------------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent e) {
        inject(e.getPlayer(), false);
        network.onJoin(e.getPlayer());
    }

    /** exempt-worlds follow the player: walking through a portal out of an exempt world ends the exemption. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(org.bukkit.event.player.PlayerChangedWorldEvent e) {
        RacPlayer rp = players.get(e.getPlayer().getUniqueId());
        if (rp != null) rp.setWorldExempt(config.exemptWorlds.contains(e.getPlayer().getWorld().getName()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        RacPlayer p = players.remove(e.getPlayer().getUniqueId());
        if (p != null) eject(p, false);
    }

    private void inject(Player player, boolean reload) {
        if (players.containsKey(player.getUniqueId())) return;
        boolean bedrock = clients.isBedrock(player);
        boolean strict = !bedrock && (forceStrict || clients.isNative(player));
        PlayerCortex pc = null;
        if (config.cortexEnabled) {
            pc = cortexEngine.newPlayer(player.getUniqueId());
            pc.setBedrock(bedrock);
            pc.onJoin(System.currentTimeMillis());
        }
        RacPlayer rp = new RacPlayer(this, player, bedrock, strict, pc);
        if (network.active() && !forceStrict) rp.awaitProtocol(5000); // the proxy may be translating (ViaVersion on Velocity)
        // permission allowances (LuckPerms / any permissions plugin); we are on the player's thread here
        rp.setAllowances(permissions.compute(player));
        rp.setWorldExempt(config.exemptWorlds.contains(player.getWorld().getName()));
        Channel ch = Nms.channel(player);
        if (ch == null) return;
        players.put(player.getUniqueId(), rp);
        ch.eventLoop().execute(() -> {
            try {
                if (ch.pipeline().get(RacHandler.NAME) != null) ch.pipeline().remove(RacHandler.NAME);
                ch.pipeline().addBefore("packet_handler", RacHandler.NAME, new RacHandler(rp));
            } catch (Throwable t) {
                getLogger().warning("Could not hook " + player.getName() + "'s connection: " + t);
                players.remove(player.getUniqueId(), rp);
                return;
            }
            // the join teleport was sent before we hooked in: sync once so prediction starts exact
            rp.syncTeleport();
        });
        // a saved Cortex profile (async) and the network profile from other zones
        UUID id = player.getUniqueId();
        if (pc != null) {
            Path dir = getDataFolder().toPath().resolve("cortex").resolve("profiles");
            rp.cortex().loadStarted();
            io.execute(() -> {
                PlayerCortex restored = null;
                try {
                    PlayerProfile saved = CortexEngine.loadProfile(dir, id);
                    if (saved != null) {
                        restored = cortexEngine.newPlayer(saved);
                        restored.setBedrock(bedrock);
                    }
                } catch (Throwable ignored) {
                }
                PlayerCortex done = restored;
                rp.execute(() -> rp.cortex().restore(done)); // also ends the loading state when nothing was saved
            });
        }
        NetMessage.ProfileLoad load = network.takeLoad(id);
        if (load != null) rp.execute(() -> applyProfile(rp, load));
        getLogger().fine("Hooked " + player.getName() + (bedrock ? " (Bedrock)" : strict ? "" : " (translated client)"));
    }

    public void applyProfile(RacPlayer rp, NetMessage.ProfileLoad load) {
        if (load.bedrock() && !rp.bedrock()) {
            rp.markBedrock();
            getLogger().info(rp.name + " is a Bedrock player (according to the proxy): Bedrock policies apply.");
        }
        if (load.protocolVersion() > 0 && !forceStrict) {
            rp.setClientProtocol(load.protocolVersion(), load.protocolVersion() == net.minecraft.SharedConstants.getProtocolVersion());
        }
        PlayerCortex pc = rp.cortex().cortex();
        if (pc != null) pc.importNetwork(load.suspicion(), load.checkVl(), load.xrayChiSquare(), load.xrayTrials(), load.combatScore());
    }

    private void eject(RacPlayer rp, boolean disabling) {
        Channel ch = Nms.channel(rp.bukkit);
        if (ch != null) {
            ch.eventLoop().execute(() -> {
                try {
                    if (ch.pipeline().get(RacHandler.NAME) != null) ch.pipeline().remove(RacHandler.NAME);
                } catch (Throwable ignored) {
                }
            });
        }
        alerts.forget(rp.uuid);
        network.forget(rp.uuid);
        network.sendProfile(rp, true);
        if (rp.cortex().cortex() != null) {
            Runnable save = () -> {
                // read here, on the player's thread, where restore() swaps it
                PlayerCortex pc = rp.cortex().cortex();
                rp.cortex().close();
                if (pc == null || rp.cortex().loading()) return; // the stored profile was never read: keep it
                pc.onQuit();
                PlayerProfile snap = pc.exportProfile();
                Path dir = getDataFolder().toPath().resolve("cortex").resolve("profiles");
                if (disabling) {
                    try {
                        CortexEngine.saveProfile(dir, snap);
                    } catch (Throwable ignored) {
                    }
                } else {
                    io.execute(() -> {
                        try {
                            CortexEngine.saveProfile(dir, snap);
                        } catch (Throwable ignored) {
                        }
                    });
                }
            };
            if (disabling) {
                try {
                    save.run();
                } catch (Throwable t) {
                    getLogger().warning("Could not save " + rp.name + "'s Cortex profile: " + t);
                }
            } else {
                rp.execute(save);
            }
        } else {
            rp.cortex().close();
        }
    }

    /** Runs every server tick on the global thread. */
    private void tick() {
        tickCounter++;
        for (RacPlayer rp : players.values()) {
            rp.heartbeat();
            if ((tickCounter & 1) == 0) {
                Player p = rp.bukkit;
                if (scheduler.isFolia()) scheduler.runAtEntity(p, () -> snapshot(rp));
                else snapshot(rp);
            }
            // permission allowances: every refresh-seconds, spread evenly over the ticks (3k players → a few per tick)
            int period = permissions.refreshTicks();
            if ((tickCounter + (rp.bukkit.getUniqueId().hashCode() & 0x7fffffff)) % period == 0) permissions.refresh(rp);
            if (tickCounter % 100 == 0 && clientGuard.present()) {
                scheduler.runAtEntity(rp.bukkit, () -> {
                    ClientGuardBridge.Info info = clientGuard.info(rp.bukkit);
                    rp.clientLabel = info.label().isEmpty() ? rp.brand : info.label();
                    rp.clientGuardScore = info.score();
                });
            } else if (tickCounter % 100 == 0) {
                rp.clientLabel = rp.brand;
            }
        }
        if (tickCounter % 20 == 0) calibrating();
        if (tickCounter % (20 * 60 * 10) == 0) {
            io.execute(() -> {
                try {
                    cortexEngine.saveState(getDataFolder().toPath().resolve("cortex").resolve("engine.bin"));
                } catch (Throwable ignored) {
                }
            });
        }
        // built on each player's own thread: the Cortex state belongs to it
        if (tickCounter % (20 * 60) == 0) for (RacPlayer rp : players.values()) rp.execute(() -> network.sendProfile(rp));
        if (tickCounter % (20 * 60 * 5) == 100 && network.active()) {
            io.execute(() -> network.sendBaselines(cortexEngine.baselines().exportLocal()));
        }
    }

    private void snapshot(RacPlayer rp) {
        try {
            if (!rp.bukkit.isOnline()) return;
            rp.updateSnapshot(VanillaData.snapshot(Nms.handle(rp.bukkit)));
        } catch (Throwable t) {
            debugError(rp.name, t);
        }
    }

    // ------------------------------------------------------------------------------------------
    // world events feeding Cortex
    // ------------------------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) return;
        RacPlayer rp = players.get(p.getUniqueId());
        if (rp == null || rp.cortex().cortex() == null) return;
        Block b = e.getBlock();
        var probe = xray.probe(b.getWorld());
        int[] faces = BlockClass.describeFaces(probe, b.getX(), b.getY(), b.getZ());
        int cls = xray.classify(b.getType());
        BlockBreak bb = new BlockBreak(System.nanoTime(), b.getWorld().getName(), XrayService.dimension(b.getWorld()),
                b.getX(), b.getY(), b.getZ(), cls, faces, -1, Float.NaN);
        rp.execute(() -> rp.cortex().onBlockBreak(bb));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFish(PlayerFishEvent e) {
        if (e.getState() != PlayerFishEvent.State.BITE) return;
        RacPlayer rp = players.get(e.getPlayer().getUniqueId());
        if (rp != null) rp.execute(() -> rp.cortex().onFishBite());
    }

    /** Bukkit writes the prefix of a plugin's commands in small letters (relaxedac:rac): use the real name. */
    private void spellName() {
        try {
            var map = (org.bukkit.command.SimpleCommandMap) getServer().getClass().getMethod("getCommandMap").invoke(getServer());
            @SuppressWarnings("unchecked")
            var known = (java.util.Map<String, org.bukkit.command.Command>) map.getClass().getMethod("getKnownCommands").invoke(map);
            for (String c : java.util.List.of("rac", "relaxedac")) {
                org.bukkit.command.Command command = known.remove("relaxedac:" + c);
                if (command != null) known.put("RelaxedAC:" + c, command);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError notPossible) {
            getLogger().fine("command prefix not renamed: " + notPossible);
        }
    }
}
