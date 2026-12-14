package dev.relaxedac.api;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.perm.Behaviour;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * For other plugins: let players do what your plugin makes them do (a launch pad, a double jump, a minigame
 * ability) without Relaxed AC setting them back, and read what Relaxed AC knows about a player.
 * <p>
 * Grants are per plugin: each plugin only adds and removes its own, so two plugins never undo each other's. They
 * end after the given time, when you call {@link #clear}, or when the player leaves. All methods are thread safe.
 * <pre>
 *   // a launch pad: 3 seconds of flight and knockback the AC does not judge
 *   RelaxedACApi.allow(player, this, 3000, "fly", "knockback", "nofall");
 * </pre>
 * Listen to {@link RelaxedACFlagEvent} to see (or cancel) flags. Add {@code softdepend: [RelaxedAC]} to your
 * plugin.yml and check {@link #isAvailable()} first.
 */
public final class RelaxedACApi {
    private static volatile RelaxedAC plugin;

    private RelaxedACApi() {
    }

    /** Called by Relaxed AC itself. */
    public static void bind(RelaxedAC p) { plugin = p; }

    public static boolean isAvailable() { return plugin != null && plugin.isEnabled(); }

    private static RacPlayer player(Player p) {
        RelaxedAC pl = plugin;
        return pl == null || p == null ? null : pl.player(p.getUniqueId());
    }

    /** Not checked at all for {@code millis} ms (0: until {@link #clear}). */
    public static void exempt(Player player, Plugin by, long millis) {
        RacPlayer rp = player(player);
        if (rp != null) rp.apiGrant(by.getName(), true, 0L, until(millis));
    }

    /**
     * Allowed these behaviours for {@code millis} ms (0: until {@link #clear}): {@code movement fly speed step noslow
     * knockback nofall timer vehicle edgejump combat reach killaura criticals autoclicker aim world fastbreak nuker
     * build xray inventory packets autofish bot freecam} (see {@link #behaviours()}). Unknown names are ignored.
     */
    public static void allow(Player player, Plugin by, long millis, String... behaviours) {
        RacPlayer rp = player(player);
        if (rp == null) return;
        long mask = 0;
        for (String b : behaviours) {
            Behaviour be = Behaviour.byId(b == null ? "" : b.trim().toLowerCase(Locale.ROOT));
            if (be != null) mask |= dev.relaxedac.bukkit.perm.Allowances.maskOf(be);
        }
        if (mask != 0) rp.apiGrant(by.getName(), false, mask, until(millis));
    }

    /** Removes what {@code by} granted this player (exempt and allow). */
    public static void clear(Player player, Plugin by) {
        RacPlayer rp = player(player);
        if (rp != null) rp.apiClear(by.getName());
    }

    /** Not checked at all right now (any plugin, /rac exempt, an exempt world or relaxedac.bypass). */
    public static boolean isExempt(Player player) {
        RacPlayer rp = player(player);
        return rp != null && rp.exempt();
    }

    /** The violation level of one check ({@code simulation}, {@code reach}, ...); 0 when unknown. */
    public static double getViolationLevel(Player player, String check) {
        RacPlayer rp = player(player);
        if (rp == null) return 0;
        Check c = rp.checks().byName(check.toLowerCase(Locale.ROOT));
        return c == null ? 0 : c.vl;
    }

    /** Whether the player plays Bedrock (Geyser / Floodgate). */
    public static boolean isBedrock(Player player) {
        RacPlayer rp = player(player);
        return rp != null && rp.bedrock();
    }

    /** The client the player uses when ClientGuard tells (empty: unknown). */
    public static String getClient(Player player) {
        RacPlayer rp = player(player);
        return rp == null || rp.clientLabel == null ? "" : rp.clientLabel;
    }

    /** The names {@link #allow} takes. */
    public static List<String> behaviours() {
        List<String> out = new ArrayList<>();
        for (Behaviour b : Behaviour.values()) out.add(b.id);
        return out;
    }

    private static long until(long millis) {
        return millis <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + millis;
    }
}
