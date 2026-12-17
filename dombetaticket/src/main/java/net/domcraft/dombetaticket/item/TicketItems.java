package net.domcraft.dombetaticket.item;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class TicketItems {
    private final NamespacedKey serialKey;
    private final NamespacedKey labelKey;

    public TicketItems(Plugin plugin) {
        serialKey = new NamespacedKey(plugin, "serial");
        labelKey = new NamespacedKey(plugin, "label");
    }

    public ItemStack create(UUID serial, String label) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        meta.setMaxStackSize(1);
        meta.setEnchantmentGlintOverride(true);
        meta.displayName(Component.text("クローズドβ参加チケット", NamedTextColor.GOLD,
                TextDecoration.BOLD).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(gray("ダンジョン鯖 クローズドβテスト"), gray("右クリックで参加登録（消費）"),
                gray("譲渡できます"), gray("No. " + serial.toString().substring(0, 8))));
        meta.getPersistentDataContainer().set(serialKey, PersistentDataType.STRING, serial.toString());
        meta.getPersistentDataContainer().set(labelKey, PersistentDataType.STRING, label);
        item.setItemMeta(meta);
        return item;
    }

    private Component gray(String text) {
        return Component.text(text, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false);
    }

    public Optional<UUID> serialOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return Optional.empty();
        try {
            String value = item.getItemMeta().getPersistentDataContainer().get(serialKey, PersistentDataType.STRING);
            if (value == null) return Optional.empty();
            UUID serial = UUID.fromString(value);
            return serial.toString().equalsIgnoreCase(value) ? Optional.of(serial) : Optional.empty();
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
