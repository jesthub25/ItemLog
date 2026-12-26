package com.jestron.itemlog;

import com.jestron.itemlog.command.ItemLogCommand;
import com.jestron.itemlog.config.ConfigManager;
import com.jestron.itemlog.database.Database;
import com.jestron.itemlog.gui.GUIListener;
import com.jestron.itemlog.gui.GUIManager;
import com.jestron.itemlog.listener.TrackingListener;
import com.jestron.itemlog.service.LogService;
import com.jestron.itemlog.service.NameCache;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.sql.SQLException;
import java.util.logging.Level;

/**
 * ItemLog — Spigot / Paper / Purpur 1.16.5 – 1.21.x
 *
 * Açılış sırası: config → veritabanı → servis → GUI → listener → komut → görevler.
 */
public final class ItemLog extends JavaPlugin {

    private static final long RETENTION_INTERVAL_TICKS = 20L * 60L * 60L * 6L; // 6 saat

    private ConfigManager configManager;
    private Database database;
    private LogService logService;
    private GUIManager guiManager;

    private TrackingListener trackingListener;
    private final NameCache nameCache = new NameCache();
    private BukkitTask retentionTask;

    @Override
    public void onEnable() {
        configManager = new ConfigManager(this);
        try {
            configManager.reload();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "config.yml okunamadı (YAML yazım hatası olabilir), eklenti kapatılıyor: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        database = Database.create(this, configManager.raw());
        try {
            database.connect();
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Veritabanına bağlanılamadı (" + database.getTypeName()
                    + "): " + t.getMessage() + " — eklenti kapatılıyor.", t);
            database.close();
            database = null;
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        logService = new LogService(this, database);
        guiManager = new GUIManager(this);
        trackingListener = new TrackingListener(this, logService);

        getServer().getPluginManager().registerEvents(trackingListener, this);
        getServer().getPluginManager().registerEvents(new GUIListener(this, guiManager), this);

        ItemLogCommand command = new ItemLogCommand(this);
        bind("itemlog", command, command);
        bind("itemlogreload", command, command);

        retentionTask = getServer().getScheduler().runTaskTimer(this, () -> logService.purgeOld(),
                20L * 30L, RETENTION_INTERVAL_TICKS);
        loadNames();

        getLogger().info("ItemLog v" + getDescription().getVersion() + " etkin — sunucu: "
                + getServer().getName() + " " + getServer().getBukkitVersion());
    }

    @Override
    public void onDisable() {
        if (retentionTask != null) retentionTask.cancel();
        if (guiManager != null) guiManager.closeAll();
        if (trackingListener != null) trackingListener.flushAll();
        if (logService != null) logService.shutdown();   // kuyruktaki tüm loglar yazılır
        if (database != null) database.close();
        getLogger().info("ItemLog devre dışı.");
    }

    /** /itemlog reload — dosya bozuksa istisna fırlatır, eski ayarlar geçerli kalır. */
    public void reloadPlugin() throws Exception {
        configManager.reload();
        logService.purgeOld();
    }

    /** Async işten ana thread'e dönüş. Eklenti kapanmışsa sessizce vazgeçer. */
    public void sync(Runnable task) {
        if (!isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(this, task);
        } catch (RuntimeException ex) {
            if (isEnabled()) throw ex;   // kontrol ile zamanlama arasında kapandıysa yok say
        }
    }

    private void bind(String name, CommandExecutor executor, TabCompleter completer) {
        PluginCommand cmd = getCommand(name);
        if (cmd == null) {
            getLogger().warning("plugin.yml içinde '" + name + "' komutu yok!");
            return;
        }
        cmd.setExecutor(executor);
        cmd.setTabCompleter(completer);
    }

    /** Tab tamamlama isimlerini arka planda bir kez yükler; sonrası yeni loglarla güncellenir. */
    private void loadNames() {
        final Database db = database;
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String name = "";
                for (int i = 0; i < NameCache.LIMIT && isEnabled(); i++) {
                    name = db.nextPlayerName(name);
                    if (name == null) return;
                    nameCache.add(name);
                }
            } catch (SQLException ex) {
                if (isEnabled()) getLogger().warning("Oyuncu adları yüklenemedi: " + ex.getMessage());
            }
        });
    }

    public ConfigManager getConfigManager() { return configManager; }
    public Database getDatabase()           { return database; }
    public LogService getLogService()       { return logService; }
    public GUIManager getGuiManager()       { return guiManager; }
    public NameCache getNameCache()         { return nameCache; }
}
