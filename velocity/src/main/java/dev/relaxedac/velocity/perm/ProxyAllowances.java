package dev.relaxedac.velocity.perm;

import com.velocitypowered.api.permission.Tristate;
import com.velocitypowered.api.proxy.Player;

import java.util.Locale;

/**
 * Proxy-side counterpart of the Bukkit allowances: a player with {@code relaxedac.bypass} or
 * {@code relaxedac.bypass.<check>} (LuckPerms-Velocity or any Velocity permissions plugin) is never
 * flagged or punished by that proxy check. Only explicit grants count; holders of a wildcard ({@code *})
 * are checked normally, so an admin group with {@code *} still sees how the checks behave.
 */
public final class ProxyAllowances {
    private static final String PROBE = "relaxedac.internal.wildcard-probe";

    private ProxyAllowances() {
    }

    public static boolean allowed(Player p, String check) {
        try {
            if (explicit(p, PROBE)) return false;
            return explicit(p, "relaxedac.bypass") || explicit(p, "relaxedac.exempt")
                    || explicit(p, "relaxedac.bypass." + check.toLowerCase(Locale.ROOT));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean explicit(Player p, String node) {
        return p.getPermissionValue(node) == Tristate.TRUE;
    }
}
