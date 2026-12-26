package com.jestron.itemlog.service;

import com.jestron.itemlog.ItemLog;
import com.jestron.itemlog.config.Settings;
import com.jestron.itemlog.database.Database;
import com.jestron.itemlog.database.Database.WriteOp;
import com.jestron.itemlog.model.LogEntry;
import com.jestron.itemlog.util.ItemSerializer;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/**
 * Tüm yazma işlemleri TEK bir arka plan thread'inde sırayla yürür.
 *  • Ana thread hiç beklemez.
 *  • Atma kaydı her zaman alma kaydından önce yazılır → zincir kopmaz.
 *  • O an kuyrukta ne varsa tek transaction'da yazılır → yoğun anda disk/ağ yükü düşer.
 *  • Veritabanı geçici olarak erişilemezse kayıtlar bellekte bekler, bağlantı gelince yazılır.
 *  • Kapanışta kuyruktaki kayıtlar yazılır.
 */
public final class LogService {

    private static final int  QUEUE_LIMIT      = 50_000;
    private static final int  BATCH_LIMIT      = 256;
    private static final int  PURGE_CHUNK      = 2_000;
    private static final long SHUTDOWN_WAIT_MS = 15_000L;

    private static final WriteOp STOP = batch -> { };

    /** Oyuncu + konumun ana thread'de alınmış kopyası. */
    public static final class Actor {
        final String uuid;
        final String name;

        public Actor(Player p) {
            this.uuid = p.getUniqueId().toString();
            this.name = p.getName();
        }
    }

    private final ItemLog plugin;
    private final Database db;
    private final LinkedBlockingQueue<WriteOp> queue = new LinkedBlockingQueue<>();
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final Thread writer;

    private volatile long stopDeadline = Long.MAX_VALUE;
    private volatile boolean accepting = true;
    private volatile boolean purging;
    private long droppedOps;
    private long lastDropWarning;

    public LogService(ItemLog plugin, Database db) {
        this.plugin = plugin;
        this.db = db;
        this.writer = new Thread(this::writeLoop, "ItemLog-Writer");
        this.writer.setDaemon(true);
        this.writer.start();
    }

    private void submit(WriteOp op) {
        if (!accepting) return;
        if (queue.size() >= QUEUE_LIMIT) {
            overflow();
            return;
        }
        queue.add(op);
    }

    private synchronized void overflow() {
        droppedOps++;
        long now = System.currentTimeMillis();
        if (now - lastDropWarning < 60_000L) return;
        lastDropWarning = now;
        plugin.getLogger().severe("Yazma kuyruğu dolu (" + QUEUE_LIMIT + "), veritabanı erişilemiyor olabilir. Şimdiye dek "
                + droppedOps + " kayıt atlandı!");
    }

    // ── Yazma döngüsü ──────────────────────────────────────────────────────

