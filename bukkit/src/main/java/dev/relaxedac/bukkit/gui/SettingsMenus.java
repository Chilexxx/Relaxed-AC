package dev.relaxedac.bukkit.gui;

import dev.relaxedac.bukkit.RelaxedAC;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code /rac settings}: live configuration from inside the game. Exact checks (prediction, raycasts,
 * impossible packets) are judged against vanilla itself, so they have no tolerance to loosen: admins
 * choose whether a check runs, what it does (alert / set back / punish), its VL thresholds, decay and
 * Bedrock policy. Only the heuristics (Cortex) get sensitivity sliders. Every change is applied at once,
 * saved to config.yml, and can be reset to the default.
 */
public final class SettingsMenus {
    private static final Map<String, List<String>> CATEGORIES = new LinkedHashMap<>();

    static {
        CATEGORIES.put("Movement", List.of("simulation", "groundspoof", "timer", "envelope", "vehicle"));
        CATEGORIES.put("Combat", List.of("reach", "hitbox", "wallhit", "multiaura", "noswing", "badattack"));
        CATEGORIES.put("World", List.of("fastbreak", "nuker", "interact", "place"));
        CATEGORIES.put("Packets & Inventory", List.of("badpackets", "inventory"));
    }

    /** Sensitivity steps: significance needed before a heuristic may flag (lower = more cautious). */
    private static final double[] SENSITIVITY = {1e-9, 1e-7, 1e-6, 1e-5, 1e-4};
    private static final String[] SENSITIVITY_NAMES = {"Very cautious", "Cautious", "Balanced", "Aggressive", "Very aggressive"};
    private static final Material[] SENSITIVITY_GLASS = {Material.LIME_STAINED_GLASS_PANE, Material.GREEN_STAINED_GLASS_PANE,
            Material.YELLOW_STAINED_GLASS_PANE, Material.ORANGE_STAINED_GLASS_PANE, Material.RED_STAINED_GLASS_PANE};
    private static final double[] CONFIDENCE = {0.9, 0.75, 0.5, 0.35, 0.2};
    private static final String[] DETECTORS = {"xray", "autoClicker", "aim", "autoFish", "bot", "edgeJump", "freecam", "killAura", "crystalAura"};
    private static final String[] DETECTOR_NAMES = {"X-ray", "AutoClicker", "Aim / KillAura", "AutoFish", "Auto-mine bot", "Edge-jump parkour", "Freecam / ESP", "KillAura (turns, timing)", "CrystalAura"};

    private final RelaxedAC plugin;

