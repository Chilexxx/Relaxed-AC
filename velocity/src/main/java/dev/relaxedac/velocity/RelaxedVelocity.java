package dev.relaxedac.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.alert.AsyncLineWriter;
import dev.relaxedac.velocity.check.ClientBrandCheck;
import dev.relaxedac.velocity.check.ConnectionThrottle;
import dev.relaxedac.velocity.check.ModChannelCheck;
import dev.relaxedac.velocity.check.ServerHopCheck;
import dev.relaxedac.velocity.command.RacnCommand;
import dev.relaxedac.velocity.config.ConfigLoader;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.net.NetworkBridge;
import dev.relaxedac.velocity.net.ZoneMessageRouter;
import dev.relaxedac.velocity.net.ZoneRegistry;
import dev.relaxedac.velocity.platform.BedrockDetector;
import dev.relaxedac.velocity.profile.ProfileStore;
import dev.relaxedac.velocity.profile.ProfileTransfer;
import dev.relaxedac.velocity.punish.BanStore;
import dev.relaxedac.velocity.punish.PunishmentService;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.ConsoleBox;
import dev.relaxedac.velocity.util.Priority;
import dev.relaxedac.velocity.util.RateLimitedLog;
import dev.relaxedac.velocity.util.Text;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Relaxed AC for Velocity: relays alerts between zones, carries violation profiles across
 * server switches, runs proxy-level checks and network punishments.
 */
@Plugin(
        id = "relaxedac",
        name = "RelaxedAC",
        version = RelaxedInfo.VERSION,
        description = "Relaxed AC network module: cross-zone alerts, violation profiles and proxy-level checks.",
        authors = {"Chilexxx"},
        dependencies = {
                @Dependency(id = "geyser", optional = true),
                @Dependency(id = "floodgate", optional = true)
        })
public final class RelaxedVelocity {
    private static final String S = String.valueOf(Text.S);
    private static final long THROTTLE_REPORT_SECONDS = 10;

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;

    private volatile RelaxedConfig config;
    private BedrockDetector bedrock;
    private NetworkBridge bridge;
    private AlertService alerts;
    private ProfileStore profiles;
    private BanStore bans;
    private SessionManager sessions;
    private ConnectionThrottle throttle;
    private final List<ScheduledTask> tasks = new ArrayList<>();
    private volatile boolean enabled;

