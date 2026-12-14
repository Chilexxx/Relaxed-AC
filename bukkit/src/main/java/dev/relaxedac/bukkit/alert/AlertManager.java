package dev.relaxedac.bukkit.alert;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.config.RacConfig;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.common.style.AlertFormat;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The flag pipeline. Checks call {@link #flag} from Netty threads; everything after that (formatting,
 * console, staff chat, log file, history database, network relay, punishments) happens on one
 * background thread, so a flag costs the player's thread almost nothing. Repeated flags of the same
 * check are merged per second so a cheater cannot flood the console.
 */
public final class AlertManager {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public record Flag(UUID uuid, String name, String check, String type, String category, double vl, double maxVl,
                       String details, int ping, boolean bedrock, String client, int clientScore, long time,
                       boolean punish, RacConfig.CheckConfig config, Place place) {
    }

    /** Where the player was when it flagged (world empty: unknown). */
    public record Place(String world, double x, double y, double z) {
        public static final Place NONE = new Place("", 0, 0, 0);

        public boolean known() { return world != null && !world.isEmpty(); }

        public String text() { return (int) Math.floor(x) + " " + (int) Math.floor(y) + " " + (int) Math.floor(z); }

        /** The command that takes staff there. */
        public String command() {
            return String.format(java.util.Locale.ROOT, "/rac tp %.2f %.2f %.2f %s", x, y, z, world);
        }
    }

    private static Place place(RacPlayer p) {
        Player b = Bukkit.getPlayer(p.uuid);
        var m = p.movement();
        return b == null || !m.initialized ? Place.NONE : new Place(b.getWorld().getName(), m.lastX, m.lastY, m.lastZ);
    }

    private final RelaxedAC plugin;
    private final ExecutorService worker;
    private final Set<UUID> toggled = ConcurrentHashMap.newKeySet();
    private final Map<String, long[]> merge = new ConcurrentHashMap<>(); // key -> {lastShownMillis}
    private final Map<String, AtomicInteger> mergeCount = new ConcurrentHashMap<>();
    private final Map<String, Long> punished = new ConcurrentHashMap<>();
    private BufferedWriter log;

