package dev.relaxedac.bukkit.gui;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.config.RacConfig;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * {@code /rac settings}: the configuration as staff would explain it. Every cheat has its own item with one sentence
 * about what it catches and an on/off switch under it; everything else is a choice between a few named options, and
 * the chosen one is green with a check mark. The raw numbers (VL, decay, p-values) stay in config.yml. Every change
 * is applied at once and saved.
 */
public final class SettingsMenus {
    /** One thing that can be switched on and off: a check, or a Cortex detector. */
    private record Entry(String key, Material icon, String name, String what) {
    }

    private record Category(String name, Material icon, String what, List<Entry> checks) {
    }

    private static final List<Category> CATEGORIES = List.of(
            new Category("Movement", Material.FEATHER, "Flying, speed, no fall damage, fast game speed", List.of(
                    new Entry("simulation", Material.ELYTRA, "Fly, speed and more", "Every step is worked out again with the rules of the game. Catches flying, speed, climbing walls, walking on water, no slowdown, no knockback, teleporting and blink."),
                    new Entry("groundspoof", Material.FEATHER, "No fall damage", "Lying about standing on the ground: no fall damage, fake critical hits, no hunger."),
                    new Entry("timer", Material.CLOCK, "Fast game speed", "Playing faster than normal (timer), or holding the connection back."),
                    new Entry("envelope", Material.LEATHER_BOOTS, "Far too fast", "Wide limits for players who cannot be checked exactly, like Bedrock players."),
                    new Entry("vehicle", Material.OAK_BOAT, "Boats and mounts", "Flying or speeding in a boat, on a horse or another mount."))),
            new Category("Fighting", Material.IRON_SWORD, "Reach, hitting through walls, hitting several players", List.of(
                    new Entry("reach", Material.FISHING_ROD, "Reach", "Hitting or using things from too far away."),
                    new Entry("hitbox", Material.TARGET, "Hits without aiming", "Hitting somebody the player is not looking at."),
                    new Entry("wallhit", Material.BRICKS, "Hits through walls", "Hitting somebody behind a wall."),
                    new Entry("multiaura", Material.IRON_SWORD, "Several targets at once", "Hitting more than one player at the same moment."),
                    new Entry("noswing", Material.STICK, "No arm swing", "Hitting without swinging the arm."),
                    new Entry("badattack", Material.BARRIER, "Impossible hits", "Hitting while dead, asleep or eating."))),
            new Category("Building and mining", Material.IRON_PICKAXE, "Fast breaking, nuker, scaffold, auto build", List.of(
                    new Entry("fastbreak", Material.GOLDEN_PICKAXE, "Fast breaking", "Breaking blocks faster than the tool can."),
                    new Entry("nuker", Material.TNT, "Nuker", "Breaking many blocks at the same moment."),
                    new Entry("interact", Material.LEVER, "Uses blocks without looking", "Breaking, opening or using a block the player does not look at, or that is too far away."),
                    new Entry("place", Material.SCAFFOLDING, "Scaffold and auto build", "Placing blocks without aiming at the spot, or too quickly."))),
            new Category("Hacked client", Material.REDSTONE, "Things a normal game never sends", List.of(
                    new Entry("badpackets", Material.REDSTONE, "Impossible messages", "The client tells the server things a normal game never sends: freecam, blink, book bots, crash attempts."),
                    new Entry("inventory", Material.CHEST, "Inventory", "Moving items while running, or much faster than a hand can."))));

    private static final List<Entry> PROGRAMS = List.of(
            new Entry("xray", Material.DIAMOND_ORE, "X-ray", "Keeps digging straight to hidden ores."),
            new Entry("autoClicker", Material.STONE_BUTTON, "Auto clicker", "Clicks as evenly as a machine."),
            new Entry("aim", Material.BOW, "Aim help", "The aim moves like a program, not like a mouse."),
            new Entry("killAura", Material.IRON_SWORD, "Kill aura", "Turns to targets and hits them like a program."),
            new Entry("crystalAura", Material.END_CRYSTAL, "Crystal aura", "Places and blows up crystals like a program."),
            new Entry("bot", Material.WHEAT, "Bots and macros", "Farms, mines or walks the same way again and again."),
            new Entry("autoFish", Material.FISHING_ROD, "Fishing bot", "Fishes like a program."),
            new Entry("edgeJump", Material.SLIME_BLOCK, "Parkour help", "Always jumps at the very last moment."),
            new Entry("freecam", Material.ENDER_EYE, "Freecam and ESP", "Clicks on things the player cannot see."));

