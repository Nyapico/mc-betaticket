package net.domcraft.dombetaticket;

import net.domcraft.dombetaticket.command.BetaTicketCommand;
import net.domcraft.dombetaticket.item.TicketItems;
import net.domcraft.dombetaticket.listener.TicketSweepListener;
import net.domcraft.dombetaticket.listener.TicketUseListener;
import net.domcraft.dombetaticket.storage.TicketStorage;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class DomBetaTicketPlugin extends JavaPlugin {
    public static final String PREFIX = "§6[β]§r ";
    public static final String CLOSED = "まだ使えません。開始のお知らせをお待ちください";
    public static final String SYNCING = "同期中です。少し待ってからもう一度";
    private ExecutorService db;
    private TicketStorage storage;
    private TicketItems items;
    private TicketUseListener use;
    private volatile boolean open;
    private volatile boolean stopping;
    private volatile boolean ready;
    private boolean polling;
    private String serverName;

    @Override
    public void onEnable() {
        stopping = false;
        saveDefaultConfig();
        serverName = getConfig().getString("server-name", "hub");
        db = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(() -> {
                try { r.run(); }
                finally { if (storage != null) storage.close(); }
            }, "DomBetaTicket-DB");
            thread.setDaemon(true);
            return thread;
        });
        storage = new TicketStorage(this);
        items = new TicketItems(this);
        use = new TicketUseListener(this);
        TicketSweepListener sweep = new TicketSweepListener(this);
        Bukkit.getPluginManager().registerEvents(use, this);
        Bukkit.getPluginManager().registerEvents(sweep, this);
        BetaTicketCommand command = new BetaTicketCommand(this);
        Bukkit.getPluginManager().registerEvents(command, this);
        var registered = getCommand("betaticket");
        if (registered == null) throw new IllegalStateException("betaticket が plugin.yml にありません");
        registered.setExecutor(command);
        registered.setTabCompleter(command);
        applyOpen(false);
        poll();
        long syncTicks = Math.max(1, getConfig().getLong("sync-interval-seconds", 30)) * 20L;
        Bukkit.getScheduler().runTaskTimer(this, this::poll, syncTicks, syncTicks);
        long sweepTicks = Math.max(1, getConfig().getLong("sweep.scan-interval-seconds", 300)) * 20L;
        Bukkit.getScheduler().runTaskTimer(this, () -> Bukkit.getOnlinePlayers().forEach(sweep::sweep), sweepTicks, sweepTicks);
    }

    private void poll() {
        if (polling) return;
        polling = true;
        async(() -> {
            if (!ready) storage.init();
            return storage.readOpen();
        }, value -> {
            ready = true;
            polling = false;
            // 変わったときだけ反映する。毎回 updateCommands すると 30 秒ごとに全員へコマンド一覧を送り直す
            if (value != open) applyOpen(value);
        }, () -> {
            polling = false;
            ready = false;
            // DB が一時的に落ちただけで β を閉じない。開閉はそのまま、次の同期で読み直す
        });
    }

    public Executor db() { return db; }
    public boolean isOpen() { return open; }
    public boolean isReady() { return ready; }
    public String serverName() { return serverName; }
    public TicketStorage storage() { return storage; }
    public TicketItems items() { return items; }
    public boolean isRedeeming(UUID player) { return use.isProcessing(player); }

    /** メインスレッドからのみ呼ぶ。 */
    public void applyOpen(boolean open) {
        this.open = open;
        Permission permission = Bukkit.getPluginManager().getPermission("dombetaticket.use");
        PermissionDefault target = open ? PermissionDefault.TRUE : PermissionDefault.OP;
        if (permission != null) permission.setDefault(target);
        // 初期化時も実行し、コマンド一覧を現在の default に揃える。
        Bukkit.getOnlinePlayers().forEach(player -> {
            player.recalculatePermissions();
            player.updateCommands();
        });
    }

    public void runMain(Runnable task) {
        if (stopping || !isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!stopping) task.run();
            });
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // 停止とコールバックが重なった場合。
        }
    }

    @FunctionalInterface
    public interface DbCall<T> { T run() throws Exception; }

    public <T> void async(DbCall<T> task, Consumer<T> success, Runnable failure) {
        try {
            db.execute(() -> {
                try {
                    T result = task.run();
                    runMain(() -> success.accept(result));
                } catch (Exception ex) {
                    // JDBC の例外本文には接続情報等が含まれ得るので出さない。
                    getLogger().warning("DB 処理に失敗しました（" + ex.getClass().getSimpleName() + "）");
                    runMain(failure);
                }
            });
        } catch (RejectedExecutionException ex) {
            if (!stopping) failure.run();
        }
    }

    public void message(CommandSender sender, String text) { sender.sendMessage(PREFIX + text); }

    public void removed(String player, UUID serial, String reason, String location) {
        String line = OffsetDateTime.now() + " server=" + serverName + " player=" + player
                + " serial=" + serial + " reason=" + reason + " location=" + location;
        getLogger().warning(line);
        try {
            db.execute(() -> {
                try {
                    Files.createDirectories(getDataFolder().toPath());
                    Files.writeString(getDataFolder().toPath().resolve("removed.log"), line + "\n",
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException ex) {
                    getLogger().warning("removed.log に記録できませんでした");
                }
            });
        } catch (RejectedExecutionException ignored) {
            getLogger().warning("停止中のため removed.log に記録できませんでした");
        }
    }

    @Override
    public void onDisable() {
        stopping = true;
        ready = false;
        open = false;
        Bukkit.getScheduler().cancelTasks(this);
        if (db == null) return;
        // worker 終了時の finally で接続を閉じ、進行中の SQL と競合させない。
        db.shutdown();
        try {
            if (!db.awaitTermination(5, TimeUnit.SECONDS)) {
                getLogger().warning("DB スレッドが5秒以内に終了しませんでした");
                db.shutdownNow();
            }
        } catch (InterruptedException ex) {
            db.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
