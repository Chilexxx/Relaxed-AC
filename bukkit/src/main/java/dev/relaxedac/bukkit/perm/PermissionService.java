package dev.relaxedac.bukkit.perm;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.data.RacPlayer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Reads what each player is allowed to do from their permissions. Works with LuckPerms and any other
 * permissions plugin (it only uses the Bukkit permission API); with LuckPerms present it also listens for
 * permission changes so a {@code /lp user ... permission set} applies at once instead of within
 * {@code refresh-seconds}.
 *
 * <p>Only permissions that are explicitly granted count ({@code isPermissionSet && hasPermission}): being
 * op never allows anything, because Bukkit reports every unregistered permission as granted to ops.
 */
public final class PermissionService {
    public static final String BYPASS = "relaxedac.bypass";
    public static final String LEGACY_EXEMPT = "relaxedac.exempt";
    public static final String CHECK_PREFIX = "relaxedac.bypass.";
    private static final String WILDCARD_PROBE = "relaxedac.internal.wildcard-probe";
    public static final List<String> CHECKS = List.of("simulation", "groundspoof", "envelope", "timer", "vehicle", "badpackets",
            "inventory", "cortex", "reach", "hitbox", "wallhit", "multiaura", "noswing", "badattack", "fastbreak", "nuker",
            "interact", "place");

    private final RelaxedAC plugin;
    private volatile Settings settings = new Settings(true, 5, true, defaultExtra());
    private boolean luckPermsHooked;

    record Settings(boolean enabled, int refreshSeconds, boolean ignoreWildcards, Map<Behaviour, List<String>> extra) {
    }