    /** How much proof the "plays like a program" checks need: p-value, confidence of the combined model. */
    private enum Strictness {
        CAREFUL("Careful", 1e-7, 0.75, "Needs a lot of proof. Alerts come later,", "and false flags are the rarest."),
        NORMAL("Normal §8(recommended)", 1e-6, 0.5, "Best for most servers."),
        STRICT("Strict", 1e-5, 0.35, "Alerts sooner, with less proof.", "A very good player may be flagged now and then.");

        final String name;
        final double flagP, confidence;
        final String[] what;

        Strictness(String name, double flagP, double confidence, String... what) {
            this.name = name;
            this.flagP = flagP;
            this.confidence = confidence;
            this.what = what;
        }
    }

    private final RelaxedAC plugin;

    public SettingsMenus(RelaxedAC plugin) {
        this.plugin = plugin;
    }

    private FileConfiguration cfg() { return plugin.getConfig(); }

    private YamlConfiguration shippedDefaults() {
        try (InputStream in = plugin.getResource("config.yml")) {
            if (in == null) return new YamlConfiguration();
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new YamlConfiguration();
        }
    }

    private void apply(Player p, String what) {
        plugin.saveConfig();
        plugin.reload();
        p.sendMessage("\u00a78[\u00a7b\u00a7lRelaxed\u00a73\u00a7lAC\u00a78] \u00a77" + what);
    }

    // ------------------------------------------------------------------------------------------
    // building blocks
    // ------------------------------------------------------------------------------------------

    private static ItemStack text(Material icon, String name, String what, String... more) {
        List<String> lore = new ArrayList<>(Menu.wrap("§7", what, 38));
        lore.addAll(List.of(more));
        return Menu.item(icon, name, lore);
    }

    /** One of a few options: green with a check mark when it is the chosen one. */
    private static void option(Menu m, int slot, boolean chosen, String name, String[] what, Runnable choose) {
        List<String> lore = new ArrayList<>();
        for (String w : what) lore.add("§7" + w);
        lore.add("");
        lore.add(chosen ? "§a✔ Chosen" : "§eClick to choose");
        m.set(slot, Menu.item(chosen ? Material.LIME_CONCRETE : Material.LIGHT_GRAY_CONCRETE, (chosen ? "§a" : "§f") + name, lore),
                chosen ? null : e -> choose.run());
    }

    /** The switch under an item. */
    private static void power(Menu m, int slot, String name, boolean on, Consumer<Boolean> set) {
        m.set(slot, Menu.item(on ? Material.LIME_DYE : Material.RED_DYE, on ? "§aON" : "§cOFF",
                "§7" + name, "", on ? "§eClick to turn off" : "§eClick to turn on"), e -> set.accept(!on));
    }

    private static void back(Menu m, int slot, Runnable to) {
        m.set(slot, Menu.item(Material.ARROW, "§fBack"), e -> to.run());
    }

    // ------------------------------------------------------------------------------------------
    // main page
    // ------------------------------------------------------------------------------------------

