package net.domcraft.dombetaticket.listener;

import net.domcraft.dombetaticket.DomBetaTicketPlugin;
import net.domcraft.dombetaticket.item.TicketItems;
import net.domcraft.dombetaticket.mpb.MpbSyncGuard;
import net.domcraft.dombetaticket.storage.TicketRow;
import org.bukkit.Bukkit;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;

import java.util.*;

public final class TicketSweepListener implements Listener {
    private final DomBetaTicketPlugin plugin;
    private final Set<UUID> scanning = new HashSet<>();
    private final Set<Inventory> containers = Collections.newSetFromMap(new IdentityHashMap<>());

    public TicketSweepListener(DomBetaTicketPlugin plugin) { this.plugin = plugin; }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        long delay = Math.max(0, plugin.getConfig().getLong("sweep.join-delay-ticks", 100));
        Bukkit.getScheduler().runTaskLater(plugin, () -> joinSweep(player, 0), delay);
    }

    private void joinSweep(Player player, int retries) {
        if (!player.isOnline()) return;
        if (MpbSyncGuard.isLocked(player)) {
            if (retries < 10) Bukkit.getScheduler().runTaskLater(plugin, () -> joinSweep(player, retries + 1), 40);
            return;
        }
        sweep(player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        // 採掘中は拾うたびに飛んでくるので、拾ったのがチケットのときだけ走査する
        if (event.getEntity() instanceof Player player
                && plugin.items().serialOf(event.getItem().getItemStack()).isPresent()) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> sweep(player), 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (event.getPlayer() instanceof Player player
                && top.getType() != InventoryType.PLAYER && top.getType() != InventoryType.ENDER_CHEST) {
            sweepContainer(player, top);
        }
    }

    public void sweep(Player player) {
        UUID id = player.getUniqueId();
        if (!canSweep(player) || !scanning.add(id)) return;
        List<Slot> slots = playerSlots(plugin.items(), player);
        scan(player, slots, true, () -> scanning.remove(id));
    }

    public void sweepContainer(Player opener, Inventory top) {
        if (!canSweep(opener) || !containers.add(top)) return;
        List<Slot> slots = new ArrayList<>();
        collect(plugin.items(), top, "container:" + top.getType() + ":" + top.getLocation(), slots);
        scan(opener, slots, false, () -> containers.remove(top));
    }

    private boolean canSweep(Player player) {
        return player.isOnline() && plugin.isReady() && !plugin.isRedeeming(player.getUniqueId())
                && !MpbSyncGuard.isLocked(player);
    }

    private void scan(Player player, List<Slot> slots, boolean holderCheck, Runnable done) {
        Map<UUID, Slot> tickets = new LinkedHashMap<>();
        for (Slot slot : slots) {
            ItemStack item = slot.get();
            Optional<UUID> serial = plugin.items().serialOf(item);
            if (serial.isEmpty()) continue;
            UUID id = serial.get();
            if (item.getAmount() > 1) {
                int excess = item.getAmount() - 1;
                ItemStack one = item.clone();
                one.setAmount(1);
                slot.set(one);
                plugin.removed(player.getName(), id, "重複スタック:" + excess, slot.location());
            }
            if (tickets.putIfAbsent(id, slot) != null) remove(player, slot, id, "同一走査内の重複");
        }
        if (tickets.isEmpty()) { done.run(); return; }
        plugin.async(() -> plugin.storage().lookup(tickets.keySet()), rows -> {
            try {
                if (!canSweep(player)) return;
                List<UUID> touch = new ArrayList<>();
                for (var entry : tickets.entrySet()) {
                    UUID serial = entry.getKey();
                    Slot slot = entry.getValue();
                    if (!matches(slot, serial)) continue;
                    TicketRow row = rows.get(serial);
                    if (row == null || !row.materialized() || !"ISSUED".equals(row.status())) {
                        remove(player, slot, serial, row == null ? "台帳に無し" : !row.materialized() ? "未実体化" : row.status());
                        continue;
                    }
                    if (!holderCheck) continue;
                    UUID holder = row.lastHolderUuid();
                    if (holder != null && !holder.equals(player.getUniqueId())) {
                        Player other = Bukkit.getPlayer(holder);
                        if (other != null && other.isOnline()) {
                            // 同期途中の相手の持ち物を根拠に削除・譲渡判定しない。
                            if (MpbSyncGuard.isLocked(other)) continue;
                            if (contains(other, serial)) {
                                remove(player, slot, serial, "オンラインの既存持ち主と重複:" + holder);
                                continue;
                            }
                        }
                    }
                    touch.add(serial);
                }
                if (!touch.isEmpty()) {
                    UUID owner = player.getUniqueId();
                    plugin.async(() -> {
                        for (UUID serial : touch) plugin.storage().touchHolder(serial, owner);
                        return null;
                    }, ignored -> {}, () -> {});
                }
            } finally { done.run(); }
        }, done);
    }

    private boolean matches(Slot slot, UUID serial) {
        return plugin.items().serialOf(slot.get()).filter(serial::equals).isPresent();
    }

    private void remove(Player player, Slot slot, UUID serial, String reason) {
        if (!matches(slot, serial)) return;
        slot.set(null);
        plugin.removed(player.getName(), serial, reason, slot.location());
    }

    private boolean contains(Player player, UUID serial) {
        for (Slot slot : playerSlots(plugin.items(), player)) if (matches(slot, serial)) return true;
        return false;
    }

    /**
     * メインスレッド上で、その時点の持ち物・エンダーチェストとシュルカー1段のうち、チケットがある枠だけを列挙する。
     * 全枠を並べると Slot#get のたびにシュルカーのメタを複製し直すので、ここで絞っておく。
     */
    public static List<Slot> playerSlots(TicketItems items, Player player) {
        List<Slot> slots = new ArrayList<>();
        collect(items, player.getInventory(), "inventory", slots);
        collect(items, player.getEnderChest(), "enderchest", slots);
        return slots;
    }

    private static void collect(TicketItems items, Inventory inventory, String location, List<Slot> slots) {
        for (int i = 0; i < inventory.getSize(); i++) {
            ItemStack item = inventory.getItem(i);
            if (item == null || !item.hasItemMeta()) continue;
            if (items.serialOf(item).isPresent()) {
                slots.add(new Slot(inventory, i, -1, location));
                continue;
            }
            if (item.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox box) {
                ItemStack[] inner = box.getInventory().getContents();
                for (int j = 0; j < inner.length; j++) {
                    if (items.serialOf(inner[j]).isPresent()) slots.add(new Slot(inventory, i, j, location));
                }
            }
        }
    }

    /** 毎回親アイテムを読み直すことで、非同期照合中の移動やシュルカー内の別スロット変更を保持する。 */
    public record Slot(Inventory inventory, int index, int inner, String base) {
        public String location() { return base + "[" + index + "]" + (inner < 0 ? "" : "/shulker[" + inner + "]"); }

        public ItemStack get() {
            ItemStack parent = inventory.getItem(index);
            if (inner < 0) return parent;
            if (parent != null && parent.getItemMeta() instanceof BlockStateMeta meta
                    && meta.getBlockState() instanceof ShulkerBox box) return box.getInventory().getItem(inner);
            return null;
        }

        public void set(ItemStack item) {
            if (inner < 0) { inventory.setItem(index, item); return; }
            ItemStack parent = inventory.getItem(index);
            if (parent != null && parent.getItemMeta() instanceof BlockStateMeta meta
                    && meta.getBlockState() instanceof ShulkerBox box) {
                ItemStack updated = parent.clone();
                box.getInventory().setItem(inner, item);
                meta.setBlockState(box);
                updated.setItemMeta(meta);
                inventory.setItem(index, updated);
            }
        }
    }
}
