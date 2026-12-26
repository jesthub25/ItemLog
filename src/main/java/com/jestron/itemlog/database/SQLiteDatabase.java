package com.jestron.itemlog.database;

import com.jestron.itemlog.ItemLog;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite: tek kalıcı bağlantı + kilit.
 * Kilit, işlemin tamamı boyunca tutulur; böylece aynı bağlantı iki thread
 * tarafından aynı anda kullanılmaz.
 * SQLite JDBC sürücüsü tüm Spigot/Paper/Purpur sunucularında hazır gelir.
 */
public final class SQLiteDatabase extends Database {

    private final File file;
    private final ReentrantLock lock = new ReentrantLock(true);
    private Connection connection;
    private boolean closed;

    public SQLiteDatabase(ItemLog plugin, String fileName) {
        super(plugin);
        this.file = new File(plugin.getDataFolder(),
                fileName == null || fileName.trim().isEmpty() ? "itemlog.db" : fileName.trim());
    }

    @Override
    public void connect() throws Exception {
        Class.forName("org.sqlite.JDBC");
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IllegalStateException("Klasör oluşturulamadı: " + parent);
        }
        initSchema();
        plugin.getLogger().info("SQLite bağlandı: " + file.getName());
    }

    private void open() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA temp_store=MEMORY");
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            if (connection != null && !connection.isClosed()) connection.close();
        } catch (SQLException ex) {
            plugin.getLogger().warning("SQLite kapatılırken hata: " + ex.getMessage());
        } finally {
            connection = null;
            lock.unlock();
        }
    }

    @Override
    public String getTypeName() {
        return "SQLite";
    }

    @Override
    protected boolean isMySQL() {
        return false;
    }

    @Override
    protected <T> T withConnection(SqlFunction<T> fn) throws SQLException {
        lock.lock();
        try {
            // Kapanıştan sonra gelen bir GUI sorgusu dosyayı yeniden açmamalı.
            if (closed) throw new SQLException("Veritabanı kapalı.");
            if (connection == null || connection.isClosed()) open();
            return fn.apply(connection);
        } finally {
            lock.unlock();
        }
    }

    @Override
    protected void createIndex(Connection c, String name, String columns) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE INDEX IF NOT EXISTS " + name + " ON " + TABLE + "(" + columns + ")");
        }
    }

    @Override
    protected void dropIndex(Connection c, String name) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.executeUpdate("DROP INDEX IF EXISTS " + name);
        }
    }
}