    public void openMain(Player p) {
        Menu m = new Menu(6, "§8Anticheat settings");
        m.set(4, Menu.item(Material.KNOWLEDGE_BOOK, "§bHow this works", "§71. Pick how strict it is in general.",
                "§72. Or open a group below and turn", "§7    single cheats on or off.", "", "§7Changes work at once. No restart needed."));
        String current = currentPreset();
        option(m, 11, current.equals("relaxed"), "Quiet", new String[]{"Staff only see a player after", "it happened several times.", "Cheats are still stopped."},
                () -> preset(p, "relaxed", "Quiet"));
        option(m, 13, current.equals("balanced"), "Normal §8(recommended)", new String[]{"Best for most servers."},
                () -> preset(p, "balanced", "Normal"));
        option(m, 15, current.equals("strict"), "Strict", new String[]{"Staff see everything at the first sign,", "also things that may be nothing."},
                () -> preset(p, "strict", "Strict"));
        int slot = 28;
        for (Category c : CATEGORIES) {
            int on = 0;
            for (Entry e : c.checks()) if (cfg().getBoolean("checks." + e.key() + ".enabled", true)) on++;
            m.set(slot++, text(c.icon(), "§f" + c.name(), c.what(), "", onOff(on, c.checks().size()), "§eClick to open"), e -> openCategory(p, c));
        }
        int on = 0;
        for (Entry e : PROGRAMS) if (detectorOn(e)) on++;
        RacConfig.BedrockStrictness bedrock = RacConfig.BedrockStrictness.of(cfg().getString("bedrock.strictness", "normal"));
        m.set(32, text(Material.BEDROCK, "§fBedrock players", "Their own rules for players on a phone, tablet or console", "",
                "§7Now: §f" + BEDROCK_NAMES[bedrock.ordinal()], "§eClick to open"), e -> openBedrock(p));
        m.set(33, text(Material.ENDER_EYE, "§fCortex", "X-ray, auto clickers, aim help, kill aura, farm bots and macros", "",
                onOff(on, PROGRAMS.size()), "§eClick to open"), e -> openPrograms(p));
        m.set(40, text(Material.SPYGLASS, "§fHidden from cheats", "Seed, underground, ores, players behind walls, health and gear of others", "", "§eClick to open"),
                e -> openHidden(p));
        m.set(34, text(Material.BELL, "§fAlerts and punishments", "Who sees flags, where they are saved, automatic punishments", "", "§eClick to open"),
                e -> openGeneral(p));
        m.set(49, Menu.item(Material.PLAYER_HEAD, "§fFlagged players", "§7See who was flagged, and where.", "", "§eClick to open"),
                e -> plugin.historyMenus().openPlayers(p, 3, 0));
        m.set(53, Menu.item(Material.BARRIER, "§cReset everything", "§7Back to how the plugin was installed.", "", "§eShift-click to reset"), e -> {
            if (!e.isShiftClick()) return;
            for (Category c : CATEGORIES) for (Entry check : c.checks()) reset(check.key());
            cfg().set("cortex.tuning", null);
            resetBedrock();
            apply(p, "Everything is back to normal.");
            openMain(p);
        });
        m.open(p);
    }

    private static String onOff(int on, int all) {
        return on == all ? "§aEverything is on" : on == 0 ? "§cEverything is off" : "§e" + (all - on) + " of " + all + " turned off";
    }

    private static double presetAlert(String preset, YamlConfiguration shipped, String check) {
        return preset.equals("strict") ? 0 : preset.equals("relaxed") ? 3 : shipped.getDouble("checks." + check + ".alert-vl", 0);
    }

    private static Strictness presetStrictness(String preset) {
        return preset.equals("strict") ? Strictness.STRICT : preset.equals("relaxed") ? Strictness.CAREFUL : Strictness.NORMAL;
    }

    /** The preset the settings match, or "" when something was changed by hand. */
    private String currentPreset() {
        YamlConfiguration shipped = shippedDefaults();
        next:
        for (String preset : List.of("balanced", "relaxed", "strict")) {
            if (strictness() != presetStrictness(preset)) continue;
            for (String check : checks()) {
                if (cfg().getDouble("checks." + check + ".alert-vl", 0) != presetAlert(preset, shipped, check)) continue next;
            }
            return preset;
        }
        return "";
    }

    private void preset(Player p, String preset, String name) {
        YamlConfiguration shipped = shippedDefaults();
        for (String check : checks()) cfg().set("checks." + check + ".alert-vl", presetAlert(preset, shipped, check));
        set(presetStrictness(preset));
        apply(p, "Strictness: §f" + name);
        openMain(p);
    }

    // ------------------------------------------------------------------------------------------
    // exact checks
    // ------------------------------------------------------------------------------------------

