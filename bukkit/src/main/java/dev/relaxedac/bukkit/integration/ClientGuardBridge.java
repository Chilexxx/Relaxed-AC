package dev.relaxedac.bukkit.integration;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

/**
 * Optional link to ClientGuard (the client fingerprinting plugin). When both run on a server, every
 * Relaxed AC flag records what ClientGuard said about the player's client at that moment (Vanilla,
 * Fabric with mods, "Meteor Client posing as Vanilla"...). Read-only and reflective: ClientGuard needs
 * no changes and is never required.
 */
public final class ClientGuardBridge {
    public record Info(String label, int score, boolean checked) {
        public static final Info NONE = new Info("", -1, false);
    }

    private Plugin plugin;
    private Field sessionsField;
    private Method identify;
    private Method score;
    private Field checkedAt;

    public ClientGuardBridge() {
        refresh();
    }

    /** (Re)binds to ClientGuard if it is enabled. */
    public void refresh() {
        Plugin p = Bukkit.getPluginManager().getPlugin("ClientGuard");
        if (p == null || !p.isEnabled()) {
            plugin = null;
            return;
        }
        try {
            Class<?> main = p.getClass();
            sessionsField = main.getDeclaredField("sessions");
            sessionsField.setAccessible(true);
            Class<?> session = Class.forName(main.getName() + "$Session", false, main.getClassLoader());
            identify = main.getDeclaredMethod("identify", Player.class, session);
            identify.setAccessible(true);
            score = session.getDeclaredMethod("score");
            score.setAccessible(true);
            checkedAt = session.getDeclaredField("checkedAt");
            checkedAt.setAccessible(true);
            plugin = p;
        } catch (Throwable t) {
            plugin = null;
        }
    }

    public boolean present() { return plugin != null; }

    /** Must be called on the player's thread (main / entity region): ClientGuard reads Bukkit state. */
    public Info info(Player player) {
        if (plugin == null) return Info.NONE;
        try {
            @SuppressWarnings("unchecked")
            Map<UUID, Object> sessions = (Map<UUID, Object>) sessionsField.get(plugin);
            Object s = sessions.get(player.getUniqueId());
            if (s == null) return Info.NONE;
            long checked = checkedAt.getLong(s);
            String label = (String) identify.invoke(plugin, player, s);
            int sc = (int) score.invoke(s);
            return new Info(label == null ? "" : label, sc, checked > 0);
        } catch (Throwable t) {
            return Info.NONE;
        }
    }
}
