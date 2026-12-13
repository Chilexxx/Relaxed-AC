package dev.relaxedac.bukkit.hide;

import dev.relaxedac.bukkit.RelaxedAC;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;

/**
 * Server settings a plugin cannot change for an already running world, but that decide how much a cheat can find:
 * told to the admin once at startup.
 */
public final class ServerAdvice {
    private ServerAdvice() {
    }

    public static void log(RelaxedAC plugin) {
        try {
            File root = Bukkit.getWorldContainer();
            YamlConfiguration paper = YamlConfiguration.loadConfiguration(new File(root, "config/paper-world-defaults.yml"));
            YamlConfiguration spigot = YamlConfiguration.loadConfiguration(new File(root, "spigot.yml"));
            boolean ownOres = plugin.getConfig().getBoolean("hiding.ores.enabled", true);
            if (!ownOres && paper.contains("anticheat") && !paper.getBoolean("anticheat.anti-xray.enabled", false)) {
                plugin.getLogger().warning("Anti x-ray is off: ores can be seen through walls with x-ray. Turn on hiding.ores in "
                        + "config.yml, or Paper's own in config/paper-world-defaults.yml (anticheat.anti-xray.enabled: true).");
            }
            YamlConfiguration global = YamlConfiguration.loadConfiguration(new File(root, "config/paper-global.yml"));
            if (!plugin.getConfig().getBoolean("hiding.players.gear", true)) {
                plugin.getLogger().warning("hiding.players.gear is off: health-tag and armour mods read the durability, enchantments "
                        + "and stack counts of other players' gear.");
            }
            boolean randomFeatures = paper.getBoolean("feature-seeds.generate-random-seeds-for-all", false);
            boolean defaultSalts = spigot.getInt("world-settings.default.seed-village", 10387312) == 10387312;
            if (!randomFeatures && defaultSalts) {
                plugin.getLogger().warning("Structures and ores are placed with the vanilla salts, so a seed cracker can work "
                        + "out the world seed from what it sees. For NEW worlds set feature-seeds.generate-random-seeds-for-all: "
                        + "true in config/paper-world-defaults.yml (it cannot change land that already exists).");
            }
        } catch (Throwable ignored) {
            // not Paper, or unreadable: nothing to advise
        }
    }
}