    private void openCategory(Player p, Category c) {
        Menu m = new Menu(4, "§8" + c.name());
        int slot = 9 + (9 - c.checks().size()) / 2;
        for (Entry check : c.checks()) {
            String path = "checks." + check.key() + ".";
            boolean on = cfg().getBoolean(path + "enabled", true);
            m.set(slot, text(check.icon(), "§f" + check.name(), check.what(), "", "§7When it happens: §f" + reaction(path), "", "§eClick for options"),
                    e -> openCheck(p, c, check));
            power(m, slot + 9, check.name(), on, value -> {
                cfg().set(path + "enabled", value);
                apply(p, check.name() + (value ? ": §aon" : ": §coff"));
                openCategory(p, c);
            });
            slot++;
        }
        back(m, 27, () -> openMain(p));
        m.open(p);
    }

    private String reaction(String path) {
        double setback = cfg().getDouble(path + "setback-vl", 0);
        return setback >= 1000 ? "only tell staff" : setback <= 0 ? "stop it at once" : "stop it when it repeats";
    }

    private void openCheck(Player p, Category c, Entry check) {
        String path = "checks." + check.key() + ".";
        Menu m = new Menu(6, "§8" + check.name());
        boolean on = cfg().getBoolean(path + "enabled", true);
        m.set(4, text(check.icon(), "§f" + check.name(), check.what()));
        power(m, 5, check.name(), on, value -> change(p, c, check, "enabled", value, value ? "§aon" : "§coff"));

        double setback = cfg().getDouble(path + "setback-vl", 0);
        m.set(10, Menu.item(Material.IRON_DOOR, "§bWhat happens to the cheater?"));
        option(m, 12, setback >= 1000, "Only tell staff", new String[]{"The cheat keeps working."},
                () -> change(p, c, check, "setback-vl", 1000, "only tell staff"));
        option(m, 13, setback <= 0, "Stop it at once", new String[]{"The move, hit or block is undone", "the first time."},
                () -> change(p, c, check, "setback-vl", 0, "stop it at once"));
        option(m, 14, setback > 0 && setback < 1000, "Stop it when it repeats", new String[]{"The first few times are let through."},
                () -> change(p, c, check, "setback-vl", 3, "stop it when it repeats"));

        double alert = cfg().getDouble(path + "alert-vl", 0);
        m.set(19, Menu.item(Material.BELL, "§bWhen do staff see it?"));
        option(m, 21, alert <= 0, "At the first sign", new String[]{"Every time, also when it may be nothing."},
                () -> change(p, c, check, "alert-vl", 0, "staff see it at the first sign"));
        option(m, 22, alert > 0 && alert < 5, "When it repeats", new String[]{"After it happened a few times."},
                () -> change(p, c, check, "alert-vl", 2, "staff see it when it repeats"));
        option(m, 23, alert >= 5, "Only when it is certain", new String[]{"Fewest alerts."},
                () -> change(p, c, check, "alert-vl", 8, "staff see it when it is certain"));

        double punish = cfg().getDouble(path + "punish-vl", 0);
        boolean commands = cfg().getBoolean("punishments.enabled", false);
        m.set(28, Menu.item(Material.IRON_AXE, "§bPunish by itself?", "§7Runs the punish-commands from config.yml.",
                commands ? "§7Punishments are §aon§7 for the server." : "§7Punishments are §coff§7 for the server",
                commands ? "" : "§7(see Alerts and punishments)."));
        option(m, 30, punish <= 0, "Never §8(recommended)", new String[]{"Staff decide."},
                () -> change(p, c, check, "punish-vl", 0, "no automatic punishment"));
        option(m, 31, punish > 0 && punish < 75, "After many times", new String[]{"About 50 clear cases in a short time."},
                () -> change(p, c, check, "punish-vl", 50, "punished after many times"));
        option(m, 32, punish >= 75, "After very many times", new String[]{"About 100 clear cases in a short time."},
                () -> change(p, c, check, "punish-vl", 100, "punished after very many times"));

        // only what has rules for Bedrock players can be switched for them
        if (RacConfig.forBedrock(check.key()) && RacConfig.bedrockCoveredBy(check.key()) == null) {
            boolean off = cfg().getString(path + "bedrock", "off").equalsIgnoreCase("off");
            m.set(37, Menu.item(Material.BEDROCK, "§bBedrock players (phone, console)", "§7Their game works differently,", "§7so they have their own rules."));
            option(m, 39, off, "Do not check", new String[]{"Bedrock players are left alone."},
                    () -> change(p, c, check, "bedrock", "off", "Bedrock players are not checked"));
            option(m, 40, !off, "Check", new String[]{"With the rules made for Bedrock."},
                    () -> change(p, c, check, "bedrock", "lenient", "Bedrock players are checked"));
        }

        java.util.List<String> offTypes = cfg().getStringList(path + "off-types");
        m.set(49, Menu.item(Material.COMPARATOR, "§fParts of this check", "§7Switch single cheats this check finds",
                "§7on or off, for example only " + (types(check.key()).isEmpty() ? "one kind." : "\"" + types(check.key()).get(0)[0] + "\"."),
                offTypes.isEmpty() ? "§aAll parts are on" : "§e" + offTypes.size() + " switched off", "", "§eClick to open"), e -> openParts(p, c, check, 0));
        back(m, 45, () -> openCategory(p, c));
        m.set(53, Menu.item(Material.BARRIER, "§cReset this page", "§7Back to the recommended settings."), e -> {
            reset(check.key());
            apply(p, check.name() + ": back to normal");
            openCheck(p, c, check);
        });
        m.open(p);
    }

