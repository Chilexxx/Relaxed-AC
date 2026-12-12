package dev.relaxedac.bukkit.gui;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.history.FlagStore;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * {@code /rac history} GUI: every player who flagged in the chosen period (heads, newest first) →
 * per-player overview by check → timeline of individual flags. Each flag shows the zone, VL, details,
 * ping and the client the player was using at that moment (ClientGuard's verdict, or the brand).
 * Queries run on the history reader threads; menus are opened on the player's own thread.
 */
public final class HistoryMenus {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int[] PERIODS = {1, 3, 7, 30};
    private static final int PAGE = 45;
    private final RelaxedAC plugin;

    public HistoryMenus(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    private void onPlayerThread(Player p, Runnable r) {
        plugin.scheduler().runAtEntity(p, r);
    }

    private void error(Player p, Throwable t) {
        onPlayerThread(p, () -> p.sendMessage("§8[§b§lRelaxed§3§lAC§8] §cHistory unavailable: " + t.getMessage()));
    }

    // ------------------------------------------------------------------------------------------
    // overview: flagged players
    // ------------------------------------------------------------------------------------------

    public void openPlayers(Player viewer, int days, int page) {
        plugin.history().flaggedPlayers(days, null, page * PAGE, PAGE + 1).thenAccept(list -> onPlayerThread(viewer, () -> {
            Menu m = new Menu(6, "§8Flagged §7· last " + days + (days == 1 ? " day" : " days") + " §8· page " + (page + 1));
            for (int i = 0; i < Math.min(PAGE, list.size()); i++) {
                FlagStore.PlayerSummary s = list.get(i);
                m.set(i, head(s), e -> openPlayer(viewer, s.uuid(), s.name(), days));
            }
            if (list.isEmpty()) {
                m.set(22, Menu.item(Material.LIME_DYE, "§aNobody flagged in the last " + days + " days"));
            }
            nav(m, viewer, page, list.size() > PAGE, days, (d, pg) -> openPlayers(viewer, d, pg));
            m.set(49, Menu.item(Material.CLOCK, "§fPeriod: §b" + days + (days == 1 ? " day" : " days"),
                    "§7Click to switch: 1 / 3 / 7 / 30 days"), e -> openPlayers(viewer, nextPeriod(days), 0));
            m.set(53, Menu.item(Material.BOOK, "§fSearch", "§7/rac history <name> [days]", "§7shows one player in chat"));
            m.open(viewer);
        })).exceptionally(t -> {
            error(viewer, t);
            return null;
        });
    }

    @SuppressWarnings("deprecation")
    private ItemStack head(FlagStore.PlayerSummary s) {
        List<String> lore = new ArrayList<>();
        lore.add("§7Flags: §f" + s.flags());
        if (s.topCheck() != null) lore.add("§7Mostly: §f" + cap(s.topCheck()));
        lore.add("§7Last: §f" + ago(s.lastTime()) + (s.lastServer() != null ? " §7on §f" + s.lastServer() : ""));
        lore.add("§7Client: " + clientColor(s.client()) + (s.client() == null || s.client().isEmpty() ? "unknown" : s.client()));
        if (s.bedrock()) lore.add("§2Bedrock player");
        lore.add("");
        lore.add("§eClick for details");
        ItemStack it = Menu.item(Material.PLAYER_HEAD, "§f" + s.name(), lore);
        if (it.getItemMeta() instanceof SkullMeta meta) {
            meta.setOwningPlayer(Bukkit.getOfflinePlayer(s.uuid()));
            it.setItemMeta(meta);
        }
        return it;
    }

    // ------------------------------------------------------------------------------------------
    // one player: flags per check
    // ------------------------------------------------------------------------------------------

    public void openPlayer(Player viewer, UUID uuid, String name, int days) {
        plugin.history().checksOf(uuid, days).thenAccept(checks -> onPlayerThread(viewer, () -> {
            Menu m = new Menu(6, "§8" + name + " §7· last " + days + " days");
            int slot = 0;
            int total = 0;
            for (FlagStore.CheckSummary c : checks) {
                total += c.flags();
                if (slot >= 45) break;
                m.set(slot++, Menu.item(icon(c.check()), "§f" + cap(c.check()) + " §8x" + c.flags(),
                        "§7Highest: " + dev.relaxedac.common.style.Certainty.label(c.check(), "", c.maxVl()),
                        "§7Last flag: §f" + ago(c.lastTime()),
                        "", "§eClick for the timeline"), e -> openTimeline(viewer, uuid, name, days, c.check(), 0));
            }
            m.set(45, Menu.item(Material.ARROW, "§fBack"), e -> openPlayers(viewer, days, 0));
            m.set(49, Menu.item(Material.WRITABLE_BOOK, "§fAll flags §8(" + total + ")", "§eClick for the full timeline"),
                    e -> openTimeline(viewer, uuid, name, days, null, 0));
            m.set(53, Menu.item(Material.CLOCK, "§fPeriod: §b" + days + " days", "§7Click to switch"),
                    e -> openPlayer(viewer, uuid, name, nextPeriod(days)));
            m.open(viewer);
        })).exceptionally(t -> {
            error(viewer, t);
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------
    // timeline: individual flags
    // ------------------------------------------------------------------------------------------

    public void openTimeline(Player viewer, UUID uuid, String name, int days, String check, int page) {
        plugin.history().history(uuid, days, check, page * PAGE, PAGE + 1).thenAccept(rows -> onPlayerThread(viewer, () -> {
            Menu m = new Menu(6, "§8" + name + " §7· " + (check == null ? "all flags" : cap(check)) + " §8· p" + (page + 1));
            for (int i = 0; i < Math.min(PAGE, rows.size()); i++) {
                FlagStore.Row r = rows.get(i);
                List<String> lore = new ArrayList<>();
                // one plain sentence and how sure it is; the numbers behind it are in flags.log
                lore.addAll(Menu.wrap("§f", dev.relaxedac.common.style.PlainReason.of(r.check(), r.type(), r.details()), 40));
                lore.add("");
                lore.add("§7Sure: " + dev.relaxedac.common.style.Certainty.label(r.check(), r.type(), r.vl()));
                lore.add("§7When: §f" + ago(r.time()) + " §8(" + TIME.format(Instant.ofEpochMilli(r.time())) + ")");
                lore.add("§7Ping: §f" + r.ping() + "ms" + (r.server() == null || r.server().isEmpty() ? "" : " §7on §f" + r.server()));
                boolean here = r.place().known() && (r.server() == null || r.server().equals(plugin.network().zoneName()));
                if (r.place().known()) lore.add("§7Where: §f" + r.place().text() + " §8(" + r.place().world() + ")");
                if (r.client() != null && !r.client().isEmpty() && !r.client().equals("unknown")) lore.add("§7Client: " + clientColor(r.client()) + r.client());
                if (r.clientScore() > 0) lore.add("§7ClientGuard score: §f" + r.clientScore());
                if (r.bedrock()) lore.add("§2Bedrock player");
                if (here) {
                    lore.add("");
                    lore.add("§eClick to teleport there");
                }
                m.set(i, Menu.item(r.details() != null && r.details().startsWith("[calibrating]") ? Material.GRAY_DYE : icon(r.check()),
                        "§f" + (r.check().equalsIgnoreCase("cortex") ? r.type() : cap(r.check()) + " §7(" + r.type() + ")")
                                + (r.merged() > 1 ? " §8x" + r.merged() : ""), lore), e -> {
                    if (!here) return;
                    viewer.closeInventory();
                    viewer.performCommand(r.place().command().substring(1));
                });
            }
            if (rows.isEmpty()) m.set(22, Menu.item(Material.LIME_DYE, "§aNo flags in this period"));
            nav(m, viewer, page, rows.size() > PAGE, days, (d, pg) -> openTimeline(viewer, uuid, name, d, check, pg));
            m.set(49, Menu.item(Material.ARROW, "§fBack to " + name), e -> openPlayer(viewer, uuid, name, days));
            m.open(viewer);
        })).exceptionally(t -> {
            error(viewer, t);
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------------

    private interface Pager {
        void open(int days, int page);
    }

    private static void nav(Menu m, Player viewer, int page, boolean hasNext, int days, Pager pager) {
        if (page > 0) m.set(45, Menu.item(Material.ARROW, "§fPrevious page"), e -> pager.open(days, page - 1));
        if (hasNext) m.set(52, Menu.item(Material.ARROW, "§fNext page"), e -> pager.open(days, page + 1));
    }

    private static int nextPeriod(int days) {
        for (int p : PERIODS) if (p > days) return p;
        return PERIODS[0];
    }

    private static Material icon(String check) {
        return switch (check) {
            case "reach", "hitbox", "wallhit", "multiaura", "noswing", "badattack" -> Material.IRON_SWORD;
            case "simulation", "groundspoof", "timer", "envelope" -> Material.FEATHER;
            case "vehicle" -> Material.OAK_BOAT;
            case "fastbreak", "nuker" -> Material.IRON_PICKAXE;
            case "interact", "place" -> Material.STONE;
            case "inventory" -> Material.CHEST;
            case "badpackets" -> Material.REDSTONE;
            case "cortex" -> Material.ENDER_EYE;
            default -> Material.PAPER;
        };
    }

    /** Green = vanilla, yellow = modded, red = a cheat client or something hiding itself. */
    private static String clientColor(String client) {
        if (client == null || client.isEmpty()) return "§8";
        String c = client.toLowerCase(Locale.ROOT);
        if (c.contains("posing") || c.contains("hides") || c.contains("bot") || c.contains("meteor") || c.contains("wurst")
                || c.contains("liquidbounce") || c.contains("aristois") || c.contains("rusherhack") || c.contains("thunderhack")
                || c.contains("future") || c.contains("impact") || c.contains("baritone") || c.contains("packet client")) return "§c";
        if (c.equals("vanilla")) return "§a";
        return "§e";
    }

    private static String ago(long time) {
        Duration d = Duration.ofMillis(Math.max(0, System.currentTimeMillis() - time));
        if (d.toMinutes() < 1) return d.toSeconds() + "s ago";
        if (d.toHours() < 1) return d.toMinutes() + "m ago";
        if (d.toDays() < 1) return d.toHours() + "h ago";
        return d.toDays() + "d ago";
    }

    private static String cap(String s) {
        return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
