package com.jestron.itemlog.database;

import com.jestron.itemlog.ItemLog;
import com.jestron.itemlog.model.LogEntry;
import org.bukkit.configuration.ConfigurationSection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SQLite ve MySQL için ortak SQL katmanı.
 *
 * Her işlem {@link #withConnection} üzerinden yürür; alt sınıf bağlantının
 * nasıl alınıp bırakılacağına (SQLite: kilit + tek bağlantı, MySQL: havuz)
 * karar verir. Yazmalar {@link #runBatch} ile tek transaction içinde yapılır.
 *
 * Tüm public metodlar thread-safe'dir ve ana thread'den ÇAĞRILMAMALIDIR
 * (açılıştaki connect hariç).
 */
public abstract class Database {

    protected static final String TABLE = "item_logs";

    /** Liste ekranı ve zincir eşleştirme için: büyük item verisi (item_serialized) okunmaz. */
    private static final String LIGHT_COLUMNS =
            "t.id,t.event_type,t.player_uuid,t.player_name,t.related_uuid,t.related_name,t.item_material,"
            + "t.item_amount,t.world,t.loc_x,t.loc_y,t.loc_z,t.timestamp,t.entity_uuid,t.linked_id";

    private static final String DROP_TYPES = "('DROP','DEATH_DROP')";

    @FunctionalInterface
    protected interface SqlFunction<T> {
        T apply(Connection c) throws SQLException;
    }

    /** Yazma kuyruğundaki tek iş. Bağlantı koparsa tekrar çalıştırılabilir; bu yüzden yan etkisiz olmalıdır. */
    @FunctionalInterface
    public interface WriteOp {
        void run(WriteBatch batch) throws SQLException;
    }

    protected final ItemLog plugin;

    protected Database(ItemLog plugin) {
        this.plugin = plugin;
    }

    // ── Fabrika ────────────────────────────────────────────────────────────

    public static Database create(ItemLog plugin, ConfigurationSection c) {
        String type = c.getString("database.type", "sqlite").trim().toLowerCase(Locale.ROOT);
        if (type.equals("mysql") || type.equals("mariadb")) {
            return new MySQLDatabase(plugin,
                    c.getString("database.mysql.host", "127.0.0.1"),
                    c.getInt("database.mysql.port", 3306),
                    c.getString("database.mysql.database", "itemlog"),
                    c.getString("database.mysql.username", "root"),
                    c.getString("database.mysql.password", ""),
                    c.getInt("database.mysql.pool-size", 5),
                    c.getInt("database.mysql.connection-timeout", 5000),
                    c.getString("database.mysql.properties",
                            "useSSL=false&useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&allowPublicKeyRetrieval=true"));
        }
        if (!type.equals("sqlite")) {
            plugin.getLogger().warning("Bilinmeyen database.type '" + type + "', SQLite kullanılıyor.");
        }
        return new SQLiteDatabase(plugin, c.getString("database.sqlite.file", "itemlog.db"));
    }

    // ── Alt sınıf sözleşmesi ───────────────────────────────────────────────

    public abstract void connect() throws Exception;

    public abstract void close();

    public abstract String getTypeName();

    protected abstract boolean isMySQL();

    protected abstract <T> T withConnection(SqlFunction<T> fn) throws SQLException;

    protected abstract void createIndex(Connection c, String name, String columns) throws SQLException;

    protected abstract void dropIndex(Connection c, String name) throws SQLException;

    // ── Şema ───────────────────────────────────────────────────────────────

    protected final void initSchema() throws SQLException {
        final boolean my = isMySQL();
        final String ddl = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + (my ? "id INT NOT NULL AUTO_INCREMENT PRIMARY KEY," : "id INTEGER PRIMARY KEY AUTOINCREMENT,")
                + "event_type VARCHAR(20) NOT NULL,"
                + "player_uuid VARCHAR(36) NOT NULL,"
                + "player_name VARCHAR(64) NOT NULL,"
                + "related_uuid VARCHAR(36),"
                + "related_name VARCHAR(64),"
                + "item_material VARCHAR(64) NOT NULL,"
                + "item_amount INT NOT NULL,"
                + "item_serialized " + (my ? "MEDIUMTEXT" : "TEXT") + ","
                + "world VARCHAR(64) NOT NULL,"
                + "loc_x DOUBLE NOT NULL,"
                + "loc_y DOUBLE NOT NULL,"
                + "loc_z DOUBLE NOT NULL,"
                + "timestamp BIGINT NOT NULL,"
                + "entity_uuid VARCHAR(36),"
                + "linked_id INT DEFAULT -1"
                + ")" + (my ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4" : "");

        withConnection(c -> {
            try (Statement st = c.createStatement()) {
                st.executeUpdate(ddl);
            }
            createIndex(c, "idx_il_player_ts",  "player_uuid, timestamp");
            createIndex(c, "idx_il_related_ts", "related_uuid, timestamp");
            createIndex(c, "idx_il_entity",     "entity_uuid");
            createIndex(c, "idx_il_ts",         "timestamp");
            createIndex(c, "idx_il_pname",      "player_name" + nocase());
            createIndex(c, "idx_il_rname",      "related_name" + nocase());
            // 1.0'dan kalan, yukarıdakilerin yerini aldığı indexler: her yazmayı boşuna yavaşlatır.
            dropIndex(c, "idx_il_player");
            dropIndex(c, "idx_il_related");
            dropIndex(c, "idx_il_type");
            return null;
        });
    }

    private String nocase() {
        return isMySQL() ? "" : " COLLATE NOCASE";   // MySQL varsayılanı zaten harf duyarsız
    }

    // ── Yazma ──────────────────────────────────────────────────────────────

    /** Tüm işleri tek transaction'da yazar: ya hepsi yazılır ya hiçbiri. */
    public void runBatch(final List<WriteOp> ops) throws SQLException {
        withConnection(c -> {
            c.setAutoCommit(false);
            try (WriteBatch batch = new WriteBatch(c, isMySQL())) {
                for (WriteOp op : ops) op.run(batch);
                c.commit();
            } catch (SQLException | RuntimeException ex) {
                try {
                    c.rollback();
                } catch (SQLException ignored) {
                }
                throw ex;
            } finally {
                try {
                    c.setAutoCommit(true);
                } catch (SQLException ignored) {
                }
            }
            return null;
        });
    }

    /** Geçici sorun mu (bağlantı koptu, kilitli, deadlock)? Öyleyse aynı iş tekrar denenmeli. */
    public static boolean isRetryable(SQLException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLTransientException || t instanceof SQLRecoverableException
                    || t instanceof SQLNonTransientConnectionException) return true;
            if (t instanceof SQLException) {
                String state = ((SQLException) t).getSQLState();
                if (state != null && (state.startsWith("08") || state.equals("40001"))) return true;
            }
            String m = t.getMessage();
            if (m != null && (m.contains("SQLITE_BUSY") || m.contains("SQLITE_LOCKED"))) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    // ── Okuma ──────────────────────────────────────────────────────────────

    /** Tam kayıt (item verisi dahil) veya null. */
    public LogEntry getById(final int id) throws SQLException {
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT " + LIGHT_COLUMNS + ",t.item_serialized FROM "
                    + TABLE + " t WHERE t.id=?")) {
                ps.setInt(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    LogEntry e = map(rs);
                    e.setItemSerialized(rs.getString("item_serialized"));
                    return e;
                }
            }
        });
    }

    /** Oyuncunun atan/alan/ölen olarak geçtiği kayıtlar, yeniden eskiye. */
    public List<LogEntry> getPlayerLogs(String uuid, List<String> types, int limit, int offset) throws SQLException {
        String filter = typeFilter(types);
        List<Object> p = new ArrayList<>();
        p.add(uuid);
        p.addAll(types);
        p.add(limit + offset);
        p.add(uuid);
        p.add(uuid);
        p.addAll(types);
        p.add(limit + offset);
        return queryPage("player_uuid=?" + filter, "related_uuid=? AND player_uuid<>?" + filter, p, limit, offset);
    }

    public int countPlayerLogs(String uuid, List<String> types) throws SQLException {
        String filter = typeFilter(types);
        List<Object> p = new ArrayList<>();
        p.add(uuid);
        p.addAll(types);
        p.add(uuid);
        p.add(uuid);
        p.addAll(types);
        return queryCount("player_uuid=?" + filter, "related_uuid=? AND player_uuid<>?" + filter, p);
    }

    /** a → b ve b → a yönündeki tamamlanmış transferler. */
    public List<LogEntry> getTradeLogs(String a, String b, int limit, int offset) throws SQLException {
        String where = "player_uuid=? AND related_uuid=? AND event_type IN " + DROP_TYPES;
        List<Object> p = new ArrayList<>();
        p.add(a);
        p.add(b);
        p.add(limit + offset);
        p.add(b);
        p.add(a);
        p.add(limit + offset);
        return queryPage(where, where, p, limit, offset);
    }

    public int countTradeLogs(String a, String b) throws SQLException {
        String where = "player_uuid=? AND related_uuid=? AND event_type IN " + DROP_TYPES;
        List<Object> p = new ArrayList<>();
        p.add(a);
        p.add(b);
        p.add(b);
        p.add(a);
        return queryCount(where, where, p);
    }

    /**
     * İsimden UUID bulur (büyük/küçük harf duyarsız, en son kayıt).
     * Mojang'a istek atmaz; offline/cracked sunucularda da doğru UUID'yi verir.
     *
     * @return {uuid, gerçekİsim} veya null
     */
    public String[] findPlayer(final String name) throws SQLException {
        return withConnection(c -> {
            String[] r = findIn(c, "SELECT player_uuid, player_name FROM " + TABLE
                    + " WHERE player_name=?" + nocase() + " ORDER BY id DESC LIMIT 1", name);
            if (r != null) return r;
            return findIn(c, "SELECT related_uuid, related_name FROM " + TABLE
                    + " WHERE related_name=?" + nocase() + " AND related_uuid IS NOT NULL ORDER BY id DESC LIMIT 1", name);
        });
    }

    private static String[] findIn(Connection c, String sql, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getString(1) != null) return new String[]{rs.getString(1), rs.getString(2)};
            }
        }
        return null;
    }

    /**
     * Alfabetik olarak verilen isimden sonra gelen ilk oyuncu adı.
     * İsimler index üzerinde tek tek atlanarak gezilir; milyonlarca satırlık tabloda
     * bile tam tarama yapılmaz ve veritabanı uzun süre kilitlenmez.
     */
    public String nextPlayerName(final String after) throws SQLException {
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT player_name FROM " + TABLE
                    + " WHERE player_name > ?" + nocase() + " ORDER BY player_name" + nocase() + " LIMIT 1")) {
                ps.setString(1, after);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    // ── Yardımcılar ────────────────────────────────────────────────────────

    /**
     * İki koşulun birleşimini sayfalar. Önce yalnız id + zaman index'ten okunur,
     * satırın geri kalanı sadece gösterilecek kayıtlar için çekilir.
     */
    private List<LogEntry> queryPage(String whereA, String whereB, final List<Object> params,
                                     int limit, int offset) throws SQLException {
        String part = "SELECT id, timestamp AS ts FROM " + TABLE + " WHERE %s ORDER BY timestamp DESC, id DESC LIMIT ?";
        final String sql = "SELECT " + LIGHT_COLUMNS + " FROM (SELECT u.id FROM ("
                + "SELECT * FROM (" + String.format(part, whereA) + ") a UNION ALL "
                + "SELECT * FROM (" + String.format(part, whereB) + ") b"
                + ") u ORDER BY u.ts DESC, u.id DESC LIMIT ? OFFSET ?) p JOIN " + TABLE + " t ON t.id=p.id"
                + " ORDER BY t.timestamp DESC, t.id DESC";
        params.add(limit);
        params.add(offset);
        return withConnection(c -> {
            List<LogEntry> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(map(rs));
                }
            }
            return out;
        });
    }

    private int queryCount(String whereA, String whereB, final List<Object> params) throws SQLException {
        final String sql = "SELECT (SELECT COUNT(*) FROM " + TABLE + " WHERE " + whereA + ") + "
                + "(SELECT COUNT(*) FROM " + TABLE + " WHERE " + whereB + ")";
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bind(ps, params);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        });
    }

    private static String typeFilter(List<String> types) {
        if (types.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(" AND event_type IN (");
        for (int i = 0; i < types.size(); i++) sb.append(i == 0 ? "?" : ",?");
        return sb.append(')').toString();
    }

    private static void bind(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object p = params.get(i);
            if (p instanceof Integer) ps.setInt(i + 1, (Integer) p);
            else ps.setString(i + 1, (String) p);
        }
    }

    private static LogEntry map(ResultSet rs) throws SQLException {
        LogEntry e = new LogEntry();
        e.setId(rs.getInt("id"));
        e.setEventType(rs.getString("event_type"));
        e.setPlayerUUID(rs.getString("player_uuid"));
        e.setPlayerName(rs.getString("player_name"));
        e.setRelatedUUID(rs.getString("related_uuid"));
        e.setRelatedName(rs.getString("related_name"));
        e.setItemMaterial(rs.getString("item_material"));
        e.setItemAmount(rs.getInt("item_amount"));
        e.setWorld(rs.getString("world"));
        e.setLocX(rs.getDouble("loc_x"));
        e.setLocY(rs.getDouble("loc_y"));
        e.setLocZ(rs.getDouble("loc_z"));
        e.setTimestamp(rs.getLong("timestamp"));
        e.setEntityUUID(rs.getString("entity_uuid"));
        e.setLinkedId(rs.getInt("linked_id"));
        return e;
    }

    // ── Yazma işlemleri ────────────────────────────────────────────────────

    /** Tek transaction içindeki yazma işlemleri. INSERT ifadesi grup boyunca yeniden kullanılır. */
    public static final class WriteBatch implements AutoCloseable {

        private static final String INSERT_COLUMNS =
                "event_type,player_uuid,player_name,related_uuid,related_name,item_material,item_amount,"
                + "item_serialized,world,loc_x,loc_y,loc_z,timestamp,entity_uuid,linked_id";

        private final Connection c;
        private final boolean mysql;
        private PreparedStatement insert;

        WriteBatch(Connection c, boolean mysql) {
            this.c = c;
            this.mysql = mysql;
        }

        /** @return üretilen id */
        public int insert(LogEntry e) throws SQLException {
            if (insert == null) {
                String sql = "INSERT INTO " + TABLE + " (" + INSERT_COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
                insert = mysql ? c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS) : c.prepareStatement(sql);
            }
            insert.setString(1, e.getEventType());
            insert.setString(2, e.getPlayerUUID());
            insert.setString(3, e.getPlayerName());
            insert.setString(4, e.getRelatedUUID());
            insert.setString(5, e.getRelatedName());
            insert.setString(6, e.getItemMaterial());
            insert.setInt(7, e.getItemAmount());
            insert.setString(8, e.getItemSerialized());
            insert.setString(9, e.getWorld());
            insert.setDouble(10, e.getLocX());
            insert.setDouble(11, e.getLocY());
            insert.setDouble(12, e.getLocZ());
            insert.setLong(13, e.getTimestamp());
            insert.setString(14, e.getEntityUUID());
            insert.setInt(15, e.getLinkedId());
            insert.executeUpdate();

            if (mysql) {
                try (ResultSet rs = insert.getGeneratedKeys()) {
                    if (rs.next()) return rs.getInt(1);
                }
                throw new SQLException("Üretilen kayıt id'si okunamadı.");
            }
            // getGeneratedKeys sqlite-jdbc sürümleri arasında farklı davranır; bu her sürümde aynıdır.
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
                rs.next();
                return rs.getInt(1);
            }
        }

        /** Bu yer itemi için henüz kimsenin almadığı DROP / DEATH_DROP kayıtları (eskiden yeniye). */
        public List<LogEntry> findPendingDrops(String entityUUID) throws SQLException {
            List<LogEntry> out = new ArrayList<>();
            if (entityUUID == null) return out;
            try (PreparedStatement ps = c.prepareStatement("SELECT " + LIGHT_COLUMNS + " FROM " + TABLE
                    + " t WHERE t.entity_uuid=? AND t.related_uuid IS NULL AND t.event_type IN " + DROP_TYPES
                    + " ORDER BY t.id ASC LIMIT 128")) {
                ps.setString(1, entityUUID);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(map(rs));
                }
            }
            return out;
        }

        /** Bir atma kaydını alan kişiyle ve alış kaydıyla ilişkilendirir. */
        public void linkDrop(int dropId, int pickupId, String pickerUUID, String pickerName) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE
                    + " SET linked_id=?, related_uuid=?, related_name=? WHERE id=?")) {
                ps.setInt(1, pickupId);
                ps.setString(2, pickerUUID);
                ps.setString(3, pickerName);
                ps.setInt(4, dropId);
                ps.executeUpdate();
            }
        }

        /**
         * Yığının sadece bir kısmı alındığında atma kaydını ikiye böler:
         * mevcut kayıt alınan miktarı, yeni kayıt hâlâ yerde duran kalanı gösterir.
         */
        public void splitDrop(int dropId, int takenAmount, int restAmount) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + " (" + INSERT_COLUMNS + ")"
                    + " SELECT " + INSERT_COLUMNS.replace("item_amount", "?") + " FROM " + TABLE + " WHERE id=?")) {
                ps.setInt(1, restAmount);
                ps.setInt(2, dropId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE + " SET item_amount=? WHERE id=?")) {
                ps.setInt(1, takenAmount);
                ps.setInt(2, dropId);
                ps.executeUpdate();
            }
        }

        /** Item birleşmesinde bekleyen düşüş kayıtlarını hedef yer itemine taşır. */
        public void reassignEntity(String oldEntity, String newEntity) throws SQLException {
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE + " SET entity_uuid=? WHERE entity_uuid=?"
                    + " AND related_uuid IS NULL AND event_type IN " + DROP_TYPES)) {
                ps.setString(1, newEntity);
                ps.setString(2, oldEntity);
                ps.executeUpdate();
            }
        }

        /** Eski kayıtları parça parça siler ki uzun kilit oluşmasın. @return silinen satır sayısı */
        public int purgeChunk(long before, int max) throws SQLException {
            String sql = mysql
                    ? "DELETE FROM " + TABLE + " WHERE timestamp < ? ORDER BY timestamp LIMIT " + max
                    : "DELETE FROM " + TABLE + " WHERE id IN (SELECT id FROM " + TABLE + " WHERE timestamp < ? LIMIT " + max + ")";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, before);
                return ps.executeUpdate();
            }
        }

        @Override
        public void close() {
            if (insert == null) return;
            try {
                insert.close();
            } catch (SQLException ignored) {
            }
        }
    }
}
