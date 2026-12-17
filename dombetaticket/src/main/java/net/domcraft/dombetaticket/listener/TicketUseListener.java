package net.domcraft.dombetaticket.listener;

import net.domcraft.dombetaticket.DomBetaTicketPlugin;
import net.domcraft.dombetaticket.mpb.MpbSyncGuard;
import net.domcraft.dombetaticket.storage.RedeemResult;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;

import java.util.*;

public final class TicketUseListener implements Listener {
    private final DomBetaTicketPlugin plugin;
    private final Map<UUID, Integer> lastTick = new HashMap<>();
    private final Set<UUID> processing = new HashSet<>();

    public TicketUseListener(DomBetaTicketPlugin plugin) { this.plugin = plugin; }
    public boolean isProcessing(UUID player) { return processing.contains(player); }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        Optional<UUID> serial = plugin.items().serialOf(event.getItem());
        if (serial.isEmpty()) return;
        event.setUseItemInHand(Event.Result.DENY);
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setCancelled(true);
        if (event.getHand() != null) use(event.getPlayer(), serial.get());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Optional<UUID> serial = plugin.items().serialOf(event.getPlayer().getInventory().getItem(event.getHand()));
        if (serial.isEmpty()) return;
        event.setCancelled(true);
        use(event.getPlayer(), serial.get());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlace(BlockPlaceEvent event) {
        if (plugin.items().serialOf(event.getItemInHand()).isPresent()) event.setCancelled(true);
    }

    @EventHandler
    public void onCraft(PrepareItemCraftEvent event) {
        for (ItemStack item : event.getInventory().getMatrix()) {
            if (plugin.items().serialOf(item).isPresent()) { event.getInventory().setResult(null); return; }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastTick.remove(event.getPlayer().getUniqueId());
        // processing は DB の完了時に解除し、再接続による二重投入を防ぐ。
    }

    private void use(Player player, UUID serial) {
        UUID id = player.getUniqueId();
        int tick = Bukkit.getCurrentTick();
        Integer previous = lastTick.put(id, tick);
        if (previous != null && previous == tick) return;
        if (!plugin.isOpen()) { plugin.message(player, DomBetaTicketPlugin.CLOSED); return; }
        if (MpbSyncGuard.isLocked(player)) { plugin.message(player, DomBetaTicketPlugin.SYNCING); return; }
        if (!processing.add(id)) return;
        String name = player.getName();
        String server = plugin.serverName();
        plugin.async(() -> {
            // 成功後の INFO 用ラベルは PDC ではなく台帳から取得する。
            var row = plugin.storage().lookup(List.of(serial)).get(serial);
            RedeemResult result = plugin.storage().redeem(serial, id, name, server);
            return new Outcome(result, row == null ? "unknown" : row.label());
        }, outcome -> {
            try {
                if (outcome.result() == RedeemResult.OK) {
                    plugin.getLogger().info("name=" + name + " uuid=" + id + " serial=" + serial + " label=" + outcome.label());
                }
                Player current = Bukkit.getPlayer(id);
                if (current == null || !current.isOnline()) return;
                switch (outcome.result()) {
                    case OK -> {
                        if (!MpbSyncGuard.isLocked(current)) consume(current, serial, false);
                        plugin.message(current, "クローズドβの参加登録が完了しました");
                        current.playSound(current.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
                    }
                    case ALREADY_REGISTERED -> plugin.message(current, "あなたは既に参加登録済みです。このチケットは他の人に譲れます");
                    case NOT_USABLE -> {
                        plugin.message(current, "このチケットは使えません（使用済み・無効）");
                        if (!MpbSyncGuard.isLocked(current)) consume(current, serial, true);
                    }
                    case ERROR -> plugin.message(current, "登録に失敗しました。時間をおいてもう一度");
                }
            } finally { processing.remove(id); }
        }, () -> {
            processing.remove(id);
            if (player.isOnline()) plugin.message(player, "登録に失敗しました。時間をおいてもう一度");
        });
    }

    private void consume(Player player, UUID serial, boolean invalid) {
        for (var slot : TicketSweepListener.playerSlots(plugin.items(), player)) {
            ItemStack item = slot.get();
            if (plugin.items().serialOf(item).filter(serial::equals).isEmpty()) continue;
            if (invalid || item.getAmount() <= 1) slot.set(null);
            else {
                ItemStack remainder = item.clone();
                remainder.setAmount(item.getAmount() - 1);
                slot.set(remainder);
            }
            if (invalid) plugin.removed(player.getName(), serial, "使用済み・無効", slot.location());
            return;
        }
    }

    private record Outcome(RedeemResult result, String label) {}
}