    public AlertManager(RelaxedAC plugin) {
        this.plugin = plugin;
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "RelaxedAC-Alerts");
            t.setDaemon(true);
            return t;
        });
        logDir = plugin.getDataFolder().toPath();
        openLog();
    }

    /** flags.log is rotated at this size; flags.log.1 .. flags.log.3 are kept. */
    private static final long LOG_MAX_BYTES = 10L * 1024 * 1024;
    private static final int LOG_KEEP = 3;
    private final Path logDir;
    private long logBytes;

    private void openLog() {
        try {
            Files.createDirectories(logDir);
            Path file = logDir.resolve("flags.log");
            logBytes = Files.exists(file) ? Files.size(file) : 0;
            log = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("Cannot open flags.log: " + e);
            log = null;
        }
    }

    private void rotateLog() {
        try {
            log.close();
            for (int i = LOG_KEEP - 1; i >= 1; i--) {
                Path from = logDir.resolve("flags.log." + i);
                if (Files.exists(from)) Files.move(from, logDir.resolve("flags.log." + (i + 1)), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(logDir.resolve("flags.log"), logDir.resolve("flags.log.1"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            plugin.getLogger().warning("Cannot rotate flags.log: " + e);
        }
        openLog();
    }

    /** Staff alert toggle. Returns the new state. */
    public boolean toggle(Player p) {
        if (!toggled.add(p.getUniqueId())) toggled.remove(p.getUniqueId());
        return enabledFor(p);
    }

    public boolean enabledFor(Player p) {
        boolean defaultOn = plugin.config().alertsToStaffByDefault;
        return toggled.contains(p.getUniqueId()) != defaultOn;
    }

    /** Called by checks (any thread). */
    public void flag(RacPlayer p, Check check, String type, String details, RacConfig.CheckConfig cfg) {
        // Bedrock players are alerted on, never punished automatically: their input is translated by Geyser
        boolean punish = cfg.punishVl() > 0 && check.vl >= cfg.punishVl() && plugin.config().punishmentsEnabled && !p.bedrock();
        Flag f = new Flag(p.uuid, p.name, check.name, type, check.category, check.vl, cfg.punishVl(), details, p.ping(),
                p.bedrock(), p.clientLabel, p.clientGuardScore, System.currentTimeMillis(), punish, cfg, place(p));
        worker.execute(() -> deliver(f));
    }

    /** Learning-mode heuristics: recorded, never shown to staff or punished. */
    public void silent(RacPlayer p, String check, String type, String details) {
        Flag f = new Flag(p.uuid, p.name, check, type, "behaviour", 0, 0, "[calibrating] " + details, p.ping(), p.bedrock(),
                p.clientLabel, p.clientGuardScore, System.currentTimeMillis(), false, null, place(p));
        worker.execute(() -> {
            writeLog(f, "[RelaxedAC] " + plugin.config().serverName + " ▸ " + p.name + " ○ " + cap(check) + " (" + type + ") [calibrating, not alerted] │ " + details);
            plugin.history().record(f);
        });
    }

    private void deliver(Flag f) {
        try {
            // other plugins (RelaxedACApi): may keep this flag out of everything below
            if (dev.relaxedac.api.RelaxedACFlagEvent.getHandlerList().getRegisteredListeners().length > 0) {
                var e = new dev.relaxedac.api.RelaxedACFlagEvent(f.uuid(), f.name(), f.check(), f.type(), f.category(), f.details(),
                        dev.relaxedac.common.style.Certainty.label(f.check(), f.type(), f.vl()).replaceAll("\u00a7.", ""),
                        f.client(), f.vl(), f.ping(), f.bedrock(), f.punish());
                Bukkit.getPluginManager().callEvent(e);
                if (e.isCancelled()) return;
            }
            String key = f.uuid() + "|" + f.check() + "|" + f.type();
            long now = f.time();
            long[] last = merge.computeIfAbsent(key, k -> new long[]{0});
            AtomicInteger count = mergeCount.computeIfAbsent(key, k -> new AtomicInteger());
            int n = count.incrementAndGet();
            plugin.history().record(f);
            String server = plugin.config().serverName;
            String line = AlertFormat.alert(server, f.name(), f.bedrock(), cap(f.check()), f.type(), f.category(), f.vl(),
                    f.maxVl() > 0 ? f.maxVl() : 20, n, f.details(), f.ping(), f.punish());
            writeLog(f, AlertFormat.strip(line));
            if (now - last[0] >= 1000 || f.punish()) {
                last[0] = now;
                count.set(0);
                boolean show = f.config() == null || f.vl() >= plugin.config().alertVl(f.config(), f.bedrock());
                if (show && plugin.replays() != null) plugin.replays().onFlag(f);
                if (show) {
                    if (plugin.config().consoleAlerts) Bukkit.getConsoleSender().sendMessage(line);
                    net.md_5.bungee.api.chat.BaseComponent[] compact = compact(server, f, n);
                    for (Player staff : Bukkit.getOnlinePlayers()) {
                        if (staff.hasPermission("relaxedac.alerts") && enabledFor(staff)) staff.spigot().sendMessage(compact);
                    }
                    plugin.network().sendAlert(f, n);
                }
            }
            if (f.punish()) punish(f);
        } catch (Throwable t) {
            plugin.getLogger().warning("Alert delivery failed: " + t);
        }
    }

    /**
     * In-game alert: one short line (no wrapping in chat); hover for the details, click for /rac info.
     */
    @SuppressWarnings("deprecation")
    private net.md_5.bungee.api.chat.BaseComponent[] compact(String server, Flag f, int count) {
        String S = "\u00a7";
        StringBuilder sb = new StringBuilder();
        sb.append(S).append("8[").append(S).append("b").append(S).append("lR").append(S).append("3").append(S).append("lAC").append(S).append("8] ");
        sb.append(S).append("f").append(f.name());
        if (f.bedrock()) sb.append(' ').append(S).append("2[BE]");
        sb.append(' ').append(S).append("8\u2716 ").append(AlertFormat.categoryColor(f.category())).append(shortLabel(f.check(), f.type()));
        if (count > 1) sb.append(' ').append(S).append("8x").append(count);
        sb.append(' ').append(dev.relaxedac.common.style.Certainty.label(f.check(), f.type(), f.vl()));
        if (f.punish()) sb.append(' ').append(S).append("4").append(S).append("l\u26a0");
        StringBuilder hover = new StringBuilder();
        hover.append(S).append("f").append(f.name()).append(S).append("7 \u00b7 ").append(cap(f.check())).append(" (").append(f.type()).append(")");
        if (server != null && !server.isEmpty()) hover.append(S).append("8 on ").append(server);
        hover.append('\n');
        hover.append(S).append("f").append(dev.relaxedac.common.style.PlainReason.of(f.check(), f.type(), f.details())).append('\n');
        hover.append(S).append("7Sure: ").append(dev.relaxedac.common.style.Certainty.label(f.check(), f.type(), f.vl())).append('\n');
        hover.append(S).append("7Ping: ").append(AlertFormat.pingColor(f.ping())).append(f.ping()).append("ms\n");
        if (f.client() != null && !f.client().isEmpty()) hover.append(S).append("7Client: ").append(S).append("3").append(f.client()).append('\n');
        if (f.bedrock()) hover.append(S).append("2Bedrock player\n");
        if (f.place().known()) hover.append(S).append("7Where: ").append(S).append("f").append(f.place().text()).append(S).append("8 (").append(f.place().world()).append(")\n");
        hover.append(S).append("e").append(f.place().known() ? "Click to teleport there" : "Click: /rac info " + f.name());
        net.md_5.bungee.api.chat.BaseComponent[] parts = net.md_5.bungee.api.chat.TextComponent.fromLegacyText(sb.toString());
        net.md_5.bungee.api.chat.HoverEvent he = new net.md_5.bungee.api.chat.HoverEvent(net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT,
                new net.md_5.bungee.api.chat.hover.content.Text(net.md_5.bungee.api.chat.TextComponent.fromLegacyText(hover.toString())));
        net.md_5.bungee.api.chat.ClickEvent ce = new net.md_5.bungee.api.chat.ClickEvent(net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND, f.place().known() ? f.place().command() : "/rac info " + f.name());
        for (net.md_5.bungee.api.chat.BaseComponent c : parts) {
            c.setHoverEvent(he);
            c.setClickEvent(ce);
        }
        return parts;
    }

    /** "Simulation (Speed)" → "Speed", "Reach (Distance)" → "Reach", "Badpackets (TinyMove)" → "BadPackets/TinyMove". */
    static String shortLabel(String check, String type) {
        String c = cap(check);
        if (type == null || type.isEmpty()) return c;
        switch (check) {
            case "simulation", "groundspoof", "envelope", "cortex" -> {
                return type;
            }
            default -> {
            }
        }
        return switch (type) {
            case "Speed", "Distance", "Ray", "Targets", "Progress", "Multi", "Block", "Attack", "Raycast", "Place" -> c;
            default -> c + "/" + type;
        };
    }

    private void punish(Flag f) {
        String key = f.uuid() + "|" + f.check();
        Long lastTime = punished.get(key);
        if (lastTime != null && f.time() - lastTime < 60_000) return;
        punished.put(key, f.time());
        for (String cmd : f.config().punishCommands()) {
            String c = cmd.replace("%player%", f.name()).replace("%check%", cap(f.check()))
                    .replace("%type%", f.type()).replace("%vl%", String.format(java.util.Locale.ROOT, "%.1f", f.vl()))
                    .replace("%uuid%", f.uuid().toString());
            plugin.scheduler().runGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c));
        }
    }

    private synchronized void writeLog(Flag f, String text) {
        if (log == null || !plugin.config().logFlags) return;
        try {
            String line = LocalDateTime.now().format(TIME) + ' ' + text
                    + (f.client() != null && !f.client().isEmpty() ? " | client: " + f.client() : "");
            log.write(line);
            log.newLine();
            log.flush();
            logBytes += line.length() + 1L;
            if (logBytes > LOG_MAX_BYTES) rotateLog();
        } catch (IOException ignored) {
        }
    }

    /** Remote alert relayed by the proxy from another zone. */
    public void remote(String line) {
        worker.execute(() -> {
            for (Player staff : Bukkit.getOnlinePlayers()) {
                if (staff.hasPermission("relaxedac.alerts") && enabledFor(staff)) staff.sendMessage(line);
            }
        });
    }

    public void forget(UUID uuid) {
        String prefix = uuid + "|";
        merge.keySet().removeIf(k -> k.startsWith(prefix));
        mergeCount.keySet().removeIf(k -> k.startsWith(prefix));
        punished.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public void shutdown() {
        worker.shutdown();
        try {
            worker.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        synchronized (this) {
            try {
                if (log != null) log.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String cap(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
