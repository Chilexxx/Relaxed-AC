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
            if (viewer.hasPermission("relaxedac.command.settings") || viewer.hasPermission("relaxedac.admin")) {
                // from /rac settings: back there without closing the menu (beside "previous page" on later pages)
                m.set(page > 0 ? 46 : 45, Menu.item(Material.ARROW, "§fBack to settings"), e -> plugin.settingsMenus().openMain(viewer));
            }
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
        lore.addAll(reviewSummary(s.open(), s.looking()));
        lore.add("");
        lore.add("§eClick for details");
        ItemStack it = Menu.item(Material.PLAYER_HEAD, summaryMark(s.open(), s.looking()) + "§f" + s.name(), lore);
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
            int open = 0, looking = 0;
            for (FlagStore.CheckSummary c : checks) {
                total += c.flags();
                if (slot >= 45) break;
                List<String> lore = new ArrayList<>(List.of("§7Highest: " + dev.relaxedac.common.style.Certainty.label(c.check(), "", c.maxVl()),
                        "§7Last flag: §f" + ago(c.lastTime())));
                lore.addAll(reviewSummary(c.open(), c.looking()));
                lore.add("");
                lore.add("§eClick for the timeline");
                m.set(slot++, Menu.item(icon(c.check()), summaryMark(c.open(), c.looking()) + "§f" + cap(c.check()) + " §8x" + c.flags(), lore),
                        e -> openTimeline(viewer, uuid, name, days, c.check(), 0));
                open += c.open();
                looking += c.looking();
            }
            int notReviewed = open;
            if (notReviewed > 0) {
                m.set(47, Menu.item(Material.LIME_DYE, "§aMark all as handled", "§7" + notReviewed + " flags of the last " + days
                        + " days nobody marked yet", "§7become §ahandled§7 by you.", "§8Flags someone marked keep their mark.", "",
                        "§eShift-click to do it"), e -> {
                    if (!e.isShiftClick()) return;
                    long now = System.currentTimeMillis();
                    mark(viewer, uuid, name, now - days * 86_400_000L, now, FlagStore.HANDLED, true, "flags",
                            () -> openPlayer(viewer, uuid, name, days));
                });
            } else if (looking > 0) {
                m.set(47, Menu.item(Material.YELLOW_DYE, "§e● " + looking + " flags are being looked into", "§7Every other flag is handled.",
                        "§7Shift-click them in the timeline when they are done."));
            } else if (!checks.isEmpty()) {
                m.set(47, Menu.item(Material.LIME_DYE, "§a✔ Every flag is handled"));
            }
            m.set(45, Menu.item(Material.ARROW, "§fBack"), e -> openPlayers(viewer, days, 0));
            m.set(49, Menu.item(Material.WRITABLE_BOOK, "§fAll flags §8(" + total + ")", "§eClick for the full timeline"),
                    e -> openTimeline(viewer, uuid, name, days, null, 0));
            m.set(53, Menu.item(Material.CLOCK, "§fPeriod: §b" + days + " days", "§7Click to switch"),
                    e -> openPlayer(viewer, uuid, name, nextPeriod(days)));
            var clipList = plugin.replays() == null ? List.<dev.relaxedac.bukkit.replay.ReplayStore.Entry>of() : plugin.replays().list(uuid);
            if (!clipList.isEmpty()) {
                m.set(51, Menu.item(Material.SPYGLASS, "§fReplays §8(" + clipList.size() + ")", "§7Every saved clip of " + name + ",",
                        "§7newest first.", "", "§eClick to pick one"), e -> openReplays(viewer, uuid, name, days, 0));
            }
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
            // Flags of one moment are one item: a burst of 20 is one line, not a page. A moment is what one replay clip
            // shows (a long fight or flight is several clips, each its own item with its own replay); flags no clip
            // shows go together when each is within 3 s of the next, for 10 s at most.
            var clips = plugin.replays() == null ? List.<dev.relaxedac.bukkit.replay.ReplayStore.Entry>of() : plugin.replays().list(uuid);
            List<List<FlagStore.Row>> groups = new ArrayList<>();
            List<dev.relaxedac.bukkit.replay.ReplayStore.Entry> groupClips = new ArrayList<>();
            for (int i = 0; i < Math.min(PAGE, rows.size()); i++) {
                FlagStore.Row r = rows.get(i);
                var c = clips.isEmpty() ? null : plugin.replays().clipFor(clips, r.time());
                List<FlagStore.Row> last = groups.isEmpty() ? null : groups.get(groups.size() - 1);
                boolean join = false;
                if (last != null) {
                    var lastClip = groupClips.get(groupClips.size() - 1);
                    join = c != null || lastClip != null ? java.util.Objects.equals(c, lastClip)
                            : Math.abs(last.get(last.size() - 1).time() - r.time()) <= 3000 && Math.abs(last.get(0).time() - r.time()) <= 10_000;
                }
                if (join) {
                    last.add(r);
                } else {
                    groups.add(new ArrayList<>(List.of(r)));
                    groupClips.add(c);
                }
            }
            for (int i = 0; i < groups.size(); i++) {
                List<FlagStore.Row> g = groups.get(i);
                FlagStore.Row r = g.get(0);
                dev.relaxedac.bukkit.replay.ReplayStore.Entry clip = groupClips.get(i);
                if (g.size() > 1) {
                    groupItem(m, i, viewer, uuid, name, g, clip, () -> openTimeline(viewer, uuid, name, days, check, page));
                    continue;
                }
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
                lore.add("");
                lore.add(reviewLine(r.review()));
                if (here) lore.add("§eLeft click: teleport there");
                if (clip != null) lore.add("§eRight click: watch the replay");
                lore.add("§eShift-click: " + nextLabel(r.review()));
                var replayClip = clip;
                Runnable reopen = () -> openTimeline(viewer, uuid, name, days, check, page);
                m.set(i, Menu.item(r.details() != null && r.details().startsWith("[calibrating]") ? Material.GRAY_DYE : icon(r.check()),
                        reviewMark(r.review()) + "§f" + (r.check().equalsIgnoreCase("cortex") ? r.type() : cap(r.check()) + " §7(" + r.type() + ")")
                                + (r.merged() > 1 ? " §8x" + r.merged() : ""), lore), e -> {
                    if (e.isShiftClick()) {
                        mark(viewer, uuid, name, r.time(), r.time(), next(r.review()), false, what(r), reopen);
                        return;
                    }
                    if (e.isRightClick() && replayClip != null) {
                        viewer.closeInventory();
                        plugin.replayViewer().playFile(viewer, replayClip.file(), 1.0);
                        return;
                    }
                    if (!here) return;
                    viewer.closeInventory();
                    viewer.performCommand(r.place().command(viewer.getWorld().getName()).substring(1));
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

    /** Every saved clip of a player, newest first: click one to watch it. */
    public void openReplays(Player viewer, UUID uuid, String name, int days, int page) {
        var clips = plugin.replays() == null ? List.<dev.relaxedac.bukkit.replay.ReplayStore.Entry>of() : plugin.replays().list(uuid);
        Menu m = new Menu(6, "§8" + name + " §7· replays §8· p" + (page + 1));
        for (int i = 0; i < PAGE && page * PAGE + i < clips.size(); i++) {
            var c = clips.get(page * PAGE + i);
            String[] what = c.label().split("-", 2);
            String title = cap(what[0]) + (what.length > 1 ? " §7(" + what[1] + ")" : "");
            m.set(i, Menu.item(icon(what[0].toLowerCase(Locale.ROOT)), "§f" + title,
                    "§7Flagged: §f" + ago(c.time() + plugin.replays().secondsBefore() * 1000L)
                            + " §8(" + TIME.format(Instant.ofEpochMilli(c.time() + plugin.replays().secondsBefore() * 1000L)) + ")",
                    "§7Length: §f" + Math.max(1, (c.end() - c.time() + 500) / 1000) + " s §8(" + Math.max(1, c.bytes() / 1024) + " KB)",
                    "", "§eClick to watch §8(only you see it)"), e -> {
                viewer.closeInventory();
                plugin.replayViewer().playFile(viewer, c.file(), 1.0);
            });
        }
        if (clips.isEmpty()) m.set(22, Menu.item(Material.LIME_DYE, "§aNo replays saved"));
        nav(m, viewer, page, clips.size() > (page + 1) * PAGE, days, (d, pg) -> openReplays(viewer, uuid, name, d, pg));
        m.set(49, Menu.item(Material.ARROW, "§fBack to " + name), e -> openPlayer(viewer, uuid, name, days));
        m.open(viewer);
    }

    /** Several flags at one moment as one item: what they were, when, and the replay of that moment. */
    private void groupItem(Menu m, int slot, Player viewer, UUID uuid, String name, List<FlagStore.Row> g,
                           dev.relaxedac.bukkit.replay.ReplayStore.Entry clip, Runnable reopen) {
        FlagStore.Row first = g.get(g.size() - 1), newest = g.get(0);
        java.util.LinkedHashMap<String, Integer> kinds = new java.util.LinkedHashMap<>();
        java.util.Map<String, int[]> counts = new java.util.LinkedHashMap<>();
        int total = 0;
        for (FlagStore.Row x : g) {
            int n = Math.max(1, x.merged());
            total += n;
            kinds.merge(x.check().equalsIgnoreCase("cortex") ? x.type() : cap(x.check()) + " (" + x.type() + ")", n, Integer::sum);
            counts.computeIfAbsent(x.check() + "|" + x.type(), k -> new int[1])[0] += n;
        }
        // named after what it most likely was: a flight is Fly, not the AirJump or TinyMove it set off too
        String mainKey = dev.relaxedac.bukkit.alert.MainKind.pick(counts);
        FlagStore.Row main = newest;
        for (FlagStore.Row x : g) {
            if ((x.check() + "|" + x.type()).equals(mainKey)) {
                main = x;
                break;
            }
        }
        FlagStore.Row top = main;
        List<java.util.Map.Entry<String, Integer>> sortedKinds = new ArrayList<>(kinds.entrySet());
        sortedKinds.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        kinds.clear();
        for (var k : sortedKinds) kinds.put(k.getKey(), k.getValue());
        List<String> lore = new ArrayList<>();
        int shown = 0;
        for (var k : kinds.entrySet()) {
            if (shown++ == 6) {
                lore.add("§8 ... and " + (kinds.size() - 6) + " more kinds");
                break;
            }
            lore.add("§7 • §f" + k.getKey() + (k.getValue() > 1 ? " §8x" + k.getValue() : ""));
        }
        lore.add("");
        lore.addAll(Menu.wrap("§f", dev.relaxedac.common.style.PlainReason.of(main.check(), main.type(), main.details()), 40));
        lore.add("");
        lore.add("§7Sure: " + dev.relaxedac.common.style.Certainty.label(main.check(), main.type(), main.vl()));
        lore.add("§7When: §f" + ago(newest.time()) + " §8(" + TIME.format(Instant.ofEpochMilli(first.time())) + ", "
                + String.format(Locale.ROOT, "%.1f", (newest.time() - first.time()) / 1000.0) + " s)");
        boolean here = newest.place().known() && (newest.server() == null || newest.server().equals(plugin.network().zoneName()));
        if (newest.place().known()) lore.add("§7Where: §f" + newest.place().text() + " §8(" + newest.place().world() + ")");
        if (newest.client() != null && !newest.client().isEmpty() && !newest.client().equals("unknown")) lore.add("§7Client: " + clientColor(newest.client()) + newest.client());
        // the moment's mark: the same on all its flags, or partly
        FlagStore.Review shared = newest.review();
        int marked = 0;
        boolean same = true;
        java.util.LinkedHashSet<String> who = new java.util.LinkedHashSet<>();
        for (FlagStore.Row x : g) {
            if (x.review() != null) {
                marked++;
                who.add(x.review().staff());
            }
            if (!sameStatus(x.review(), shared)) same = false;
        }
        lore.add("");
        if (same) lore.add(reviewLine(shared));
        else lore.add("§7Partly reviewed §8(" + marked + " of " + g.size() + ") §7by §f" + String.join("§7, §f", who));
        if (same && who.size() > 1) lore.add("§7Marked by §f" + String.join("§7, §f", who));
        if (here) lore.add("§eLeft click: teleport there");
        if (clip != null) lore.add("§eRight click: watch the replay");
        FlagStore.Review basis = same ? shared : null;
        lore.add("§eShift-click: " + nextLabel(basis));
        String title = dev.relaxedac.bukkit.alert.AlertManager.shortLabel(main.check(), main.type())
                + (kinds.size() > 1 ? " §7+" + (kinds.size() - 1) + " more" : "") + " §8· " + total + " flags";
        org.bukkit.inventory.ItemStack it = Menu.item(icon(main.check()), (same ? reviewMark(shared) : "") + "§f" + title, lore);
        it.setAmount(Math.min(64, total));
        m.set(slot, it, e -> {
            if (e.isShiftClick()) {
                mark(viewer, uuid, name, first.time(), newest.time(), next(basis), false, what(top), reopen);
                return;
            }
            if (e.isRightClick() && clip != null) {
                viewer.closeInventory();
                plugin.replayViewer().playFile(viewer, clip.file(), 1.0);
                return;
            }
            if (!here) return;
            viewer.closeInventory();
            viewer.performCommand(newest.place().command(viewer.getWorld().getName()).substring(1));
        });
    }

    // ------------------------------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------------------------------

    /** Marks the flags of {@code uuid} from..to, tells the staff and shows the menu again with the new marks. */
    private void mark(Player viewer, UUID uuid, String name, long from, long to, String status, boolean onlyOpen, String what, Runnable reopen) {
        plugin.history().mark(uuid, from, to, status, viewer.getName(), onlyOpen).thenAccept(n -> {
            announce(plugin, viewer.getName(), name, status, "flags".equals(what) ? "flags §8(" + n + ")"
                    : n > 1 ? what + " flags §8(" + n + ")" : what + " flag");
            onPlayerThread(viewer, reopen);
        }).exceptionally(t -> {
            error(viewer, t);
            return null;
        });
    }

    /** "Staff is looking into X's Reach flag" to the staff with alerts on here (and to whoever marked it). */
    public static void announce(RelaxedAC plugin, String staff, String player, String status, String what) {
        String line = "§8[§bRAC§8] §f" + staff + (status == null ? " §7unmarked §f" + player + "§7's " + what + "§7: not reviewed again"
                : FlagStore.LOOKING.equals(status) ? " §eis looking into §f" + player + "§7's " + what
                : " §7marked §f" + player + "§7's " + what + " §ahandled");
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName().equals(staff) || (p.hasPermission("relaxedac.alerts") && plugin.alerts().enabledFor(p))) p.sendMessage(line);
        }
        plugin.getLogger().info(org.bukkit.ChatColor.stripColor(line));
    }

    private static String what(FlagStore.Row r) {
        return r.check().equalsIgnoreCase("cortex") ? r.type() : cap(r.check());
    }

    /** Not reviewed → looking into → handled → not reviewed. */
    public static String next(FlagStore.Review r) {
        if (r == null) return FlagStore.LOOKING;
        return FlagStore.LOOKING.equals(r.status()) ? FlagStore.HANDLED : null;
    }

    private static String nextLabel(FlagStore.Review r) {
        String n = next(r);
        return n == null ? "unmark (not reviewed again)" : FlagStore.LOOKING.equals(n) ? "mark §e\"looking into\"" : "mark §a\"handled\"";
    }

    /** The lore of a player or check: what is still to look at. */
    private static List<String> reviewSummary(int open, int looking) {
        List<String> out = new ArrayList<>();
        if (open > 0) out.add("§eNot reviewed: §f" + open);
        if (looking > 0) out.add("§e● Being looked into: §f" + looking);
        if (open == 0 && looking == 0) out.add("§a✔ All handled");
        return out;
    }

    private static String summaryMark(int open, int looking) {
        return open > 0 ? "" : looking > 0 ? "§e● " : "§a✔ ";
    }

    private static String reviewLine(FlagStore.Review r) {
        if (r == null) return "§8Not reviewed yet";
        return (FlagStore.LOOKING.equals(r.status()) ? "§e● Looking into" : "§a✔ Handled") + " §7by §f" + r.staff() + " §8(" + ago(r.at()) + ")";
    }

    private static String reviewMark(FlagStore.Review r) {
        if (r == null) return "";
        return FlagStore.LOOKING.equals(r.status()) ? "§e● " : "§a✔ ";
    }

    private static boolean sameStatus(FlagStore.Review a, FlagStore.Review b) {
        return a == null ? b == null : b != null && a.status().equals(b.status());
    }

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
