package id.enchanthammer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class EnchantHammerPlugin extends JavaPlugin implements Listener {

    private final MiniMessage mm = MiniMessage.miniMessage();

    private String hammerId;
    private Set<String> blacklist = new HashSet<>();
    private Component menuTitle;
    private Component menuLore;

    // ItemsAdder diakses lewat reflection supaya tidak perlu dependency saat compile
    private Method iaByItemStack;
    private Method iaGetNamespacedId;
    private boolean iaTried;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof MenuHolder) {
                p.closeInventory(); // palu dikembalikan lewat InventoryCloseEvent
            }
        }
    }

    private void loadSettings() {
        reloadConfig();
        hammerId = getConfig().getString("hammer-id", "namespace:enchant_hammer");
        blacklist = new HashSet<>();
        for (String s : getConfig().getStringList("blacklist")) {
            blacklist.add(s.toLowerCase());
        }
        menuTitle = mm.deserialize(getConfig().getString("menu-title", "Pilih enchant"));
        menuLore = mm.deserialize(getConfig().getString("menu-lore", "Klik untuk mengambil"))
                .decoration(TextDecoration.ITALIC, false);
    }

    private Component msg(String key) {
        return mm.deserialize(getConfig().getString("messages." + key, ""));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            loadSettings();
            sender.sendMessage(msg("reloaded"));
            return true;
        }
        return false;
    }

    // ---------- ItemsAdder ----------

    private String itemsAdderId(ItemStack item) {
        if (!iaTried) {
            iaTried = true;
            try {
                Class<?> c = Class.forName("dev.lone.itemsadder.api.CustomStack");
                iaByItemStack = c.getMethod("byItemStack", ItemStack.class);
                iaGetNamespacedId = c.getMethod("getNamespacedID");
            } catch (ReflectiveOperationException ex) {
                getLogger().warning("ItemsAdder tidak ditemukan, palu tidak akan dikenali.");
            }
        }
        if (iaByItemStack == null) return null;
        try {
            Object stack = iaByItemStack.invoke(null, item);
            if (stack == null) return null;
            return (String) iaGetNamespacedId.invoke(stack);
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    private boolean isHammer(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        String id = itemsAdderId(item);
        return id != null && id.equalsIgnoreCase(hammerId);
    }

    // ---------- Event ----------

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player player)) return;

        // Klik di dalam menu pilihan enchant
        if (e.getView().getTopInventory().getHolder() instanceof MenuHolder holder) {
            e.setCancelled(true);
            if (e.getClickedInventory() == null
                    || e.getClickedInventory() != e.getView().getTopInventory()) return;
            Enchantment chosen = holder.choices.get(e.getSlot());
            if (chosen != null) extract(player, holder, chosen);
            return;
        }

        // Palu dijatuhkan ke item di inventory pemain
        if (!(e.getClickedInventory() instanceof PlayerInventory)) return;
        if (e.getClick() != ClickType.LEFT && e.getClick() != ClickType.RIGHT) return;

        ItemStack cursor = e.getCursor();
        if (!isHammer(cursor)) return;

        ItemStack target = e.getCurrentItem();
        if (target == null || target.getType().isAir()
                || target.getType() == Material.ENCHANTED_BOOK
                || isHammer(target)) return;

        e.setCancelled(true);

        Map<Enchantment, Integer> options = removable(target);
        if (options.isEmpty()) {
            player.sendMessage(msg("no-enchants"));
            return;
        }

        final int slot = e.getSlot();
        final ItemStack snapshot = target.clone();

        // Buka menu di tick berikutnya (aman dari event klik)
        Bukkit.getScheduler().runTask(this, () -> {
            if (!player.isOnline()) return;
            ItemStack cur = player.getItemOnCursor();
            if (!isHammer(cur)) return;
            ItemStack now = player.getInventory().getItem(slot);
            if (now == null || !now.isSimilar(snapshot)) return;

            // Ambil 1 palu dari cursor, simpan di menu
            ItemStack hammer = cur.clone();
            hammer.setAmount(1);
            if (cur.getAmount() > 1) {
                ItemStack rest = cur.clone();
                rest.setAmount(cur.getAmount() - 1);
                player.setItemOnCursor(rest);
            } else {
                player.setItemOnCursor(null);
            }
            openMenu(player, hammer, slot, snapshot, options);
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (!(e.getInventory().getHolder() instanceof MenuHolder holder)) return;
        if (holder.done) return;
        holder.done = true;
        if (e.getPlayer() instanceof Player p) {
            give(p, holder.hammer);
            p.sendMessage(msg("cancelled"));
        }
    }

    // ---------- Logika ----------

    private Map<Enchantment, Integer> removable(ItemStack item) {
        Map<Enchantment, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<Enchantment, Integer> en : item.getEnchantments().entrySet()) {
            String key = en.getKey().getKey().toString().toLowerCase();
            if (!blacklist.contains(key)) result.put(en.getKey(), en.getValue());
        }
        return result;
    }

    private void openMenu(Player player, ItemStack hammer, int slot, ItemStack snapshot,
                          Map<Enchantment, Integer> options) {
        int size = Math.min(54, Math.max(9, ((options.size() + 8) / 9) * 9));
        MenuHolder holder = new MenuHolder(hammer, slot, snapshot);
        Inventory inv = Bukkit.createInventory(holder, size, menuTitle);
        holder.inventory = inv;

        int i = 0;
        for (Map.Entry<Enchantment, Integer> en : options.entrySet()) {
            if (i >= size) break;
            ItemStack icon = new ItemStack(Material.ENCHANTED_BOOK);
            ItemMeta meta = icon.getItemMeta();
            meta.displayName(en.getKey().displayName(en.getValue())
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(menuLore));
            icon.setItemMeta(meta);
            inv.setItem(i, icon);
            holder.choices.put(i, en.getKey());
            i++;
        }
        player.openInventory(inv);
    }

    private void extract(Player player, MenuHolder holder, Enchantment ench) {
        PlayerInventory inv = player.getInventory();
        ItemStack current = inv.getItem(holder.slot);

        if (current == null || !current.isSimilar(holder.snapshot)
                || current.getEnchantmentLevel(ench) <= 0) {
            player.sendMessage(msg("changed"));
            player.closeInventory(); // palu dikembalikan di onClose
            return;
        }

        int level = current.getEnchantmentLevel(ench);

        ItemMeta meta = current.getItemMeta();
        meta.removeEnchant(ench);
        current.setItemMeta(meta);
        inv.setItem(holder.slot, current);

        ItemStack book = new ItemStack(Material.ENCHANTED_BOOK);
        EnchantmentStorageMeta bookMeta = (EnchantmentStorageMeta) book.getItemMeta();
        bookMeta.addStoredEnchant(ench, level, true);
        book.setItemMeta(bookMeta);
        give(player, book);

        holder.done = true; // palu terpakai, jangan dikembalikan
        player.closeInventory();
        player.sendMessage(msg("done"));
    }

    private void give(Player player, ItemStack item) {
        Map<Integer, ItemStack> left = player.getInventory().addItem(item);
        for (ItemStack rest : left.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), rest);
        }
    }

    private static final class MenuHolder implements InventoryHolder {
        final ItemStack hammer;
        final int slot;
        final ItemStack snapshot;
        final Map<Integer, Enchantment> choices = new HashMap<>();
        Inventory inventory;
        boolean done;

        MenuHolder(ItemStack hammer, int slot, ItemStack snapshot) {
            this.hammer = hammer;
            this.slot = slot;
            this.snapshot = snapshot;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
