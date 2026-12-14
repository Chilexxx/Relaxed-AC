package dev.relaxedac.bukkit.command;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.common.RelaxedInfo;
import dev.relaxedac.common.cortex.PlayerCortex;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** {@code /rac}: alerts, info, history, replay, review, verdict, exempt, perf, calibration, reload. */
public final class RacCommand implements TabExecutor, TabCompleter {
    private static final String P = "§8[§b§lRelaxed§3§lAC§8] §7";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final List<String> SUBS = List.of("alerts", "info", "cortex", "history", "settings", "verdict", "exempt", "perf", "calibration", "reload", "replay", "review");
    private final RelaxedAC plugin;

    /** Any one of these lets a player see the command. */
    public static String permissions() {
        StringBuilder b = new StringBuilder("relaxedac.admin");
        for (String s : SUBS) b.append(";relaxedac.command.").append(s);
        return b.toString();
    }

    public RacCommand(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender s, Command command, String label, String[] a) {
        if (a.length == 0) {
            s.sendMessage(P + RelaxedInfo.NAME + " §f" + RelaxedInfo.VERSION + " §7- /" + label + " <" + String.join("|", SUBS) + ">");
            return true;
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        String perm = sub.equals("review") ? "history" : sub; // marking flags goes with reading them
        if (!s.hasPermission("relaxedac.command." + perm) && !s.hasPermission("relaxedac.admin")) {
            s.sendMessage(P + "§cNo permission.");
            return true;
        }
        switch (sub) {
            case "alerts" -> {
                if (!(s instanceof Player p)) {
                    s.sendMessage(P + "Console always receives alerts.");
                    return true;
                }
                boolean on = plugin.alerts().toggle(p);
                s.sendMessage(P + "Alerts " + (on ? "§aenabled" : "§cdisabled"));
            }
            case "info" -> {
                RacPlayer rp = target(s, a);
                if (rp == null) return true;
                s.sendMessage(P + "§f" + rp.name + (rp.bedrock() ? " §2[Bedrock]" : "") + (rp.strictMovement() ? "" : " §e[lenient]")
                        + (rp.exempt() ? " §6[exempt]" : ""));
                if (s instanceof Player) {
                    info(s, rp);
                    return true;
                }
                s.sendMessage("§7 Ping §f" + rp.ping() + "ms §7(jitter " + rp.latency().jitterMillis() + "ms, " + rp.latency().pending()
                        + " in flight) §7Client §f" + (rp.clientLabel.isEmpty() ? rp.brand : rp.clientLabel));
                s.sendMessage("§7 Movement: §f" + rp.movement().describe());
                s.sendMessage("§7 Allowed by permission: §f" + rp.allowances().describe());
                s.sendMessage(String.format(Locale.ROOT, "§7 World: §f%d chunks §7Entities: §f%d §7Timer excess: §f%.1f",
                        rp.world().loadedChunks(), rp.entities().size(), rp.timer().worstExcess()));
                StringBuilder vl = new StringBuilder("§7 VL: ");
                for (Check c : rp.checks().all()) {
                    if (c.vl > 0.05) vl.append("§f").append(c.name).append("§7=").append(String.format(Locale.ROOT, "%.1f", c.vl)).append(' ');
                }
                s.sendMessage(vl.toString());
                PlayerCortex pc = rp.cortex().cortex();
                if (pc != null) s.sendMessage(String.format(Locale.ROOT, "§7 Cortex suspicion: §f%.0f%%", pc.suspicion() * 100));
            }
            case "cortex" -> {
                RacPlayer rp = target(s, a);
                if (rp == null) return true;
                // reads cached evaluations only, so it is safe from the command thread
                PlayerCortex pc = rp.cortex().cortex();
                if (pc != null && s instanceof Player) {
                    cortex(s, rp, pc);
                    return true;
                }
                String report = pc == null ? "Cortex is off for this player." : pc.report();
                for (String line : report.split("\n")) s.sendMessage("§7" + line);
            }
            case "history" -> history(s, a);
            case "settings" -> {
                if (s instanceof Player p) plugin.scheduler().runAtEntity(p, () -> plugin.settingsMenus().openMain(p));
                else s.sendMessage(P + "Open this in game, or edit plugins/RelaxedAC/config.yml and /rac reload.");
            }
            case "verdict" -> verdict(s, a);
            case "exempt" -> {
                RacPlayer rp = target(s, a);
                if (rp == null) return true;
                rp.setExempt(!rp.manuallyExempt());
                s.sendMessage(P + rp.name + " is " + (rp.exempt() ? "§6exempt" : "§achecked again")
                        + (rp.exempt() && !rp.manuallyExempt() ? " §7(relaxedac.bypass permission)" : ""));
            }
            case "perf" -> perf(s);
            case "replay" -> replay(s, a);
            case "review" -> review(s, a);
            case "calibration" -> {
                boolean cal = plugin.calibrating();
                long started = plugin.calibrationStarted() == 0 ? System.currentTimeMillis() : plugin.calibrationStarted();
                long hours = plugin.getConfig().getLong("cortex.calibration-hours", 48);
                double done = Math.min(1.0, (System.currentTimeMillis() - started) / (hours * 3_600_000.0));
                s.sendMessage(P + (cal ? String.format(Locale.ROOT, "§eCalibrating§7: %.0f%% of %d h. Heuristic findings are logged only.", done * 100, hours)
                        : "§aCalibrated§7: heuristics are active."));
                s.sendMessage("§7 Exact checks (movement, combat, packets, inventory) are always active.");
            }
            case "reload" -> {
                plugin.reload();
                s.sendMessage(P + "Configuration reloaded.");
            }
            default -> s.sendMessage(P + "Unknown sub-command.");
        }
        return true;
    }

    /**
     * /rac review &lt;player&gt; &lt;looking|handled|clear&gt;: every flag of the player still kept that nobody marked
     * (clear: every mark). /rac review &lt;player|uuid&gt; &lt;from&gt; &lt;to&gt; &lt;status&gt;: the flags of that
     * time span (ms), what the buttons after a replay run.
     */
    private void review(CommandSender s, String[] a) {
        if (!plugin.history().enabled()) {
            s.sendMessage(P + "§cFlag history is disabled (see history: in config.yml).");
            return;
        }
        if (a.length != 3 && a.length != 5) {
            s.sendMessage(P + "Usage: /rac review <player> <looking|handled|clear> §8- marks its flags; in /rac history: shift-click a flag");
            return;
        }
        String st = a[a.length - 1].toLowerCase(Locale.ROOT);
        String status = switch (st) {
            case "looking", "look", "looked" -> dev.relaxedac.bukkit.history.FlagStore.LOOKING;
            case "handled", "done" -> dev.relaxedac.bukkit.history.FlagStore.HANDLED;
            case "clear", "none" -> null;
            default -> "?";
        };
        if ("?".equals(status)) {
            s.sendMessage(P + "§cMark as looking, handled or clear.");
            return;
        }
        long from = 0, to = System.currentTimeMillis();
        if (a.length == 5) {
            try {
                from = Long.parseLong(a[2]);
                to = Long.parseLong(a[3]);
            } catch (NumberFormatException e) {
                s.sendMessage(P + "§cFrom and to are times in milliseconds.");
                return;
            }
        }
        long f0 = from, t0 = to;
        boolean all = a.length == 3;
        String staff = s instanceof Player p ? p.getName() : "Console";
        java.util.concurrent.CompletableFuture<java.util.UUID> who;
        try {
            who = java.util.concurrent.CompletableFuture.completedFuture(java.util.UUID.fromString(a[1]));
        } catch (IllegalArgumentException notUuid) {
            who = plugin.history().lookup(a[1]);
        }
        who.thenCompose(uuid -> {
            if (uuid == null) {
                s.sendMessage(P + "§cNo flags stored for " + a[1] + ".");
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }
            String name = Bukkit.getOfflinePlayer(uuid).getName() == null ? a[1] : Bukkit.getOfflinePlayer(uuid).getName();
            return plugin.history().mark(uuid, f0, t0, status, staff, all && status != null).thenAccept(n -> {
                if (n == 0) s.sendMessage(P + "No flags to mark" + (all && status != null ? " §8(all of " + name + "'s flags are marked already)" : "."));
                else dev.relaxedac.bukkit.gui.HistoryMenus.announce(plugin, staff, name, status, all ? "flags §8(" + n + ")" : n == 1 ? "flag" : n + " flags");
            });
        }).exceptionally(t -> {
            s.sendMessage(P + "§cCould not mark: " + t.getMessage());
            return null;
        });
    }

    /** /rac replay &lt;player&gt; [n] [speed] | /rac replay stop | /rac replay pov */
    private void replay(CommandSender s, String[] a) {
        if (a.length >= 2 && a[1].equalsIgnoreCase("stop")) {
            if (s instanceof Player p && !plugin.replayViewer().stop(p.getUniqueId(), true)) s.sendMessage(P + "No replay is playing.");
            return;
        }
        if (a.length >= 2 && a[1].equalsIgnoreCase("pov")) {
            if (s instanceof Player p && !plugin.replayViewer().pov(p.getUniqueId())) s.sendMessage(P + "No replay is playing.");
            return;
        }
        if (a.length < 2) {
            long[] u = plugin.replays().usage();
            s.sendMessage(P + "/rac replay <player> §8- the clips around its alerts; §7/rac replay <player> <n> [speed]§8 plays one; §7/rac replay pov§8 first person; §7/rac replay stop");
            s.sendMessage(String.format(Locale.ROOT, "§7 %d clips, %.1f MB on disk%s", u[1], u[0] / 1048576.0,
                    plugin.replays().recording() ? "" : " §c(recording is off: replay.enabled in config.yml)"));
            return;
        }
        java.util.UUID uuid = null;
        String name = a[1];
        Player online = Bukkit.getPlayerExact(a[1]);
        if (online != null) {
            uuid = online.getUniqueId();
            name = online.getName();
        } else {
            for (org.bukkit.OfflinePlayer op : Bukkit.getOfflinePlayers()) {
                if (op.getName() != null && op.getName().equalsIgnoreCase(a[1])) {
                    uuid = op.getUniqueId();
                    name = op.getName();
                    break;
                }
            }
        }
        if (uuid == null) {
            s.sendMessage(P + "§cNo player " + a[1] + " has played here.");
            return;
        }
        var clips = plugin.replays().list(uuid);
        if (clips.isEmpty()) {
            s.sendMessage(P + "No replays of " + name + " §8(a clip is saved when an alert about it is shown)");
            return;
        }
        if (a.length < 3) {
            // each with what staff made of its flags (handled, looked into, or nobody yet)
            String shown = name;
            List<long[]> spans = new ArrayList<>();
            for (int i = 0; i < Math.min(10, clips.size()); i++) spans.add(new long[]{clips.get(i).time(), clips.get(i).end()});
            plugin.history().reviewOf(uuid, spans).handle((rv, err) -> {
                s.sendMessage(P + "Replays of §f" + shown + "§7 (newest first, click one to watch):");
                for (int i = 0; i < spans.size(); i++) {
                    var c = clips.get(i);
                    var r = rv == null ? null : rv.get(i);
                    String cmd = "/rac replay " + shown + " " + (i + 1);
                    String line = "§8 " + (i + 1) + ". §c" + c.label().replace('-', ' ') + " §7" + dev.relaxedac.bukkit.replay.ReplayStore.ago(c.time())
                            + " §8(" + Math.max(1, (c.end() - c.time() + 500) / 1000) + " s) " + reviewTag(r);
                    if (s instanceof Player p) {
                        net.md_5.bungee.api.chat.BaseComponent[] parts = net.md_5.bungee.api.chat.TextComponent.fromLegacyText(line + " §e[watch]");
                        String hover = "§7Play it here (only you see it)\n§8" + cmd + " [speed 0.25-4]" + reviewHover(r);
                        for (var part : parts) {
                            part.setClickEvent(new net.md_5.bungee.api.chat.ClickEvent(net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND, cmd));
                            part.setHoverEvent(new net.md_5.bungee.api.chat.HoverEvent(net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT,
                                    new net.md_5.bungee.api.chat.hover.content.Text(hover)));
                        }
                        p.spigot().sendMessage(parts);
                    } else {
                        s.sendMessage(line);
                    }
                }
                return null;
            });
            return;
        }
        if (!(s instanceof Player staff)) {
            s.sendMessage(P + "Replays play in game.");
            return;
        }
        int n;
        double speed = 1.0;
        try {
            n = Integer.parseInt(a[2]);
            if (a.length >= 4) speed = Double.parseDouble(a[3]);
        } catch (NumberFormatException e) {
            s.sendMessage(P + "§c/rac replay <player> <n> [speed]");
            return;
        }
        if (n < 1 || n > clips.size()) {
            s.sendMessage(P + "§cThere are " + clips.size() + " replays of " + name + ".");
            return;
        }
        var entry = clips.get(n - 1);
        plugin.replayViewer().playFile(staff, entry.file(), speed);
        s.sendMessage(P + "Playing §f" + name + "§7 #" + n + " (" + entry.label().replace('-', ' ') + ", "
                + dev.relaxedac.bukkit.replay.ReplayStore.ago(entry.time()) + "). §8/rac replay stop");
    }

    private RacPlayer target(CommandSender s, String[] a) {
        if (a.length < 2) {
            s.sendMessage(P + "Usage: /rac " + a[0] + " <player>");
            return null;
        }
        Player p = Bukkit.getPlayerExact(a[1]);
        RacPlayer rp = p == null ? null : plugin.player(p.getUniqueId());
        if (rp == null) s.sendMessage(P + "§c" + a[1] + " is not online.");
        return rp;
    }

    /** A replay's review state in a few characters: handled, looked into, partly, or nothing (nobody marked it). */
    public static String reviewTag(dev.relaxedac.bukkit.history.FlagStore.SpanReview r) {
        if (r == null || !r.any()) return "";
        if (r.looking() > 0) return "§e● looking into";
        if (r.open() == 0) return "§a✔ handled";
        if (r.handled() > 0) return "§7◐ partly handled";
        return "";
    }

    /** Who marked a replay's flags, for its hover. */
    public static String reviewHover(dev.relaxedac.bukkit.history.FlagStore.SpanReview r) {
        if (r == null || !r.any()) return "";
        if (r.looking() > 0) return "\n§e● " + r.staff() + " is looking into it";
        if (r.open() == 0) return "\n§a✔ Handled by " + r.staff();
        if (r.handled() > 0) return "\n§7" + r.handled() + " of " + (r.open() + r.handled()) + " flags handled by " + r.staff();
        return "\n§8Nobody marked these flags yet";
    }

    /** {@code /rac info} for staff: what matters, in words. The console gets the numbers as well. */
    private void info(CommandSender s, RacPlayer rp) {
        String client = rp.clientLabel.isEmpty() ? rp.brand : rp.clientLabel;
        s.sendMessage("§7 Client: §f" + (client == null || client.isEmpty() ? "unknown" : client) + " §7· Ping: §f" + rp.ping() + "ms");
        List<Check> flagged = new ArrayList<>();
        for (Check c : rp.checks().all()) if (c.vl > 0.05) flagged.add(c);
        flagged.sort((x, y) -> Double.compare(y.vl, x.vl));
        if (flagged.isEmpty()) s.sendMessage("§7 Flags now: §anone");
        else s.sendMessage("§7 Flags now:");
        for (Check c : flagged) s.sendMessage("§7  - §f" + about(c.name) + " " + dev.relaxedac.common.style.Certainty.label(c.name, "", c.vl));
        PlayerCortex pc = rp.cortex().cortex();
        if (pc != null) {
            double q = pc.suspicion();
            s.sendMessage("§7 Cortex: " + (q >= 0.9 ? "§c" : q >= 0.5 ? "§6" : "§a") + Math.round(q * 100) + "% §8(/rac cortex " + rp.name + ")");
        }
        String allowed = rp.allowances().describe();
        if (!allowed.equals("nothing")) s.sendMessage("§7 Allowed by permission: §f" + allowed);
        if (!rp.strictMovement()) s.sendMessage("§7 Checked less strictly: this client plays through a translator");
        s.sendMessage("§8 All flags: /rac history " + rp.name);
    }

    private static String about(String check) {
        return switch (check) {
            case "simulation", "envelope" -> "Moves in a way the game does not allow";
            case "badpackets" -> "Sends things a normal game never sends";
            case "groundspoof" -> "Lies about standing on the ground";
            case "cortex" -> "Cortex";
            case "interact", "place" -> "Uses or places blocks in an impossible way";
            case "inventory" -> "Moves items in an impossible way";
            default -> Character.toUpperCase(check.charAt(0)) + check.substring(1);
        };
    }

    /** {@code /rac cortex} for staff: one line per kind of cheat. */
    private static void cortex(CommandSender s, RacPlayer rp, PlayerCortex pc) {
        s.sendMessage(P + "§f" + rp.name + " §7- does this player play like a program?");
        for (var d : dev.relaxedac.common.cortex.Detector.values()) {
            double p = pc.pValue(d);
            String name = switch (d) {
                case XRAY -> "X-ray";
                case AUTO_CLICKER -> "Auto clicker";
                case AIM -> "Aim";
                case AUTO_FISH -> "Fishing bot";
                case BOT -> "Bot or macro";
                case EDGE_JUMP -> "Edge jumps";
                case FREECAM -> "Freecam";
                case KILL_AURA -> "Kill aura";
                case CRYSTAL_AURA -> "Crystal aura";
            };
            String said = pc.explain(d).startsWith("no data") ? "§8nothing seen yet"
                    : p <= 1.0E-6 ? "§c§lcheating §r§7- " + dev.relaxedac.common.style.PlainReason.of("cortex", d.type, "")
                    : p <= 1.0E-3 ? "§6strange, not sure yet" : "§alooks normal";
            s.sendMessage("§7 " + name + ": " + said);
        }
        s.sendMessage("§8 Counts everything this player ever did here, also on earlier days.");
    }

    private void history(CommandSender s, String[] a) {
        if (!plugin.history().enabled()) {
            s.sendMessage(P + "§cFlag history is disabled (see history: in config.yml).");
            return;
        }
        int days = 3;
        if (a.length >= 3) {
            try {
                days = Math.max(1, Math.min(plugin.history().retentionDays(), Integer.parseInt(a[2])));
            } catch (NumberFormatException ignored) {
            }
        }
        int d = days;
        if (s instanceof Player viewer && (a.length == 1 || (a.length >= 2 && a[1].equalsIgnoreCase("gui")))) {
            plugin.historyMenus().openPlayers(viewer, d, 0);
            return;
        }
        if (s instanceof Player viewer && a.length >= 2 && !a[1].equalsIgnoreCase("all") && (a.length < 4 || !a[3].equalsIgnoreCase("chat"))) {
            plugin.history().lookup(a[1]).thenAccept(uuid -> {
                if (uuid == null) s.sendMessage(P + "§cNo flags stored for " + a[1] + ".");
                else plugin.historyMenus().openPlayer(viewer, uuid, a[1], d);
            });
            return;
        }
        if (a.length >= 2 && !a[1].equalsIgnoreCase("all")) {
            plugin.history().lookup(a[1]).thenCompose(uuid -> {
                if (uuid == null) {
                    s.sendMessage(P + "§cNo flags stored for " + a[1] + ".");
                    return java.util.concurrent.CompletableFuture.completedFuture(null);
                }
                return plugin.history().history(uuid, d, null, 0, 15).thenAccept(rows -> {
                    s.sendMessage(P + "§f" + a[1] + " §7- last " + d + " days, newest first:");
                    for (var r : rows) {
                        s.sendMessage(String.format(Locale.ROOT, "§8%s §7[%s] §f%s§7/%s §8x%d %s §8| §7%s %s",
                                TIME.format(Instant.ofEpochMilli(r.time())), r.server(), r.check(), r.type(), r.merged(),
                                dev.relaxedac.common.style.Certainty.label(r.check(), r.type(), r.vl()),
                                dev.relaxedac.common.style.PlainReason.of(r.check(), r.type(), r.details()), r.client() == null || r.client().isEmpty() ? "" : "§3" + r.client()));
                    }
                });
            }).exceptionally(t -> {
                s.sendMessage(P + "§cHistory query failed: " + t.getMessage());
                return null;
            });
            return;
        }
        plugin.history().flaggedPlayers(d, null, 0, 20).thenAccept(list -> {
            s.sendMessage(P + "Players flagged in the last " + d + " days:");
            for (var ps : list) {
                s.sendMessage(String.format(Locale.ROOT, "§f%s%s §7%d flags, mostly §f%s §7- last %s on %s §3%s", ps.name(),
                        ps.bedrock() ? " §2[BE]" : "", ps.flags(), ps.topCheck(), TIME.format(Instant.ofEpochMilli(ps.lastTime())),
                        ps.lastServer(), ps.client() == null ? "" : ps.client()));
            }
        }).exceptionally(t -> {
            s.sendMessage(P + "§cHistory query failed: " + t.getMessage());
            return null;
        });
    }

    private void verdict(CommandSender s, String[] a) {
        if (a.length < 3 || !(a[2].equalsIgnoreCase("cheater") || a[2].equalsIgnoreCase("legit"))) {
            s.sendMessage(P + "Usage: /rac verdict <player> <cheater|legit>");
            return;
        }
        RacPlayer rp = target(s, a);
        if (rp == null) return;
        if (s instanceof Player self && self.getUniqueId().equals(rp.uuid) && !s.hasPermission("relaxedac.verdict.self")) {
            s.sendMessage(P + "§cYou cannot give a verdict on yourself (needs relaxedac.verdict.self).");
            return;
        }
        boolean cheating = a[2].equalsIgnoreCase("cheater");
        rp.execute(() -> {
            PlayerCortex pc = rp.cortex().cortex();
            if (pc != null) pc.verdict(cheating);
        });
        plugin.history().recordVerdict(rp.uuid, rp.name, cheating ? "cheater" : "legit", s.getName());
        s.sendMessage(P + "Verdict for §f" + rp.name + "§7: " + (cheating ? "§ccheater" : "§alegit") + "§7. Cortex has been updated.");
    }

    private void perf(CommandSender s) {
        long sims = 0, nanos = 0, chunks = 0;
        for (RacPlayer rp : plugin.players()) {
            sims += rp.movement().simCount;
            nanos += rp.movement().simNanos;
            chunks += rp.world().loadedChunks();
        }
        Runtime rt = Runtime.getRuntime();
        // the anticheat's own memory: its copies of the world (shared sections once) and, per player, the replay
        // ring (~45 KB) and the checks, trackers and history (~60 KB)
        java.util.Set<dev.relaxedac.bukkit.engine.world.Section> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        long worldBytes = 0;
        for (RacPlayer rp : plugin.players()) worldBytes += rp.world().memoryBytes(seen);
        for (dev.relaxedac.bukkit.engine.world.Section sec : seen) worldBytes += sec.memoryBytes() + 32;
        long ownBytes = worldBytes + plugin.players().size() * 105_000L;
        s.sendMessage(P + "Performance");
        s.sendMessage(String.format(Locale.ROOT, "§7 Players §f%d §7Simulated ticks §f%d §7avg §f%.1fµs",
                plugin.players().size(), sims, sims == 0 ? 0.0 : nanos / 1000.0 / sims));
        s.sendMessage(String.format(Locale.ROOT, "§7 Anticheat memory §f≈%.1f MB §7(world copies §f%.1f MB§7: %d chunks, %d shared sections)",
                ownBytes / 1048576.0, worldBytes / 1048576.0, chunks, plugin.sectionCache().size()));
        s.sendMessage(String.format(Locale.ROOT, "§8 Whole server (every plugin and world): %d/%d MB in use",
                (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20));
        s.sendMessage(String.format(Locale.ROOT, "§7 History queue §f%d §7Network §f%s", plugin.history().queued(),
                plugin.network().active() ? "linked (" + plugin.network().zoneName() + ")" : "off"));
        // anticheat CPU on the network threads since the last /rac perf
        long now = System.nanoTime();
        long total = dev.relaxedac.bukkit.data.Perf.total();
        long ticks = dev.relaxedac.bukkit.data.Perf.ticks.sum();
        long tickNs = dev.relaxedac.bukkit.data.Perf.tickNanos.sum();
        long pin = dev.relaxedac.bukkit.data.Perf.packetsIn.sum(), pout = dev.relaxedac.bukkit.data.Perf.packetsOut.sum();
        long maxTick = dev.relaxedac.bukkit.data.Perf.takeMaxTick();
        int queue = plugin.ioQueue();
        if (perfAt != 0) {
            double secs = (now - perfAt) / 1e9;
            double core = (total - perfTotal) / 1e9 / secs * 100.0;
            long dt = ticks - perfTicks;
            s.sendMessage(String.format(Locale.ROOT, "§7 Anticheat CPU §f%.2f%% §7of one core over §f%.0fs §7(§f%.1fµs §7per player tick, slowest tick §f%.2fms§7)",
                    core, secs, dt == 0 ? 0.0 : (tickNs - perfTickNs) / 1000.0 / dt, maxTick / 1e6));
            s.sendMessage(String.format(Locale.ROOT, "§7 Packets §f%.0f§7/s in §f%.0f§7/s out §7Client ticks §f%.0f§7/s §7Worker queue §f%d",
                    (pin - perfIn) / secs, (pout - perfOut) / secs, dt / secs, queue));
            plugin.getLogger().info(String.format(Locale.ROOT, "[perf] players=%d core=%.3f usPerTick=%.2f maxTickMs=%.3f ticksPerSec=%.1f inPerSec=%.0f outPerSec=%.0f queue=%d chunks=%d sections=%d",
                    plugin.players().size(), core, dt == 0 ? 0.0 : (tickNs - perfTickNs) / 1000.0 / dt, maxTick / 1e6, dt / secs,
                    (pin - perfIn) / secs, (pout - perfOut) / secs, queue, chunks, plugin.sectionCache().size()));
        } else {
            s.sendMessage("§7 Run §f/rac perf §7again for the anticheat's CPU use since now.");
        }
        perfAt = now;
        perfTotal = total;
        perfTicks = ticks;
        perfTickNs = tickNs;
        perfIn = pin;
        perfOut = pout;
    }

    private long perfAt, perfTotal, perfTicks, perfTickNs, perfIn, perfOut;

    @Override
    public List<String> onTabComplete(CommandSender s, Command command, String alias, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            for (String sub : SUBS) if (sub.startsWith(a[0].toLowerCase(Locale.ROOT))) out.add(sub);
        } else if (a.length == 2 && a[0].equalsIgnoreCase("replay")) {
            for (String sub : List.of("stop", "pov")) if (sub.startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(sub);
            for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(p.getName());
        } else if (a.length == 2) {
            for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(p.getName());
        } else if (a.length == 3 && a[0].equalsIgnoreCase("review")) {
            for (String st : List.of("looking", "handled", "clear")) if (st.startsWith(a[2].toLowerCase(Locale.ROOT))) out.add(st);
        } else if (a.length == 3 && a[0].equalsIgnoreCase("verdict")) {
            out.add("cheater");
            out.add("legit");
        }
        return out;
    }
}
