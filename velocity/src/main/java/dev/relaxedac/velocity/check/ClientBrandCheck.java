package dev.relaxedac.velocity.check;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.PlayerClientBrandEvent;
import com.velocitypowered.api.proxy.Player;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.alert.AlertService;
import dev.relaxedac.velocity.config.CheckAction;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.punish.PunishmentService;
import dev.relaxedac.velocity.session.PlayerSession;
import dev.relaxedac.velocity.session.SessionManager;
import dev.relaxedac.velocity.util.Text;

import java.util.List;
import java.util.Optional;

/**
 * Flags hacked-client brands. The brand is matched case-insensitively against the blocklist
 * after removing the names of legitimate clients/loaders, so those can never cause a hit.
 * Bedrock players are never checked.
 */
public final class ClientBrandCheck {
    /** Legitimate brands; removed from the brand before matching. Longest first. */
    private static final List<String> SAFE = List.of("lunarclient", "neoforge", "labymod", "badlion", "feather",
            "vanilla", "fabric", "geyser", "forge", "quilt", "lunar");

    private final RelaxedVelocity plugin;
    private final SessionManager sessions;
    private final AlertService alerts;
    private final PunishmentService punishments;

    public ClientBrandCheck(RelaxedVelocity plugin, SessionManager sessions, AlertService alerts,
                            PunishmentService punishments) {
        this.plugin = plugin;
        this.sessions = sessions;
        this.alerts = alerts;
        this.punishments = punishments;
    }

    @Subscribe
    public void onBrand(PlayerClientBrandEvent event) {
        try {
            Player player = event.getPlayer();
            String brand = Text.clean(event.getBrand(), 128);
            PlayerSession session = sessions.of(player);
            session.brand(brand);

            RelaxedConfig.BrandCheck cfg = plugin.config().brand();
            if (!cfg.enabled() || plugin.bedrock().isBedrock(player.getUniqueId())) return;
            if (dev.relaxedac.velocity.perm.ProxyAllowances.allowed(player, "ClientBrand")) return;
            Optional<String> hit = match(brand, cfg.blocklist());
            if (hit.isEmpty() || !session.flagOnce("brand:" + hit.get())) return;

            boolean punish = cfg.action() != CheckAction.ALERT;
            alerts.proxyAlert(player, "ClientBrand", "Blocklist", 1, 1,
                    "brand=" + Text.clean(brand, 48) + " matched '" + hit.get() + "'", punish);
            punishments.applyCheckAction(player, cfg.action(), cfg.kickReason(), "ClientBrand");
        } catch (RuntimeException e) {
            plugin.logger().error("ClientBrand check failed", e);
        }
    }

    /**
     * The first blocklisted term in the brand, ignoring legitimate client names. A term must be a whole word of
     * the brand ("future" matches "future-client", not "futurecraft-pack"); only long, distinctive names
     * (9 letters or more, such as liquidbounce) also match inside a word.
     */
    private static final java.util.Set<String> SUFFIXES = java.util.Set.of("client", "hack", "hacks", "mod", "mods", "plus",
            "addon", "addons", "edition", "beta", "dev");

    private static boolean suffix(String rest) {
        return SUFFIXES.contains(rest) || rest.chars().allMatch(Character::isDigit);
    }

    static Optional<String> match(String brand, List<String> blocklist) {
        if (brand == null || brand.isEmpty()) return Optional.empty();
        String b = Text.lower(brand);
        for (String safe : SAFE) b = b.replace(safe, " ");
        java.util.Set<String> words = new java.util.HashSet<>(java.util.Arrays.asList(b.split("[^\\p{L}\\p{N}]+")));
        String squashed = b.replaceAll("[^\\p{L}\\p{N} ]+", "");
        for (String term : blocklist) {
            if (term.isEmpty()) continue;
            String t = term.replaceAll("[^\\p{L}\\p{N}]+", "");
            if (words.contains(term) || words.contains(t)) return Optional.of(term);
            if (!t.isEmpty()) {
                for (String w : words) {
                    // "meteorclient", "wurst7", "rusherhackplus": the name with a client suffix or a version
                    if (w.length() > t.length() && w.startsWith(t) && suffix(w.substring(t.length()))) return Optional.of(term);
                }
            }
            if (t.length() >= 9 && squashed.contains(t)) return Optional.of(term);
            if (!t.equals(term) && b.contains(term)) return Optional.of(term); // a multi-word term, as written
        }
        return Optional.empty();
    }
}