    /** Kinds of flags per check that are worth a word of explanation; whatever else a check raises is listed too. */
    private static final java.util.Map<String, List<String[]>> KNOWN_TYPES = java.util.Map.of(
            "inventory", List.<String[]>of(new String[]{"AutoTotem", "A totem put back in the offhand faster than a hand can, right after one was used."},
                    new String[]{"AutoArmor", "Armour put on faster than a hand can, right after a piece broke."},
                    new String[]{"Steal", "Taking a chest empty faster or more evenly than clicking can (chest stealer)."},
                    new String[]{"Move", "Moving items while walking (inventory move)."},
                    new String[]{"Sprint", "Moving items while sprinting."},
                    new String[]{"Action", "Fighting, building or using things with the inventory open."},
                    new String[]{"ClickSpeed", "Far too many inventory clicks at once."}),
            "fastbreak", List.<String[]>of(new String[]{"AutoTool", "Switching to the right tool in the same instant a block is clicked, again and again (auto tool)."}),
            "place", List.<String[]>of(new String[]{"AnchorAura", "Respawn anchors placed, charged and set off faster than a hand can."},
                    new String[]{"BedAura", "Beds placed and set off in the same instant, again and again."},
                    new String[]{"Surround", "Blocks put on all sides of the own feet at once (surround)."},
                    new String[]{"Air", "Placing against air."},
                    new String[]{"Multi", "Two placements in one instant."},
                    new String[]{"FastUse", "Placing faster than a held button repeats."},
                    new String[]{"WhileBreaking", "Placing while breaking a block."}),
            "interact", List.<String[]>of(new String[]{"Freecam", "Using a block far away while the body looks somewhere else (freecam)."},
                    new String[]{"Reach", "Using a block that is too far away."},
                    new String[]{"Raycast", "Using a block the crosshair is not on."},
                    new String[]{"Scaffold", "Placing under the own feet without looking there."},
                    new String[]{"AutoCrystal", "Placing crystals without looking."}),
            "multiaura", List.<String[]>of(new String[]{"AutoClicker", "Clicking faster than a hand can, for a long time."},
                    new String[]{"Triggerbot", "Hitting the instant the crosshair reaches a player, again and again."},
                    new String[]{"Targets", "Hitting several players at the same moment."}),
            "hitbox", List.<String[]>of(new String[]{"BowAimbot", "The bow follows a moving player perfectly while drawing (bow aimbot)."}),
            "badpackets", List.<String[]>of(new String[]{"SilentAim", "Item uses that keep the same old look while the look sent turns (aim that never moves the camera)."},
                    new String[]{"DelayPackets", "A click or item use sent late, on its own, while movement kept coming."}),
            "groundspoof", List.<String[]>of(new String[]{"NoFall", "No fall damage."}, new String[]{"Criticals", "Fake critical hits."},
                    new String[]{"AntiHunger", "Lying about the ground to save hunger."}));