    @Inject
    public RelaxedVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
    }

    public ProxyServer proxy() {
        return proxy;
    }

    public Logger logger() {
        return logger;
    }

    public RelaxedConfig config() {
        return config;
    }

    public BedrockDetector bedrock() {
        return bedrock;
    }

    // ------------------------------------------------------------------ lifecycle

    @Subscribe
    public void onInitialize(ProxyInitializeEvent event) {
        try {
            enable();
        } catch (Exception e) {
            logger.error("Relaxed AC failed to start; the proxy keeps running without it.", e);
        }
    }

    /**
     * Geyser answers the backend's ping packets itself unless gameplay.forward-player-ping is on. Backends
     * then cannot measure a Bedrock player's latency: their Bedrock checks fall back to wider margins.
     */
    private void checkGeyserPing() {
        if (!bedrock.geyserPresent()) return;
        Path cfg = dataDir.getParent().resolve("Geyser-Velocity").resolve("config.yml");
        try {
            for (String line : java.nio.file.Files.readAllLines(cfg)) {
                String t = line.trim();
                if (t.startsWith("forward-player-ping:")) {
                    if (t.endsWith("false")) {
                        logger.warn("Geyser's gameplay.forward-player-ping is false: backends cannot measure Bedrock players' "
                                + "latency, so their reach and timer checks use wider margins. Set it to true in "
                                + cfg + " for tighter Bedrock checks.");
                    }
                    return;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // no readable Geyser config: nothing to say
        }
    }

    private void enable() throws IOException {
        ConfigLoader.Result loaded = ConfigLoader.load(dataDir);
        config = loaded.config();
        reportConfigProblems(loaded, null);

        RateLimitedLog warn = new RateLimitedLog(logger, 30_000);
        bedrock = new BedrockDetector(proxy, logger);
        checkGeyserPing();
        sessions = new SessionManager(proxy, bedrock);
        ZoneRegistry zones = new ZoneRegistry();
        bridge = new NetworkBridge(proxy, logger, warn, zones);
        bridge.setSecret(config.secret());

        alerts = new AlertService(this, sessions, new AsyncLineWriter(dataDir.resolve("alerts.log"), warn));
        profiles = new ProfileStore(dataDir.resolve("profiles.json"), logger);
        profiles.load();
        profiles.prune(System.currentTimeMillis(), config.profiles().expireMillis());
        bans = new BanStore(dataDir.resolve("bans.json"), logger);
        bans.load();
        PunishmentService punishments = new PunishmentService(this, bans, alerts);
        throttle = new ConnectionThrottle(this);

        ProfileTransfer transfer = new ProfileTransfer(this, bridge, profiles, sessions, warn);
        bridge.register(new ZoneMessageRouter(this, bridge, zones, alerts, profiles, punishments, sessions, warn, transfer));
        var events = proxy.getEventManager();
        events.register(this, bridge);
        events.register(this, sessions);
        events.register(this, punishments);
        events.register(this, throttle);
        events.register(this, transfer);
        events.register(this, new ClientBrandCheck(this, sessions, alerts, punishments));
        events.register(this, new ModChannelCheck(this, sessions, alerts, punishments));
        events.register(this, new ServerHopCheck(this, sessions, alerts));

        CommandManager commands = proxy.getCommandManager();
        CommandMeta meta = commands.metaBuilder("racn").aliases("relaxednet").plugin(this).build();
        commands.register(meta, new RacnCommand(this, alerts, profiles, punishments, zones, bridge, sessions));

        startTasks();
        enabled = true;
        printBanner(loaded.secretGenerated());
    }

    @Subscribe(priority = Priority.LAST)
    public void onShutdown(ProxyShutdownEvent event) {
        if (!enabled) return;
        enabled = false;
        for (ScheduledTask t : tasks) t.cancel();
        tasks.clear();
        try {
            alerts.flushThrottled();
            alerts.flushLog();
            profiles.save();
            bans.saveIfDirty();
            bridge.unregister();
        } catch (RuntimeException e) {
            logger.error("Error while saving Relaxed AC data on shutdown", e);
        }
    }

    private void startTasks() {
        repeat(500, TimeUnit.MILLISECONDS, alerts::flushThrottled);
        repeat(2, TimeUnit.SECONDS, alerts::flushLog);
        repeat(THROTTLE_REPORT_SECONDS, TimeUnit.SECONDS, () -> throttle.report(THROTTLE_REPORT_SECONDS));
        repeat(10, TimeUnit.SECONDS, () -> {
            long interval = config.profiles().saveIntervalSeconds() * 1000;
            if (System.currentTimeMillis() - profiles.lastSave() >= interval) profiles.saveIfDirty();
            bans.saveIfDirty();
        });
        repeat(60, TimeUnit.SECONDS, () -> {
            long now = System.currentTimeMillis();
            profiles.prune(now, config.profiles().expireMillis());
            bans.prune(now);
            alerts.prune(now - 24 * 3_600_000L);
            sessions.cleanup();
        });
    }

    private void repeat(long period, TimeUnit unit, Runnable body) {
        Runnable guarded = () -> {
            try {
                body.run();
            } catch (RuntimeException e) {
                logger.error("Relaxed AC background task failed", e);
            }
        };
        tasks.add(proxy.getScheduler().buildTask(this, guarded).delay(period, unit).repeat(period, unit).schedule());
    }

    // ------------------------------------------------------------------ reload

    /** {@code /racn reload}: re-reads config.yml; keeps the old config if the file is broken. */
    public void reload(CommandSource source) {
        ConfigLoader.Result loaded;
        try {
            loaded = ConfigLoader.load(dataDir);
        } catch (IOException e) {
            source.sendMessage(Text.legacy(S + "cCould not read config.yml: " + e.getMessage()));
            return;
        }
        if (loaded.error() != null) {
            reportConfigProblems(loaded, source);
            source.sendMessage(Text.legacy(S + "cconfig.yml has an error, nothing was changed."));
            return;
        }
        String oldSecret = config.secret();
        config = loaded.config();
        boolean secretOk = bridge.setSecret(config.secret());
        reportConfigProblems(loaded, source);
        if (loaded.secretGenerated()) printSecretBox(config.secret());
        source.sendMessage(Text.legacy(Text.BRAND + S + "8 » " + S + "aConfiguration reloaded." + S + "7 Secret: "
                + (secretOk ? (oldSecret.equals(config.secret()) ? S + "aunchanged" : S + "echanged - update every zone!")
                : S + "cinvalid")));
    }

    private void reportConfigProblems(ConfigLoader.Result loaded, CommandSource source) {
        if (loaded.error() != null) {
            logger.error("config.yml could not be parsed ({}). {}", loaded.error(),
                    source == null ? "Using defaults for everything except network.secret." : "Keeping the previous configuration.");
        }
        for (String w : loaded.warnings()) logger.warn("config.yml: {}", w);
        if (source != null && !(source instanceof ConsoleCommandSource)) {
            if (loaded.error() != null) source.sendMessage(Text.legacy(S + "c" + loaded.error()));
            for (String w : loaded.warnings()) source.sendMessage(Text.legacy(S + "e⚠ " + S + "7" + w));
        }
        if (loaded.error() == null && !loaded.config().hasValidSecret()) {
            logger.error("network.secret must be at least {} characters. Zone messages are DISABLED until it is fixed.",
                    RelaxedConfig.MIN_SECRET_LENGTH);
        }
    }

    // ------------------------------------------------------------------ console output

    private void printBanner(boolean secretGenerated) {
        boolean u = ConsoleBox.unicode();
        String bar = S + "8" + (u ? " │ " : " | ");
        String secret = !config.hasValidSecret() ? S + "c" + (u ? "✘ " : "") + "MISSING or too short"
                : secretGenerated ? S + "e" + (u ? "✔ " : "") + "newly generated" : S + "a" + (u ? "✔ " : "") + "configured";
        String proxyVersion = proxy.getVersion().getName() + " " + proxy.getVersion().getVersion();
        // Box-drawing logo where the console can show it, plain text otherwise.
        String[] logo = u
                ? new String[]{S + "b  ╦═╗┌─┐┬  ┌─┐─┐ ┬┌─┐┌┬┐ " + S + "3╔═╗╔═╗   ", S + "b  ╠╦╝├┤ │  ├─┤┌┴┬┘├┤  ││ " + S + "3╠═╣║     ",
                S + "b  ╩╚═└─┘┴─┘┴ ┴┴ └─└─┘─┴┘ " + S + "3╩ ╩╚═╝   "}
                : new String[]{"  " + Text.BRAND + "  ", "  ", "  "};
        List<String> lines = List.of(
                "",
                logo[0] + S + "f" + RelaxedInfo.NAME + S + "7 network module " + S + "8v" + S + "f" + RelaxedInfo.VERSION,
                logo[1] + S + "7Proxy " + S + "f" + proxyVersion + bar + S + "7channel " + S + "f" + RelaxedInfo.CHANNEL,
                logo[2] + S + "7Secret " + secret + bar + S + "7Geyser " + found(bedrock.geyserPresent())
                        + S + "7, Floodgate " + found(bedrock.floodgatePresent()),
                "  " + S + "8" + count(profiles.size(), "profile") + bar + S + "8" + count(bans.size(), "ban") + bar
                        + S + "8alert relay " + (config.alerts().relay() ? "on" : "off") + bar + S + "8/racn for commands",
                "");
        ConsoleCommandSource console = proxy.getConsoleCommandSource();
        for (String l : lines) console.sendMessage(Text.legacy(l));
        if (secretGenerated) printSecretBox(config.secret());
    }

    private static String found(boolean present) {
        return present ? S + "adetected" : S + "8not installed";
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private void printSecretBox(String secret) {
        List<String> lines = new ArrayList<>(List.of(
                S + "e" + S + "lRelaxed AC: a new network secret was generated",
                "",
                S + "fCopy it into EVERY backend server's Relaxed AC config:",
                S + "7  plugins/RelaxedAC/config.yml  " + (ConsoleBox.unicode() ? "→" : "->") + "  " + S + "fnetwork.secret",
                "",
                S + "7  secret: " + S + "a" + S + "l\"" + secret + "\"",
                "",
                S + "7Stored in " + S + "f" + dataDir.resolve(ConfigLoader.FILE_NAME).toString().replace('\\', '/'),
                S + "7Zones with a different secret are ignored (their messages are dropped).",
                S + "cKeep it private: whoever has it can forge alerts and punishments."));
        ConsoleCommandSource console = proxy.getConsoleCommandSource();
        for (String l : ConsoleBox.box(S + "6", lines)) console.sendMessage(Text.legacy(l));
    }
}