    private void writeLoop() {
        List<WriteOp> batch = new ArrayList<>(BATCH_LIMIT);
        boolean running = true;
        while (running) {
            batch.clear();
            try {
                batch.add(queue.take());
            } catch (InterruptedException e) {
                return;
            }
            queue.drainTo(batch, BATCH_LIMIT - 1);
            if (batch.get(batch.size() - 1) == STOP) {   // STOP'tan sonra kuyruğa iş alınmaz
                batch.remove(batch.size() - 1);
                running = false;
            }
            if (!batch.isEmpty()) {
                try {
                    write(batch);
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.SEVERE, "Log yazılırken beklenmeyen hata", t);
                }
            }
        }
    }

    private void write(List<WriteOp> batch) {
        for (int attempt = 1; ; attempt++) {
            try {
                db.runBatch(batch);
                if (attempt > 1) plugin.getLogger().info("Veritabanı bağlantısı geri geldi, bekleyen loglar yazılıyor.");
                return;
            } catch (SQLException ex) {
                if (!Database.isRetryable(ex)) {
                    isolate(batch, ex);
                    return;
                }
                if (attempt == 1) {
                    plugin.getLogger().warning("Veritabanına yazılamadı, tekrar denenecek (loglar bellekte bekliyor): "
                            + ex.getMessage());
                }
                if (!backoff(attempt)) {
                    plugin.getLogger().severe("Sunucu kapanıyor ve veritabanı erişilemiyor: "
                            + batch.size() + " kayıt yazılamadı.");
                    return;
                }
            } catch (RuntimeException ex) {
                isolate(batch, ex);
                return;
            }
        }
    }

    /** Gruptaki tek bozuk kayıt diğerlerini engellemesin: her biri ayrı ayrı denenir. */
    private void isolate(List<WriteOp> batch, Exception cause) {
        if (batch.size() == 1) {
            plugin.getLogger().log(Level.WARNING, "Kayıt yazılamadı", cause);
            return;
        }
        for (WriteOp op : new ArrayList<>(batch)) write(Collections.singletonList(op));
    }

    /** @return false: kapanış süresi doldu, vazgeç */
    private boolean backoff(int attempt) {
        try {
            if (stopSignal.getCount() > 0) {
                stopSignal.await(Math.min(30_000L, 1000L << Math.min(attempt - 1, 5)), TimeUnit.MILLISECONDS);
            } else {
                Thread.sleep(500L);
            }
        } catch (InterruptedException e) {
            return false;
        }
        return System.currentTimeMillis() < stopDeadline;
    }

    // ── Olaylar (ana thread'den çağrılır) ──────────────────────────────────

    /** DROP veya DEATH_DROP. Çağıran filtre + bölge kontrolünü yapmış, stack'i kopyalamış olmalıdır. */
    public void logDrop(String type, Actor who, UUID entity, ItemStack stack, Location loc) {
        final LogEntry e = entry(type, who, entity, stack, loc);
        submit(tx -> {
            serialize(e, stack);
            tx.insert(e);
        });
        plugin.getNameCache().add(who.name);
    }

    /**
     * Yerden alma. Bekleyen atma kayıtları varsa bölge filtresine bakılmaksızın
     * zincir tamamlanır; atanı bilinmeyen miktar sadece ayar ve bölge izin verirse loglanır.
     *
     * @param stack     gerçekten alınan miktar
     * @param remaining yerde kalan miktar
     */
    public void logPickup(Actor who, UUID entity, ItemStack stack, int remaining, Location loc) {
        final Settings s = plugin.getConfigManager().get();
        final boolean logUnlinked = s.isLogUnlinkedPickups() && s.isInZone(loc);
        final LogEntry template = entry(LogEntry.PICKUP, who, entity, stack, loc);
        final int taken = stack.getAmount();

        submit(tx -> {
            List<LogEntry> drops = tx.findPendingDrops(template.getEntityUUID());
            if (drops.isEmpty() && !logUnlinked) return;
            serialize(template, stack);

            // Birleşmiş yığında birden çok atan olabilir: alınan miktarı eskiden yeniye paylaştır,
            // her atan için bir alış kaydı oluştur.
            int left = taken;
            Map<String, LogEntry> pickups = new LinkedHashMap<>();
            Map<String, List<Integer>> links = new LinkedHashMap<>();
            for (LogEntry drop : drops) {
                int part = Math.min(left, drop.getItemAmount());
                if (part <= 0 && remaining > 0) break;      // kalanı hâlâ yerde
                if (part < drop.getItemAmount() && remaining > 0) {
                    tx.splitDrop(drop.getId(), part, drop.getItemAmount() - part);
                }
                left -= part;

                String key = drop.getEventType() + drop.getPlayerUUID();
                LogEntry pickup = pickups.get(key);
                if (pickup == null) {
                    pickup = template.copy();
                    pickup.setEventType(LogEntry.DEATH_DROP.equals(drop.getEventType())
                            ? LogEntry.DEATH_PICKUP : LogEntry.PICKUP);
                    pickup.setItemAmount(0);
                    pickup.setRelatedUUID(drop.getPlayerUUID());
                    pickup.setRelatedName(drop.getPlayerName());
                    pickup.setLinkedId(drop.getId());
                    pickups.put(key, pickup);
                    links.put(key, new ArrayList<>());
                }
                pickup.setItemAmount(pickup.getItemAmount() + part);
                links.get(key).add(drop.getId());
            }

            for (Map.Entry<String, LogEntry> en : pickups.entrySet()) {
                LogEntry pickup = en.getValue();
                if (pickup.getItemAmount() <= 0) pickup.setItemAmount(1);
                int id = tx.insert(pickup);
                for (int dropId : links.get(en.getKey())) {
                    tx.linkDrop(dropId, id, pickup.getPlayerUUID(), pickup.getPlayerName());
                }
            }

            if (left > 0 && logUnlinked) {
                LogEntry rest = template.copy();
                rest.setItemAmount(left);
                tx.insert(rest);
            }
        });
        plugin.getNameCache().add(who.name);
    }

    /** İki yer itemi birleştiğinde bekleyen kayıtları hedefe taşır. */
    public void reassignEntity(UUID from, UUID to) {
        final String f = from.toString();
        final String t = to.toString();
        submit(tx -> tx.reassignEntity(f, t));
    }

    /** Eski kayıtları küçük parçalar halinde siler; araya normal loglar girebilir. */
    public void purgeOld() {
        int days = plugin.getConfigManager().get().getRetentionDays();
        if (days <= 0 || purging) return;
        purging = true;
        purgeStep(System.currentTimeMillis() - days * 86_400_000L, days, 0);
    }

    private void purgeStep(final long cutoff, final int days, final int removedBefore) {
        if (!accepting) return;
        queue.add(tx -> {
            int n;
            try {
                n = tx.purgeChunk(cutoff, PURGE_CHUNK);
            } catch (SQLException ex) {
                if (!Database.isRetryable(ex)) purging = false;
                throw ex;
            }
            int total = removedBefore + n;
            if (n >= PURGE_CHUNK && accepting) {
                purgeStep(cutoff, days, total);
                return;
            }
            purging = false;
            if (total > 0) plugin.getLogger().info(days + " günden eski " + total + " kayıt silindi.");
        });
    }

    /** Kuyruktaki tüm yazmaları bitirir; en fazla 15 sn bekler. */
    public void shutdown() {
        accepting = false;
        stopDeadline = System.currentTimeMillis() + SHUTDOWN_WAIT_MS;
        queue.add(STOP);
        stopSignal.countDown();
        try {
            writer.join(SHUTDOWN_WAIT_MS + 2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (writer.isAlive()) {
            plugin.getLogger().severe("Yaklaşık " + queue.size() + " kayıt zamanında yazılamadı.");
        }
    }

    // ── Yardımcı ───────────────────────────────────────────────────────────

    /** Base64 dönüşümü yazma thread'inde ve sadece bir kez yapılır. */
    private void serialize(LogEntry e, ItemStack stack) {
        if (e.getItemSerialized() != null) return;
        String data = ItemSerializer.serialize(stack);
        if (data == null) {
            plugin.getLogger().warning("Item verisi kaydedilemedi: " + e.getItemMaterial() + " (log yine de yazılıyor)");
        }
        e.setItemSerialized(data);
    }

    private static LogEntry entry(String type, Actor who, UUID entity, ItemStack stack, Location loc) {
        LogEntry e = new LogEntry();
        e.setEventType(type);
        e.setPlayerUUID(who.uuid);
        e.setPlayerName(who.name);
        e.setItemMaterial(stack.getType().name());
        e.setItemAmount(stack.getAmount());
        e.setEntityUUID(entity == null ? null : entity.toString());
        e.setWorld(loc.getWorld().getName());
        e.setLocX(loc.getX());
        e.setLocY(loc.getY());
        e.setLocZ(loc.getZ());
        e.setTimestamp(System.currentTimeMillis());
        return e;
    }
}