    public PermissionService(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    /** Used when config.yml has no permissions.allow section (configs written by older versions). */
    private static Map<Behaviour, List<String>> defaultExtra() {
        Map<Behaviour, List<String>> m = new EnumMap<>(Behaviour.class);
        m.put(Behaviour.FLY, List.of("essentials.fly", "cmi.command.fly"));
        m.put(Behaviour.SPEED, List.of("essentials.speed", "cmi.command.speed"));
        return m;
    }

    public void load(ConfigurationSection root) {
        ConfigurationSection s = root.getConfigurationSection("permissions");
        Map<Behaviour, List<String>> extra = defaultExtra();
        boolean enabled = true, ignoreWildcards = true;
        int refresh = 5;
        if (s != null) {
            enabled = s.getBoolean("enabled", true);
            refresh = Math.max(1, s.getInt("refresh-seconds", 5));
            ignoreWildcards = s.getBoolean("ignore-wildcard-permissions", true);
            ConfigurationSection allow = s.getConfigurationSection("allow");
            // (Bukkit hands out an empty section when the key only exists in the jar's default config)
            if (allow != null && !allow.getKeys(false).isEmpty()) {
                extra.clear(); // the server's own list replaces the defaults
                for (String key : allow.getKeys(false)) {
                    Behaviour b = Behaviour.byId(key);
                    if (b == null) {
                        plugin.getLogger().warning("permissions.allow: unknown behaviour '" + key + "' (valid: "
                                + String.join(", ", ids()) + ")");
                        continue;
                    }
                    List<String> perms = new ArrayList<>();
                    for (String p : allow.getStringList(key)) if (p != null && !p.isBlank()) perms.add(p.trim().toLowerCase(Locale.ROOT));
                    if (!perms.isEmpty()) extra.put(b, List.copyOf(perms));
                }
            }
        }
        settings = new Settings(enabled, refresh, ignoreWildcards, extra);
    }

    public int refreshTicks() { return settings.refreshSeconds() * 20; }

    /**
     * Registers our nodes with default FALSE so ops do not get them implicitly and permission plugins
     * (LuckPerms web editor, tab completion) know about them.
     */
    public void registerNodes() {
        PluginManager pm = Bukkit.getPluginManager();
        register(pm, BYPASS, "Never checked by Relaxed AC");
        for (String c : CHECKS) register(pm, CHECK_PREFIX + c, "Never flagged by the Relaxed AC '" + c + "' check");
        for (Behaviour b : Behaviour.values()) register(pm, b.node(), "Allowed: " + b.description);
        register(pm, WILDCARD_PROBE, "Internal: detects wildcard (*) grants. Never grant this.");
    }

    private static void register(PluginManager pm, String node, String description) {
        if (pm.getPermission(node) != null) return;
        try {
            pm.addPermission(new Permission(node, description, PermissionDefault.FALSE));
        } catch (IllegalArgumentException ignored) {
            // registered concurrently
        }
    }

    /** Reads the player's allowances. Must run on the thread that owns the player (main / Folia region). */
    public Allowances compute(Player p) {
        Settings s = settings;
        if (!s.enabled()) return Allowances.NONE;
        boolean wildcard = granted(p, WILDCARD_PROBE);
        if (wildcard && s.ignoreWildcards()) return new Allowances(false, 0L, Set.of(), true);
        if (granted(p, BYPASS) || granted(p, LEGACY_EXEMPT)) return new Allowances(true, 0L, Set.of(), false);
        long mask = 0;
        for (Behaviour b : Behaviour.values()) {
            if (granted(p, b.node())) {
                mask |= Allowances.bit(b);
                continue;
            }
            List<String> extra = s.extra().get(b);
            if (extra == null) continue;
            for (String node : extra) {
                if (granted(p, node)) {
                    mask |= Allowances.bit(b);
                    break;
                }
            }
        }
        Set<String> checks = null;
        for (String c : CHECKS) {
            if (granted(p, CHECK_PREFIX + c)) {
                if (checks == null) checks = new HashSet<>();
                checks.add(c);
            }
        }
        return new Allowances(false, mask, checks == null ? Set.of() : Set.copyOf(checks), false);
    }

    private static boolean granted(Player p, String node) {
        try {
            return p.isPermissionSet(node) && p.hasPermission(node);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Refreshes one player on its own thread and hands the result to its Netty thread. */
    public void refresh(RacPlayer rp) {
        Player bukkit = rp.bukkit;
        plugin.scheduler().runAtEntity(bukkit, () -> {
            if (!bukkit.isOnline()) return;
            Allowances a = compute(bukkit);
            rp.setAllowances(a);
        });
    }

    public void refreshAll() {
        for (RacPlayer rp : plugin.players()) refresh(rp);
    }

    // ------------------------------------------------------------------------------------------
    // LuckPerms: refresh as soon as a user's or group's permissions change
    // ------------------------------------------------------------------------------------------

    /** Subscribes to LuckPerms recalculation events through its API, by reflection (no compile dependency). */
    public void hookLuckPerms() {
        if (luckPermsHooked) return;
        Plugin lp = Bukkit.getPluginManager().getPlugin("LuckPerms");
        if (lp == null || !lp.isEnabled()) return;
        try {
            ClassLoader cl = lp.getClass().getClassLoader();
            Class<?> provider = Class.forName("net.luckperms.api.LuckPermsProvider", true, cl);
            Object api = provider.getMethod("get").invoke(null);
            Class<?> apiCls = Class.forName("net.luckperms.api.LuckPerms", true, cl);
            Object bus = apiCls.getMethod("getEventBus").invoke(api);
            Class<?> busCls = Class.forName("net.luckperms.api.event.EventBus", true, cl);
            Method subscribe = busCls.getMethod("subscribe", Object.class, Class.class, Consumer.class);

            Class<?> userEvent = Class.forName("net.luckperms.api.event.user.UserDataRecalculateEvent", true, cl);
            Method getUser = userEvent.getMethod("getUser");
            Method getUniqueId = Class.forName("net.luckperms.api.model.user.User", true, cl).getMethod("getUniqueId");
            Consumer<Object> onUser = ev -> {
                try {
                    UUID id = (UUID) getUniqueId.invoke(getUser.invoke(ev));
                    RacPlayer rp = plugin.player(id);
                    if (rp != null) refresh(rp);
                } catch (Throwable ignored) {
                }
            };
            subscribe.invoke(bus, plugin, userEvent, onUser);

            // a group edit changes every member: refresh everyone (cheap: a few hasPermission calls each)
            Class<?> groupEvent = Class.forName("net.luckperms.api.event.group.GroupDataRecalculateEvent", true, cl);
            Consumer<Object> onGroup = ev -> refreshAll();
            subscribe.invoke(bus, plugin, groupEvent, onGroup);
            luckPermsHooked = true;
            plugin.getLogger().info("LuckPerms found: permission allowances update the moment they change");
        } catch (Throwable t) {
            plugin.getLogger().log(Level.INFO, "LuckPerms present but its event API could not be bound (" + t
                    + "); allowances refresh every " + settings.refreshSeconds() + " s instead");
        }
    }

    public boolean luckPermsHooked() { return luckPermsHooked; }

    public static List<String> ids() {
        List<String> out = new ArrayList<>();
        for (Behaviour b : Behaviour.values()) out.add(b.id);
        return out;
    }
}