    /** Every kind of flag of a check: the explained ones first, then the others it has raised on this server. */
    private List<String[]> types(String check) {
        List<String[]> out = new ArrayList<>(KNOWN_TYPES.getOrDefault(check, List.of()));
        java.util.Set<String> listed = new java.util.HashSet<>();
        for (String[] t : out) listed.add(t[0]);
        java.util.Set<String> seen = new java.util.TreeSet<>(plugin.seenTypes(check));
        seen.addAll(cfg().getStringList("checks." + check + ".off-types"));
        for (String t : seen) if (listed.add(t)) out.add(new String[]{t, "Raised by this check on this server."});
        return out;
    }

    private void openParts(Player p, Category c, Entry check, int page) {
        String path = "checks." + check.key() + ".off-types";
        List<String[]> all = types(check.key());
        Menu m = new Menu(6, "§8" + check.name() + ": parts");
        int from = page * 18;
        for (int i = 0; i < 18 && from + i < all.size(); i++) {
            String[] t = all.get(from + i);
            int slot = (i / 9) * 18 + i % 9;
            m.set(slot, text(Material.PAPER, "§f" + t[0], t[1]));
            boolean on = !cfg().getStringList(path).contains(t[0]);
            power(m, slot + 9, t[0], on, value -> {
                java.util.List<String> off = new ArrayList<>(cfg().getStringList(path));
                off.remove(t[0]);
                if (!value) off.add(t[0]);
                cfg().set(path, off.isEmpty() ? null : off);
                apply(p, check.name() + " / " + t[0] + (value ? ": §aon" : ": §coff"));
                openParts(p, c, check, page);
            });
        }
        if (all.isEmpty()) m.set(13, Menu.item(Material.BARRIER, "§7Nothing to switch yet", "§7The kinds of flags show up here", "§7once this check has raised them."));
        back(m, 45, () -> openCheck(p, c, check));
        if (page > 0) m.set(48, Menu.item(Material.ARROW, "§fPrevious page"), e -> openParts(p, c, check, page - 1));
        if (from + 18 < all.size()) m.set(50, Menu.item(Material.ARROW, "§fNext page"), e -> openParts(p, c, check, page + 1));
        m.open(p);
    }

    private void openHidden(Player p) {
        Menu m = new Menu(4, "§8Hidden from cheats");
        Runnable again = () -> openHidden(p);
        toggle(m, 10, p, "hiding.fake-seed", true, Material.WHEAT_SEEDS, "Fake seed", "The client gets a fake world seed: seed crackers start from nothing.", again);
        toggle(m, 11, p, "hiding.underground.enabled", true, Material.DEEPSLATE, "Underground", "Caves, bases and ores far under a player are sent as solid stone: freecam and x-ray show nothing.", again);
        toggle(m, 12, p, "hiding.ores.enabled", true, Material.DIAMOND_ORE, "Hidden ores", "Ores that touch no air are sent as stone (anti x-ray). Off by itself when Paper's anti-xray is on.", again);
        toggle(m, 14, p, "hiding.players.behind-walls", true, Material.SPYGLASS, "Players behind walls", "Players nobody could see are not sent: ESP, tracers and nametags through walls show nobody.", again);
        toggle(m, 15, p, "hiding.players.health", true, Material.GOLDEN_APPLE, "Health of others", "Other players always look full on health: health tags read nothing.", again);
        toggle(m, 16, p, "hiding.players.gear", true, Material.DIAMOND_CHESTPLATE, "Gear of others", "No durability, enchantment names or stack counts of other players' items.", again);
        back(m, 27, () -> openMain(p));
        m.open(p);
    }

    private void change(Player p, Category c, Entry check, String key, Object value, String said) {
        cfg().set("checks." + check.key() + "." + key, value);
        apply(p, check.name() + ": §f" + said);
        openCheck(p, c, check);
    }

    /** The defaults are the jar's own config.yml, so a reset matches a fresh install exactly. */
    private void reset(String check) {
        ConfigurationSection shipped = shippedDefaults().getConfigurationSection("checks." + check);
        if (shipped == null) return;
        for (String key : shipped.getKeys(true)) {
            if (!shipped.isConfigurationSection(key)) cfg().set("checks." + check + "." + key, shipped.get(key));
        }
    }

