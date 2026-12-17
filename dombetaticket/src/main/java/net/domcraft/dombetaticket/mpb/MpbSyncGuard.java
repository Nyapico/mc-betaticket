package net.domcraft.dombetaticket.mpb;

import de.lostesburger.mySqlPlayerBridge.Main;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * MySqlPlayerBridge の同期ロック判定。DomCore の SandbagSyncGuard#isLocked と同じ述語。
 * <ul>
 *   <li>MPB が入っていない / 無効 → false（ロックなし）</li>
 *   <li>MPB が有効なのに参照できない（版違い・初期化前） → true（拒否）</li>
 * </ul>
 * MPB のクラスは enabled を確かめた後にだけ解決する（MpbAccess に閉じ込める）ので、
 * MPB が無くても DomVoucher は enable できる。
 */
public final class MpbSyncGuard {
    private MpbSyncGuard() {}

    public static boolean isLocked(Player player) {
        if (player == null) return false;
        Plugin bridge = Bukkit.getPluginManager().getPlugin("MySqlPlayerBridge");
        if (bridge == null || !bridge.isEnabled()) return false;
        try {
            return MpbAccess.isLocked(player);
        } catch (LinkageError | IllegalStateException unavailable) {
            return true;
        } catch (RuntimeException unexpected) {
            return true;
        }
    }

    private static final class MpbAccess {
        static boolean isLocked(Player player) {
            if (Main.mySqlConnectionHandler == null) return true;
            var manager = Main.mySqlConnectionHandler.getMySqlDataManager();
            return manager == null || manager.isJoinSyncLocked(player.getUniqueId())
                    || manager.inventoryReceipts().isInventoryTransactionPending(player.getUniqueId());
        }
    }
}
