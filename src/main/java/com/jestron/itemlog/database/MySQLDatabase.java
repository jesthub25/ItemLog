package com.jestron.itemlog.database;

import com.jestron.itemlog.ItemLog;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * MySQL / MariaDB: hafif bağlantı havuzu (Semaphore + boşta bekleyen bağlantılar).
 * Bir süre boşta kalmış bağlantı kullanılmadan önce doğrulanır, kopmuşsa yenilenir.
 *
 * Sürücü sunucudan gelir: yeni sürümlerde com.mysql.cj.jdbc.Driver,
 * eski (1.16.x) sürümlerde com.mysql.jdbc.Driver.
 */
public final class MySQLDatabase extends Database {

    /** Bu süreden az boşta kalan bağlantı tekrar ping atılmadan kullanılır. */
    private static final long VALIDATE_AFTER_MS = 20_000L;

    private static final class Pooled {
        final Connection connection;
        long lastUsed = System.currentTimeMillis();

        Pooled(Connection connection) {
            this.connection = connection;
        }
    }

    private final String url;
    private final String socketTimeout;
    private final String username;
    private final String password;
    private final int poolSize;
    private final long timeoutMs;
    private final String display;

    private final ConcurrentLinkedDeque<Pooled> idle = new ConcurrentLinkedDeque<>();
    private final Semaphore permits;
    private volatile boolean ready;
    private volatile boolean closed;

    public MySQLDatabase(ItemLog plugin, String host, int port, String database,
                         String username, String password, int poolSize, int timeoutMs, String properties) {
        super(plugin);
        String props = properties == null ? "" : properties.trim();
        while (props.startsWith("?") || props.startsWith("&")) props = props.substring(1);
        this.poolSize = Math.max(2, Math.min(poolSize, 32));   // 1'i yazmaya, en az 1'i GUI'ye
        this.timeoutMs = Math.max(1000, timeoutMs);
        if (!props.contains("connectTimeout=")) {
            props += (props.isEmpty() ? "" : "&") + "connectTimeout=" + this.timeoutMs;
        }
        // Ağ sessizce koparsa sorgu sonsuza dek beklemesin.
        this.socketTimeout = props.contains("socketTimeout=") ? "" : "&socketTimeout=60000";
        this.url = "jdbc:mysql://" + host + ":" + port + "/" + database + "?" + props;
        this.username = username;
        this.password = password == null ? "" : password;
        this.permits = new Semaphore(this.poolSize, true);
        this.display = host + ":" + port + "/" + database;
    }

    @Override
    public void connect() throws Exception {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            Class.forName("com.mysql.jdbc.Driver");
        }
        initSchema();
        // Şema bağlantısı zaman aşımı olmadan açıldı (büyük tabloda index kurmak uzun sürebilir); yenile.
        closeIdle();
        ready = true;
        plugin.getLogger().info("MySQL bağlandı: " + display + " (havuz=" + poolSize + ")");
    }

    private Pooled open() throws SQLException {
        return new Pooled(DriverManager.getConnection(ready ? url + socketTimeout : url, username, password));
    }

    @Override
    public void close() {
        closed = true;
        closeIdle();
    }

    private void closeIdle() {
        Pooled p;
        while ((p = idle.poll()) != null) quietClose(p);
    }

    @Override
    public String getTypeName() {
        return "MySQL";
    }

    @Override
    protected boolean isMySQL() {
        return true;
    }

    @Override
    protected <T> T withConnection(SqlFunction<T> fn) throws SQLException {
        if (closed) throw new SQLException("Veritabanı kapalı.");
        try {
            if (!permits.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new SQLTransientConnectionException("MySQL havuzu zaman aşımı (" + timeoutMs + " ms).");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("Bağlantı beklerken kesildi.", e);
        }

        Pooled p = null;
        boolean healthy = false;
        try {
            p = idle.pollFirst();   // en son kullanılan önce: fazla bağlantılar kendiliğinden boşa düşer
            if (p != null && System.currentTimeMillis() - p.lastUsed > VALIDATE_AFTER_MS && !isUsable(p)) {
                quietClose(p);
                p = null;
            }
            if (p == null) p = open();
            T result = fn.apply(p.connection);
            healthy = true;
            return result;
        } finally {
            if (p != null) {
                if (closed || !healthy && !isUsable(p)) {
                    quietClose(p);
                } else {
                    p.lastUsed = System.currentTimeMillis();
                    idle.offerFirst(p);
                }
            }
            permits.release();
        }
    }

    private static boolean isUsable(Pooled p) {
        try {
            return !p.connection.isClosed() && p.connection.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void quietClose(Pooled p) {
        try {
            p.connection.close();
        } catch (SQLException ignored) {
        }
    }

    // MySQL 5.7 "CREATE INDEX IF NOT EXISTS" / "DROP INDEX IF EXISTS" desteklemez.
    private static boolean indexExists(Connection c, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM information_schema.STATISTICS"
                + " WHERE table_schema=DATABASE() AND table_name=? AND index_name=?")) {
            ps.setString(1, TABLE);
            ps.setString(2, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    @Override
    protected void createIndex(Connection c, String name, String columns) throws SQLException {
        if (indexExists(c, name)) return;
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE INDEX " + name + " ON " + TABLE + "(" + columns + ")");
        }
    }

    @Override
    protected void dropIndex(Connection c, String name) throws SQLException {
        if (!indexExists(c, name)) return;
        try (Statement st = c.createStatement()) {
            st.executeUpdate("DROP INDEX " + name + " ON " + TABLE);
        }
    }
}