    // ------------------------------------------------------------------------------------------
    // plays like a program (Cortex)
    // ------------------------------------------------------------------------------------------

    private boolean detectorOn(Entry d) { return cfg().getBoolean("cortex.tuning." + d.key() + "Enabled", true); }

    private Strictness strictness() {
        double flagP = cfg().getDouble("cortex.tuning.flagP", 1e-6);
        return flagP < 5e-7 ? Strictness.CAREFUL : flagP > 5e-6 ? Strictness.STRICT : Strictness.NORMAL;
    }

    private void set(Strictness s) {
        cfg().set("cortex.tuning.flagP", s.flagP);
        cfg().set("cortex.tuning.xrayFlagP", s.flagP);
        cfg().set("cortex.tuning.minConfidence", s.confidence);
    }

    private void openPrograms(Player p) {
        Menu m = new Menu(6, "§8Cortex");
        m.set(4, text(Material.KNOWLEDGE_BOOK, "§bHow this works",
                "One odd click proves nothing. These checks watch a player for a while and only alert when a person could hardly play like that.",
                "", "§7They tell staff. They never stop or punish."));
        int slot = 9;
        for (Entry d : PROGRAMS) {
            m.set(slot, text(d.icon(), "§f" + d.name(), d.what()));
            power(m, slot + 9, d.name(), detectorOn(d), value -> {
                cfg().set("cortex.tuning." + d.key() + "Enabled", value);
                apply(p, d.name() + (value ? ": §aon" : ": §coff"));
                openPrograms(p);
            });
            slot++;
        }
        m.set(37, Menu.item(Material.SPYGLASS, "§bHow much proof is needed?"));
        slot = 39;
        for (Strictness s : Strictness.values()) {
            option(m, slot++, strictness() == s, s.name, s.what, () -> {
                set(s);
                apply(p, "Proof needed: §f" + s.name);
                openPrograms(p);
            });
        }
        boolean learning = plugin.calibrating();
        m.set(43, Menu.item(learning ? Material.CLOCK : Material.EMERALD, learning ? "§eStill learning" : "§aReady",
                learning ? "§7It first watches how people normally play" : "§7It knows how people normally play here,",
                learning ? "§7here. Until then these checks do not alert." : "§7so these checks alert staff."));
        back(m, 45, () -> openMain(p));
        m.set(53, Menu.item(Material.BARRIER, "§cReset this page", "§7Everything on, normal proof."), e -> {
            cfg().set("cortex.tuning", null);
            apply(p, "Cortex: back to normal");
            openPrograms(p);
        });
        m.open(p);
    }

    // ------------------------------------------------------------------------------------------
    // Bedrock players
    // ------------------------------------------------------------------------------------------

    private static final String[] BEDROCK_NAMES = {"Do not check them", "Careful", "Normal", "Strict"};
    private static final String[][] BEDROCK_WHAT = {{"Bedrock players are never flagged."},
            {"Wider limits, and staff only see it", "when it repeats. Fewest false flags."},
            {"Recommended."}, {"Staff see everything at the first sign."}};