    public SettingsMenus(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    private FileConfiguration cfg() { return plugin.getConfig(); }

    private org.bukkit.configuration.file.YamlConfiguration shippedDefaults() {
        try (java.io.InputStream in = plugin.getResource("config.yml")) {
            if (in == null) return new org.bukkit.configuration.file.YamlConfiguration();
            return org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            return new org.bukkit.configuration.file.YamlConfiguration();
        }
    }

    private void apply(Player p, String what) {
        plugin.saveConfig();
        plugin.reload();
        p.sendMessage("§8[§b§lRelaxed§3§lAC§8] §7" + what + " §8(applied live, saved to config.yml)");
    }

    // ------------------------------------------------------------------------------------------
    // main page
    // ------------------------------------------------------------------------------------------

    public void openMain(Player p) {
        Menu m = new Menu(5, "§8Relaxed AC §7· settings");
        m.set(10, Menu.item(Material.RED_CONCRETE, "§cPreset: Strict", "§7Alerts on the first violation,",
                "§7sets back immediately,", "§7heuristics more aggressive."), e -> preset(p, "strict"));
        m.set(12, Menu.item(Material.YELLOW_CONCRETE, "§ePreset: Balanced §8(default)", "§7Recommended for most servers."),
                e -> preset(p, "balanced"));
        m.set(14, Menu.item(Material.LIME_CONCRETE, "§aPreset: Relaxed", "§7Staff only see repeated violations,",
                "§7heuristics very cautious."), e -> preset(p, "relaxed"));
        m.set(16, Menu.item(Material.BARRIER, "§cReset everything to defaults", "§7Restores the shipped check settings"),
                e -> preset(p, "balanced"));
        int slot = 28;
        Material[] icons = {Material.FEATHER, Material.IRON_SWORD, Material.IRON_PICKAXE, Material.CHEST};
        int i = 0;
        for (String cat : CATEGORIES.keySet()) {
            String c = cat;
            m.set(slot, Menu.item(icons[i++], "§f" + cat, "§7" + String.join(", ", CATEGORIES.get(cat)), "", "§eClick to configure"),
                    e -> openCategory(p, c));
            slot += 2;
        }
        m.set(31 + 4, Menu.item(Material.ENDER_EYE, "§dHeuristics (Cortex)", "§7Sensitivity, confidence and detectors",
                "§7Calibration: " + (plugin.calibrating() ? "§elearning" : "§adone"), "", "§eClick to configure"), e -> openHeuristics(p));
        m.set(40, Menu.item(Material.COMPARATOR, "§fGeneral", "§7Alerts, punishments, setbacks"), e -> openGeneral(p));
        m.open(p);
    }

    private void preset(Player p, String name) {
        ConfigurationSection checks = cfg().getConfigurationSection("checks");
        if (checks == null) return;
        for (String check : checks.getKeys(false)) {
            String path = "checks." + check + ".";
            if (check.equals("cortex")) continue;
            switch (name) {
                case "strict" -> {
                    cfg().set(path + "alert-vl", 0);
                    cfg().set(path + "setback-vl", 0);
                }
                case "relaxed" -> {
                    cfg().set(path + "alert-vl", 3);
                    cfg().set(path + "setback-vl", 0);
                }
                default -> {
                    cfg().set(path + "alert-vl", defaultAlertVl(check));
                    cfg().set(path + "setback-vl", check.equals("timer") ? 2 : check.equals("envelope") ? 3 : 0);
                }
            }
            cfg().set(path + "enabled", true);
        }
        cfg().set("cortex.tuning.flagP", switch (name) {
            case "strict" -> 1e-5;
            case "relaxed" -> 1e-7;
            default -> 1e-6;
        });
        cfg().set("cortex.tuning.minConfidence", name.equals("strict") ? 0.35 : name.equals("relaxed") ? 0.75 : 0.5);
        apply(p, "Preset §f" + name + "§7 applied.");
        openMain(p);
    }

    private static int defaultAlertVl(String check) {
        return switch (check) {
            case "groundspoof" -> 2;
            case "envelope", "wallhit", "noswing", "interact" -> 1;
            default -> 0;
        };
    }

    // ------------------------------------------------------------------------------------------
    // exact checks
    // ------------------------------------------------------------------------------------------

    public void openCategory(Player p, String category) {
        Menu m = new Menu(3, "§8Settings §7· " + category);
        int slot = 10;
        for (String check : CATEGORIES.get(category)) {
            String path = "checks." + check + ".";
            boolean on = cfg().getBoolean(path + "enabled", true);
            m.set(slot++, Menu.item(on ? Material.LIME_DYE : Material.GRAY_DYE, (on ? "§a" : "§7") + cap(check) + (on ? " §8(on)" : " §8(off)"),
                    "§7Action: §f" + action(check), "§7Alert at VL: §f" + num(cfg().getDouble(path + "alert-vl", 0)),
                    "§7Punish at VL: §f" + (cfg().getDouble(path + "punish-vl", 0) <= 0 ? "never" : num(cfg().getDouble(path + "punish-vl", 0))),
                    "§7Bedrock: §f" + cfg().getString(path + "bedrock", "off"), "", "§eClick to edit"), e -> openCheck(p, category, check));
        }
        m.set(18, Menu.item(Material.ARROW, "§fBack"), e -> openMain(p));
        m.open(p);
    }

    private String action(String check) {
        String path = "checks." + check + ".";
        double setback = cfg().getDouble(path + "setback-vl", 0);
        double punish = cfg().getDouble(path + "punish-vl", 0);
        String a = setback >= 1000 ? "alert only" : setback <= 0 ? "set back / cancel" : "set back from VL " + num(setback);
        if (punish > 0 && cfg().getBoolean("punishments.enabled", false)) a += " + punish";
        return a;
    }

    public void openCheck(Player p, String category, String check) {
        String path = "checks." + check + ".";
        Menu m = new Menu(5, "§8" + cap(check));
        boolean on = cfg().getBoolean(path + "enabled", true);
        m.set(4, Menu.item(on ? Material.LIME_CONCRETE : Material.RED_CONCRETE, on ? "§aEnabled" : "§cDisabled", "§eClick to toggle"), e -> {
            cfg().set(path + "enabled", !on);
            apply(p, cap(check) + (on ? " §cdisabled" : " §aenabled"));
            openCheck(p, category, check);
        });
        // action
        double setback = cfg().getDouble(path + "setback-vl", 0);
        m.set(11, Menu.item(setback >= 1000 ? Material.LIME_STAINED_GLASS_PANE : Material.WHITE_STAINED_GLASS_PANE,
                "§fAlert only", "§7Flags are shown to staff, nothing is undone"), e -> {
            cfg().set(path + "setback-vl", 1000);
            apply(p, cap(check) + ": alert only");
            openCheck(p, category, check);
        });
        m.set(13, Menu.item(setback <= 0 ? Material.LIME_STAINED_GLASS_PANE : Material.WHITE_STAINED_GLASS_PANE,
                "§fSet back / cancel", "§7The cheated movement or action is undone", "§8(recommended)"), e -> {
            cfg().set(path + "setback-vl", 0);
            apply(p, cap(check) + ": set back on every flag");
            openCheck(p, category, check);
        });
        m.set(15, Menu.item(setback > 0 && setback < 1000 ? Material.LIME_STAINED_GLASS_PANE : Material.WHITE_STAINED_GLASS_PANE,
                "§fSet back from VL " + num(Math.max(1, setback < 1000 ? setback : 3)), "§7Only undo after repeated violations"), e -> {
            cfg().set(path + "setback-vl", 3);
            apply(p, cap(check) + ": set back from VL 3");
            openCheck(p, category, check);
        });
        // sliders
        slider(m, 19, p, category, check, "alert-vl", "Alert staff at VL", 0, 20, 1);
        slider(m, 23, p, category, check, "punish-vl", "Punish at VL (0 = never)", 0, 200, 10);
        slider(m, 28, p, category, check, "decay-per-minute", "VL decay per minute", 0, 30, 1);
        // bedrock
        String br = cfg().getString(path + "bedrock", "off");
        String[] policies = {"off", "lenient", "full"};
        int bs = 32;
        for (String pol : policies) {
            m.set(bs++, Menu.item(br.equalsIgnoreCase(pol) ? Material.LIME_STAINED_GLASS_PANE : Material.WHITE_STAINED_GLASS_PANE,
                    "§fBedrock: " + pol, pol.equals("off") ? "§7Bedrock players are not checked by this" :
                            pol.equals("lenient") ? "§7Checked with wider margins" : "§7Checked like Java players"), e -> {
                cfg().set(path + "bedrock", pol);
                apply(p, cap(check) + ": Bedrock " + pol);
                openCheck(p, category, check);
            });
        }
        m.set(36, Menu.item(Material.ARROW, "§fBack"), e -> openCategory(p, category));
        m.set(44, Menu.item(Material.BARRIER, "§cReset this check", "§7Back to the shipped defaults"), e -> {
            // the defaults are the jar's own config.yml, so a reset matches a fresh install exactly
            org.bukkit.configuration.ConfigurationSection shipped = shippedDefaults().getConfigurationSection("checks." + check);
            if (shipped != null) {
                for (String key : shipped.getKeys(true)) {
                    if (!shipped.isConfigurationSection(key)) cfg().set(path + key, shipped.get(key));
                }
            } else {
                cfg().set(path + "enabled", true);
                cfg().set(path + "alert-vl", defaultAlertVl(check));
                cfg().set(path + "setback-vl", 0);
                cfg().set(path + "punish-vl", 0);
            }
            apply(p, cap(check) + " reset");
            openCheck(p, category, check);
        });
        m.open(p);
    }

    /** [-] value [+] */
    private void slider(Menu m, int slot, Player p, String category, String check, String key, String label, double min, double max, double step) {
        String path = "checks." + check + "." + key;
        double v = cfg().getDouble(path, 0);
        m.set(slot, Menu.item(Material.RED_STAINED_GLASS_PANE, "§c- " + num(step), "§7" + label), e -> {
            cfg().set(path, Math.max(min, v - (e.isShiftClick() ? step * 5 : step)));
            apply(p, cap(check) + " " + label + ": " + num(cfg().getDouble(path)));
            openCheck(p, category, check);
        });
        m.set(slot + 1, Menu.item(Material.PAPER, "§f" + label + ": §b" + num(v), "§7Shift-click ± for bigger steps"));
        m.set(slot + 2, Menu.item(Material.LIME_STAINED_GLASS_PANE, "§a+ " + num(step), "§7" + label), e -> {
            cfg().set(path, Math.min(max, v + (e.isShiftClick() ? step * 5 : step)));
            apply(p, cap(check) + " " + label + ": " + num(cfg().getDouble(path)));
            openCheck(p, category, check);
        });
    }

    // ------------------------------------------------------------------------------------------
    // heuristics
    // ------------------------------------------------------------------------------------------

    public void openHeuristics(Player p) {
        Menu m = new Menu(6, "§8Settings §7· heuristics (Cortex)");
        double flagP = cfg().getDouble("cortex.tuning.flagP", 1e-6);
        int cur = 2;
        for (int i = 0; i < SENSITIVITY.length; i++) if (Math.abs(Math.log10(SENSITIVITY[i]) - Math.log10(flagP)) < 0.01) cur = i;
        m.set(1, Menu.item(Material.ENDER_EYE, "§dSensitivity: §f" + SENSITIVITY_NAMES[cur],
                "§7How much statistical evidence a heuristic", "§7needs before it alerts. More cautious =",
                "§7fewer alerts, never false ones.", "§8Current: p ≤ " + String.format(Locale.ROOT, "%.0e", flagP)));
        for (int i = 0; i < SENSITIVITY.length; i++) {
            int idx = i;
            m.set(2 + i, Menu.item(i == cur ? Material.NETHER_STAR : SENSITIVITY_GLASS[i], (i == cur ? "§b» " : "§f") + SENSITIVITY_NAMES[i],
                    "§7Needs p ≤ " + String.format(Locale.ROOT, "%.0e", SENSITIVITY[i])), e -> {
                cfg().set("cortex.tuning.flagP", SENSITIVITY[idx]);
                cfg().set("cortex.tuning.xrayFlagP", SENSITIVITY[idx]);
                apply(p, "Heuristic sensitivity: " + SENSITIVITY_NAMES[idx]);
                openHeuristics(p);
            });
        }
        double conf = cfg().getDouble("cortex.tuning.minConfidence", 0.5);
        int cc = 2;
        for (int i = 0; i < CONFIDENCE.length; i++) if (Math.abs(CONFIDENCE[i] - conf) < 0.01) cc = i;
        m.set(10, Menu.item(Material.COMPASS, "§dMinimum confidence: §f" + Math.round(conf * 100) + "%",
                "§7How sure the combined model must be", "§7before an alert is shown."));
        for (int i = 0; i < CONFIDENCE.length; i++) {
            int idx = i;
            m.set(11 + i, Menu.item(i == cc ? Material.NETHER_STAR : SENSITIVITY_GLASS[i], (i == cc ? "§b» " : "§f") + Math.round(CONFIDENCE[i] * 100) + "%"),
                    e -> {
                        cfg().set("cortex.tuning.minConfidence", CONFIDENCE[idx]);
                        apply(p, "Heuristic minimum confidence: " + Math.round(CONFIDENCE[idx] * 100) + "%");
                        openHeuristics(p);
                    });
        }
        for (int i = 0; i < DETECTORS.length; i++) {
            String key = "cortex.tuning." + DETECTORS[i] + "Enabled";
            boolean on = cfg().getBoolean(key, true);
            String name = DETECTOR_NAMES[i];
            m.set(27 + i, Menu.item(on ? Material.LIME_DYE : Material.GRAY_DYE, (on ? "§a" : "§7") + name + (on ? " §8(on)" : " §8(off)"),
                    "§eClick to toggle"), e -> {
                cfg().set(key, !on);
                apply(p, name + (on ? " §cdisabled" : " §aenabled"));
                openHeuristics(p);
            });
        }
        boolean cal = plugin.calibrating();
        m.set(40, Menu.item(cal ? Material.CLOCK : Material.EMERALD, cal ? "§eCalibrating to this server" : "§aCalibrated",
                "§7While calibrating, heuristics learn what", "§7normal play looks like here and only log", "§7what they would have flagged.",
                "§7Exact checks are always active."));
        m.set(45, Menu.item(Material.ARROW, "§fBack"), e -> openMain(p));
        m.set(53, Menu.item(Material.BARRIER, "§cReset heuristics", "§7Balanced sensitivity, 50% confidence,", "§7every detector on"), e -> {
            cfg().set("cortex.tuning", null);
            apply(p, "Heuristics reset to defaults");
            openHeuristics(p);
        });
        m.open(p);
    }

    // ------------------------------------------------------------------------------------------
    // general
    // ------------------------------------------------------------------------------------------

    public void openGeneral(Player p) {
        Menu m = new Menu(3, "§8Settings §7· general");
        toggle(m, 10, p, "alerts.console", "Console alerts");
        toggle(m, 11, p, "alerts.staff-default-on", "Staff alerts on by default");
        toggle(m, 12, p, "alerts.log-file", "Write flags.log");
        toggle(m, 13, p, "punishments.enabled", "Run punish-commands");
        toggle(m, 14, p, "history.enabled", "Flag history database");
        toggle(m, 15, p, "cortex.enabled", "Heuristics (Cortex)");
        m.set(18, Menu.item(Material.ARROW, "§fBack"), e -> openMain(p));
        m.open(p);
    }

    private void toggle(Menu m, int slot, Player p, String key, String name) {
        boolean on = cfg().getBoolean(key, true);
        m.set(slot, Menu.item(on ? Material.LIME_DYE : Material.GRAY_DYE, (on ? "§a" : "§7") + name + (on ? " §8(on)" : " §8(off)"),
                "§eClick to toggle"), e -> {
            cfg().set(key, !on);
            apply(p, name + (on ? " §cdisabled" : " §aenabled"));
            openGeneral(p);
        });
    }

    private static String num(double v) {
        return v == Math.rint(v) ? Long.toString((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }

    private static String cap(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Names of all configurable checks, for tab completion. */
    public static List<String> checks() {
        List<String> out = new ArrayList<>();
        CATEGORIES.values().forEach(out::addAll);
        return out;
    }
}
