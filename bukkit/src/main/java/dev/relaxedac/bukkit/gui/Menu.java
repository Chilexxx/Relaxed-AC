package dev.relaxedac.bukkit.gui;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Minimal chest-menu framework (Spigot API only, so it works on Paper, Spigot, Purpur and Folia).
 * Items are read-only: every click and drag inside a menu is cancelled and routed to its handler.
 */
public final class Menu implements InventoryHolder {
    private final Inventory inventory;
    private final Map<Integer, Consumer<InventoryClickEvent>> handlers = new HashMap<>();

    public Menu(int rows, String title) {
        this.inventory = Bukkit.createInventory(this, rows * 9, title);
    }

    @Override
    public Inventory getInventory() { return inventory; }

    public Menu set(int slot, ItemStack item, Consumer<InventoryClickEvent> onClick) {
        inventory.setItem(slot, item);
        if (onClick != null) handlers.put(slot, onClick);
        else handlers.remove(slot);
        return this;
    }

    public Menu set(int slot, ItemStack item) { return set(slot, item, null); }

    public void open(Player p) { p.openInventory(inventory); }

    public static ItemStack item(Material m, String name, String... lore) {
        return item(m, name, Arrays.asList(lore));
    }

    @SuppressWarnings("deprecation")
    public static ItemStack item(Material m, String name, List<String> lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            meta.setLore(new ArrayList<>(lore));
            meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ATTRIBUTES); // no "6 Attack Damage" under a sword icon
            it.setItemMeta(meta);
        }
        return it;
    }

    /** Wraps long text into lore lines of at most {@code width} characters. */
    public static List<String> wrap(String prefix, String text, int width) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            if (line.length() + word.length() + 1 > width && !line.isEmpty()) {
                out.add(prefix + line);
                line.setLength(0);
            }
            if (!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        if (!line.isEmpty()) out.add(prefix + line);
        return out;
    }

    /** Routes clicks; registered once by the plugin. */
    public static final class Listen implements Listener {
        @EventHandler(ignoreCancelled = false)
        public void onClick(InventoryClickEvent e) {
            if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
            e.setCancelled(true);
            if (e.getClickedInventory() == null || e.getClickedInventory() != e.getView().getTopInventory()) return;
            Consumer<InventoryClickEvent> h = menu.handlers.get(e.getRawSlot());
            if (h == null) return;
            // menus edit the live config: one edit (and its save and reload) at a time, even on Folia where
            // two staff can click in different regions at once
            synchronized (dev.relaxedac.bukkit.RelaxedAC.CONFIG_LOCK) {
                h.accept(e);
            }
        }

        @EventHandler(ignoreCancelled = false)
        public void onDrag(InventoryDragEvent e) {
            if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
        }
    }
}