    private void openBedrock(Player p) {
        Menu m = new Menu(6, "§8Bedrock players");
        m.set(4, text(Material.KNOWLEDGE_BOOK, "§bHow this works",
                "Players on a phone, tablet or console have a different game, so the exact Java rules do not fit them. These settings only count for them."));
        int now = RacConfig.BedrockStrictness.of(cfg().getString("bedrock.strictness", "normal")).ordinal();
        m.set(10, Menu.item(Material.SPYGLASS, "§bHow strict?"));
        for (RacConfig.BedrockStrictness s : RacConfig.BedrockStrictness.values()) {
            int i = s.ordinal();
            option(m, 12 + i, i == now, BEDROCK_NAMES[i], BEDROCK_WHAT[i], () -> {
                cfg().set("bedrock.strictness", s.name().toLowerCase(java.util.Locale.ROOT));
                apply(p, "Bedrock players: §f" + BEDROCK_NAMES[i]);
                openBedrock(p);
            });
        }
        boolean stop = cfg().getBoolean("bedrock.stop-cheats", true);
        m.set(19, Menu.item(Material.IRON_DOOR, "§bWhat happens to the cheater?"));
        option(m, 21, !stop, "Only tell staff", new String[]{"Nothing they do is undone."}, () -> bedrockStop(p, false));
        option(m, 22, stop, "Stop the cheat", new String[]{"As set for each cheat."}, () -> bedrockStop(p, true));
        int slot = 27;
        for (Category c : CATEGORIES) {
            for (Entry check : c.checks()) {
                String path = "checks." + check.key() + ".bedrock";
                String policy = cfg().getString(path, "off").toLowerCase(java.util.Locale.ROOT);
                if (!RacConfig.forBedrock(check.key()) || RacConfig.bedrockCoveredBy(check.key()) != null) continue;
                boolean on = !policy.equals("off");
                m.set(slot++, text(on ? Material.LIME_DYE : Material.GRAY_DYE, "§f" + check.name(), check.what(), "",
                        on ? "§aChecked" : "§7Not checked", "", "§eClick to change"), e -> {
                    cfg().set(path, on ? "off" : "lenient");
                    apply(p, "Bedrock, " + check.name() + ": §f" + (on ? "not checked" : "checked"));
                    openBedrock(p);
                });
            }
        }
        back(m, 45, () -> openMain(p));
        m.set(53, Menu.item(Material.BARRIER, "§cReset this page", "§7Back to the recommended settings."), e -> {
            resetBedrock();
            apply(p, "Bedrock players: back to normal");
            openBedrock(p);
        });
        m.open(p);
    }

    private void bedrockStop(Player p, boolean stop) {
        cfg().set("bedrock.stop-cheats", stop);
        apply(p, "Bedrock players: §f" + (stop ? "cheats are stopped" : "only tell staff"));
        openBedrock(p);
    }

    private void resetBedrock() {
        cfg().set("bedrock.strictness", "normal");
        cfg().set("bedrock.stop-cheats", true);
        YamlConfiguration shipped = shippedDefaults();
        for (String check : checks()) cfg().set("checks." + check + ".bedrock", shipped.getString("checks." + check + ".bedrock", "off"));
    }

    // ------------------------------------------------------------------------------------------
    // alerts and punishments
    // ------------------------------------------------------------------------------------------

    private void openGeneral(Player p) {
        Menu m = new Menu(4, "§8Alerts and punishments");
        toggle(m, 10, p, "alerts.staff-default-on", true, Material.BELL, "Alerts in chat", "Staff see flags in chat. Each of them can switch it with /rac alerts.");
        toggle(m, 11, p, "history.enabled", true, Material.BOOKSHELF, "Remember flags", "Needed for /rac history.");
        toggle(m, 12, p, "alerts.log-file", true, Material.PAPER, "Write a log file", "Every flag with all its numbers, in plugins/RelaxedAC/flags.log.");
        toggle(m, 13, p, "alerts.console", true, Material.COMMAND_BLOCK, "Alerts in the console", "Flags also appear in the server console.");
        toggle(m, 15, p, "punishments.enabled", false, Material.IRON_AXE, "Automatic punishments", "Runs the punish-commands from config.yml, for checks that are set to punish. Off is safer: then staff decide.");
        toggle(m, 16, p, "cortex.enabled", true, Material.ENDER_EYE, "Cortex", "Turns that whole group on or off.");
        back(m, 27, () -> openMain(p));
        m.open(p);
    }

    private void toggle(Menu m, int slot, Player p, String key, boolean def, Material icon, String name, String what) {
        toggle(m, slot, p, key, def, icon, name, what, () -> openGeneral(p));
    }

    private void toggle(Menu m, int slot, Player p, String key, boolean def, Material icon, String name, String what, Runnable reopen) {
        m.set(slot, text(icon, "§f" + name, what));
        power(m, slot + 9, name, cfg().getBoolean(key, def), value -> {
            cfg().set(key, value);
            apply(p, name + (value ? ": §aon" : ": §coff"));
            reopen.run();
        });
    }

    /** Names of all configurable checks, for tab completion. */
    public static List<String> checks() {
        List<String> out = new ArrayList<>();
        for (Category c : CATEGORIES) for (Entry e : c.checks()) out.add(e.key());
        return out;
    }
}
