package net.domcraft.dombetaticket.command;

import net.domcraft.dombetaticket.DomBetaTicketPlugin;
import net.domcraft.dombetaticket.mpb.MpbSyncGuard;
import net.domcraft.dombetaticket.storage.TicketRow;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;

import java.util.*;

public final class BetaTicketCommand implements TabExecutor, Listener {
    private static final List<String> ADMIN = List.of("mint", "code", "list", "info", "revoke", "open", "close");
    private final DomBetaTicketPlugin plugin;
    private final Map<UUID, Long> nextClaim = new HashMap<>();
    private final Set<UUID> claiming = new HashSet<>();

    public BetaTicketCommand(DomBetaTicketPlugin plugin) { this.plugin = plugin; }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String alias, String[] args) {
        boolean admin = sender.hasPermission("dombetaticket.admin");
        if (!admin && (!plugin.isOpen() || !sender.hasPermission("dombetaticket.use"))) {
            plugin.message(sender, DomBetaTicketPlugin.CLOSED);
            return true;
        }
        if (args.length == 0) { help(sender, admin); return true; }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (ADMIN.contains(sub) && !admin) {
            plugin.message(sender, "このコマンドを実行する権限がありません");
            return true;
        }
        if ((sub.equals("claim") || sub.equals("status")) && !plugin.isOpen()) {
            plugin.message(sender, DomBetaTicketPlugin.CLOSED);
            return true;
        }
        if (!plugin.isReady()) {
            plugin.message(sender, "DB の準備ができていません。時間をおいてもう一度");
            return true;
        }
        switch (sub) {
            case "claim" -> claim(sender, args);
            case "status" -> status(sender, args);
            case "mint" -> mint(sender, args);
            case "code" -> code(sender, args);
            case "list" -> participants(sender, args);
            case "info" -> info(sender, args);
            case "revoke" -> revoke(sender, args);
            case "open", "close" -> setOpen(sender, args, sub.equals("open"));
            default -> help(sender, admin);
        }
        return true;
    }

    private void help(CommandSender sender, boolean admin) {
        if (plugin.isOpen() && sender.hasPermission("dombetaticket.use")) {
            plugin.message(sender, "/betaticket claim <コード> / status");
        }
        if (admin) {
            plugin.message(sender, "/betaticket mint <label> [player] / code <label> / list");
            plugin.message(sender, "/betaticket info <serial または先頭8文字> / revoke <serial> / open / close");
        }
    }

    private Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player player) return player;
        plugin.message(sender, "プレイヤーとして実行してください");
        return null;
    }

    private boolean locked(Player player) {
        if (!MpbSyncGuard.isLocked(player)) return false;
        plugin.message(player, DomBetaTicketPlugin.SYNCING);
        return true;
    }

    private void claim(CommandSender sender, String[] args) {
        if (args.length < 2) { plugin.message(sender, "/betaticket claim <コード>"); return; }
        Player player = requirePlayer(sender);
        if (player == null || locked(player)) return;
        UUID id = player.getUniqueId();
        long now = System.nanoTime();
        if (claiming.contains(id) || now < nextClaim.getOrDefault(id, Long.MIN_VALUE)) {
            plugin.message(player, "少し待ってからもう一度お試しください");
            return;
        }
        long cooldown = Math.max(0, plugin.getConfig().getLong("claim-cooldown-seconds", 3)) * 1_000_000_000L;
        nextClaim.put(id, now + cooldown);
        claiming.add(id);
        String name = player.getName();
        String code = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        plugin.async(() -> {
            Optional<UUID> serial = plugin.storage().claimCode(code, id, name);
            return serial.isEmpty() ? null : plugin.storage().lookup(List.of(serial.get())).get(serial.get());
        }, row -> {
            claiming.remove(id);
            if (row == null) {
                plugin.message(sender, "コードが違うか、既に引き換えられています");
                return;
            }
            deliver(id, row.serial(), row.label());
        }, () -> {
            claiming.remove(id);
            plugin.message(sender, "引き換えに失敗しました。時間をおいてもう一度");
        });
    }

    private void status(CommandSender sender, String[] args) {
        if (args.length != 1) { plugin.message(sender, "/betaticket status"); return; }
        Player player = requirePlayer(sender);
        if (player == null) return;
        UUID id = player.getUniqueId();
        plugin.async(() -> plugin.storage().isRegistered(id), registered -> {
            if (!plugin.isOpen()) { plugin.message(sender, DomBetaTicketPlugin.CLOSED); return; }
            plugin.message(sender, registered ? "あなたはクローズドβの参加登録済みです" : "あなたはまだ参加登録していません");
        }, () -> dbError(sender));
    }

    private boolean label(CommandSender sender, String text) {
        if (text.matches("[a-z0-9-]{1,32}")) return true;
        plugin.message(sender, "label は半角小文字・数字・ハイフンの1〜32文字で指定してください");
        return false;
    }

    private void mint(CommandSender sender, String[] args) {
        if (args.length < 2 || args.length > 3) { plugin.message(sender, "/betaticket mint <label> [player]"); return; }
        if (!label(sender, args[1])) return;
        Player target = args.length == 3 ? Bukkit.getPlayer(args[2]) : requirePlayer(sender);
        if (target == null || !target.isOnline()) {
            if (args.length == 3) plugin.message(sender, "指定プレイヤーはオンラインではありません");
            return;
        }
        if (locked(target)) return;
        UUID id = target.getUniqueId();
        String label = args[1];
        String issuer = sender.getName();
        plugin.async(() -> plugin.storage().mint(label, issuer), serial -> {
            deliver(id, serial, label);
            plugin.message(sender, "発行しました: " + serial + " label=" + label);
        }, () -> dbError(sender));
    }

    private void deliver(UUID target, UUID serial, String label) {
        Player player = Bukkit.getPlayer(target);
        if (player == null || !player.isOnline() || MpbSyncGuard.isLocked(player)) {
            // DB 確定後に退出・同期が始まった場合は、同期中の持ち物には書き込まない。
            plugin.getLogger().warning("チケットを渡せませんでした: uuid=" + target + " serial=" + serial + " label=" + label);
            if (player != null) plugin.message(player, DomBetaTicketPlugin.SYNCING);
            return;
        }
        ItemStack item = plugin.items().create(serial, label);
        var leftovers = player.getInventory().addItem(item);
        leftovers.values().forEach(left -> player.getWorld().dropItemNaturally(player.getLocation(), left));
        plugin.message(player, "クローズドβ参加チケットを受け取りました");
    }

    private void code(CommandSender sender, String[] args) {
        if (args.length != 2) { plugin.message(sender, "/betaticket code <label>"); return; }
        if (!label(sender, args[1])) return;
        String label = args[1];
        String issuer = sender.getName();
        plugin.async(() -> plugin.storage().createCode(label, issuer), minted -> {
            // 実行者への返信だけ。平文コードを監査 INFO 等へ重複出力しない。
            if (sender instanceof Player) {
                sender.sendMessage(LegacyComponentSerializer.legacySection().deserialize(DomBetaTicketPlugin.PREFIX + "コード: " + minted.code())
                        .clickEvent(ClickEvent.copyToClipboard(minted.code())));
            } else {
                plugin.message(sender, "コード: " + minted.code());
            }
            plugin.message(sender, "serial=" + minted.serial() + " label=" + label);
        }, () -> dbError(sender));
    }

    private void participants(CommandSender sender, String[] args) {
        if (args.length != 1) { plugin.message(sender, "/betaticket list"); return; }
        plugin.async(() -> plugin.storage().listParticipants(), rows -> {
            plugin.message(sender, "参加者: " + rows.size() + "人");
            for (TicketRow row : rows) {
                plugin.message(sender, row.redeemedByName() + " / " + row.label() + " / " + row.redeemedAt() + " / " + row.redeemedServer());
            }
        }, () -> dbError(sender));
    }

    private void info(CommandSender sender, String[] args) {
        if (args.length != 2) { plugin.message(sender, "/betaticket info <serial または先頭8文字>"); return; }
        String query = args[1];
        plugin.async(() -> plugin.storage().find(query), found -> {
            if (found.isEmpty()) { plugin.message(sender, "見つからないか、先頭8文字が複数のチケットに一致します"); return; }
            TicketRow r = found.get();
            plugin.message(sender, "serial=" + r.serial() + " label=" + r.label() + " status=" + r.status()
                    + " materialized=" + r.materialized() + " claimed_by_uuid=" + r.claimedByUuid()
                    + " claimed_by_name=" + r.claimedByName() + " claimed_at=" + r.claimedAt()
                    + " redeemed_by_uuid=" + r.redeemedByUuid() + " redeemed_by_name=" + r.redeemedByName()
                    + " redeemed_at=" + r.redeemedAt() + " redeemed_server=" + r.redeemedServer()
                    + " last_holder_uuid=" + r.lastHolderUuid() + " last_seen_at=" + r.lastSeenAt()
                    + " issued_by=" + r.issuedBy() + " issued_at=" + r.issuedAt());
        }, () -> dbError(sender));
    }

    private void revoke(CommandSender sender, String[] args) {
        if (args.length != 2) { plugin.message(sender, "/betaticket revoke <serial>"); return; }
        UUID serial;
        try {
            serial = UUID.fromString(args[1]);
            if (!serial.toString().equalsIgnoreCase(args[1])) throw new IllegalArgumentException();
        } catch (IllegalArgumentException ex) {
            plugin.message(sender, "完全な serial（UUID）を指定してください");
            return;
        }
        plugin.async(() -> plugin.storage().revoke(serial), revoked ->
                plugin.message(sender, revoked ? "無効化しました: " + serial : "未発行か、既に使用済み・無効です"), () -> dbError(sender));
    }

    private void setOpen(CommandSender sender, String[] args, boolean open) {
        if (args.length != 1) { plugin.message(sender, "/betaticket " + (open ? "open" : "close")); return; }
        String by = sender.getName();
        plugin.async(() -> {
            plugin.storage().writeOpen(open, by);
            return open;
        }, value -> {
            plugin.applyOpen(value);
            plugin.message(sender, value ? "チケットの利用を開始しました" : "チケットの利用を停止しました");
        }, () -> dbError(sender));
    }

    private void dbError(CommandSender sender) { plugin.message(sender, "DB 処理に失敗しました。時間をおいてもう一度"); }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (!claiming.contains(id) && System.nanoTime() >= nextClaim.getOrDefault(id, Long.MIN_VALUE)) nextClaim.remove(id);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        boolean admin = sender.hasPermission("dombetaticket.admin");
        if (!admin && (!plugin.isOpen() || !sender.hasPermission("dombetaticket.use"))) return List.of();
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            if (plugin.isOpen() && sender.hasPermission("dombetaticket.use")) options.addAll(List.of("claim", "status"));
            if (admin) options.addAll(ADMIN);
        } else if (args.length == 3 && admin && args[0].equalsIgnoreCase("mint")) {
            Bukkit.getOnlinePlayers().forEach(player -> options.add(player.getName()));
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
