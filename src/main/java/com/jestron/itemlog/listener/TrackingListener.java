package com.jestron.itemlog.listener;

import com.jestron.itemlog.ItemLog;
import com.jestron.itemlog.config.Settings;
import com.jestron.itemlog.model.LogEntry;
import com.jestron.itemlog.service.LogService;
import com.jestron.itemlog.service.LogService.Actor;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Atma / alma / ölüm olaylarını yakalar.
 * Tüm filtreler ana thread'de, ucuz kontrollerle yapılır; sadece takip edilen
 * itemler için kopya alınıp yazma kuyruğuna gönderilir.
 */
public final class TrackingListener implements Listener {

    private static final double DEATH_DROP_RANGE_SQ = 6.0D * 6.0D;

    /** Ölen oyuncunun henüz yere düşmemiş takipli itemleri (aynı tick içinde boşalır). */
    private static final class PendingDeath {
        final Actor who;
        final Location loc;
        final List<ItemStack> stacks;
        final boolean keepInventory;

        PendingDeath(Actor who, Location loc, List<ItemStack> stacks, boolean keepInventory) {
            this.who = who;
            this.loc = loc;
            this.stacks = stacks;
            this.keepInventory = keepInventory;
        }
    }

    /** Atılmış ama henüz doğrulanmamış item (bkz. onDrop). */
    private static final class PendingDrop {
        final Actor who;
        final Item entity;
        final ItemStack stack;
        final Location loc;

        PendingDrop(Actor who, Item entity, ItemStack stack, Location loc) {
            this.who = who;
            this.entity = entity;
            this.stack = stack;
            this.loc = loc;
        }
    }

    /** Sunucunun "asla alınamaz" işareti. */
    private static final int NEVER_PICKUP_DELAY = 32767;

    private final ItemLog plugin;
    private final LogService logs;
    /** Atma kaydı olan yer itemlerini işaretler; kaydı olmayan (mob, çiftlik) birleşmelerde veritabanına gidilmez. */
    private final NamespacedKey loggedKey;
    private final List<PendingDeath> deaths = new ArrayList<>();
    private final List<PendingDrop> drops = new ArrayList<>();

    public TrackingListener(ItemLog plugin, LogService logs) {
        this.plugin = plugin;
        this.logs = logs;
        this.loggedKey = new NamespacedKey(plugin, "logged");
    }

    private void mark(Item item) {
        item.getPersistentDataContainer().set(loggedKey, PersistentDataType.BYTE, (byte) 1);
    }

    // ── Atma ───────────────────────────────────────────────────────────────

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        Settings s = plugin.getConfigManager().get();
        if (!s.isLogDrops()) return;

        Item entity = event.getItemDrop();
        ItemStack stack = entity.getItemStack();
        if (!s.isTracked(stack.getType())) return;

        Location loc = entity.getLocation();
        if (!s.isInZone(loc)) return;

        mark(entity);
        // 1.16–1.17'de /give, alma animasyonu için 1 adetlik sahte bir "atma" olayı üretir ve o itemi
        // olaydan hemen sonra alınamaz yapar. Ayırt edebilmek için kayıt bir sonraki tick'te yazılır.
        drops.add(new PendingDrop(new Actor(event.getPlayer()), entity, stack.clone(), loc));
        if (drops.size() == 1) plugin.getServer().getScheduler().runTask(plugin, this::flushDrops);
    }

    /** Alma ve birleşmeden önce de çağrılır ki atma kaydı her zaman önce yazılsın. */
    private void flushDrops() {
        if (drops.isEmpty()) return;
        for (PendingDrop d : drops) {
            if (d.entity.getPickupDelay() >= NEVER_PICKUP_DELAY) continue;
            logs.logDrop(LogEntry.DROP, d.who, d.entity.getUniqueId(), d.stack, d.loc);
        }
        drops.clear();
    }

    // ── Alma ───────────────────────────────────────────────────────────────

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player)) return;
        Settings s = plugin.getConfigManager().get();
        if (!s.isLogPickups()) return;

        Item entity = event.getItem();
        // Sunucu bu olaydan önce yığını envantere sığan miktara indirir: getAmount() = gerçekten alınan.
        ItemStack stack = entity.getItemStack();
        if (!s.isTracked(stack.getType())) return;

        flushDrops();
        // Bölge filtresi serviste uygulanır: bölge içinde atılmış bir item
        // bölge dışında alınırsa da zincir tamamlanmalı.
        logs.logPickup(new Actor((Player) event.getEntity()), entity.getUniqueId(), stack.clone(),
                Math.max(0, event.getRemaining()), entity.getLocation());
    }

    // ── Birleşme (aynı itemler yerde tek yığına dönüşür) ───────────────────

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMerge(ItemMergeEvent event) {
        Item from = event.getEntity();
        if (!plugin.getConfigManager().get().isTracked(from.getItemStack().getType())) return;
        if (!from.getPersistentDataContainer().has(loggedKey, PersistentDataType.BYTE)) return;
        flushDrops();
        Item to = event.getTarget();
        mark(to);
        logs.reassignEntity(from.getUniqueId(), to.getUniqueId());
    }

    // ── Ölüm ───────────────────────────────────────────────────────────────

    // Paper'da ölüm iptal edilebilir (Spigot'ta edilemez, orada ignoreCancelled etkisizdir).
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        Settings s = plugin.getConfigManager().get();
        if (!s.isLogDeaths() || event.getDrops().isEmpty()) return;

        List<ItemStack> tracked = null;
        for (ItemStack stack : event.getDrops()) {
            if (stack == null || !s.isTracked(stack.getType())) continue;
            if (tracked == null) tracked = new ArrayList<>();
            tracked.add(stack.clone());
        }
        if (tracked == null) return;

        Player dead = event.getEntity();
        Location loc = dead.getLocation();
        if (!s.isInZone(loc)) return;

        // Sunucu itemleri bu olaydan hemen sonra tek tek yere bırakır; onSpawn her birini
        // doğduğu anda yakalar. Bir sonraki tick'te eşleşmeyen kaldıysa konumsuz bağla.
        final PendingDeath death = new PendingDeath(new Actor(dead), loc, tracked, event.getKeepInventory());
        deaths.add(death);
        plugin.getServer().getScheduler().runTask(plugin, () -> flush(death));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(ItemSpawnEvent event) {
        if (deaths.isEmpty()) return;   // ölüm yoksa her item doğumunda tek kontrol
        Item entity = event.getEntity();
        Location loc = entity.getLocation();
        ItemStack stack = entity.getItemStack();

        for (PendingDeath d : deaths) {
            if (loc.getWorld() != d.loc.getWorld() || loc.distanceSquared(d.loc) > DEATH_DROP_RANGE_SQ) continue;
            for (Iterator<ItemStack> it = d.stacks.iterator(); it.hasNext(); ) {
                ItemStack expected = it.next();
                if (expected.getAmount() != stack.getAmount() || !expected.isSimilar(stack)) continue;
                it.remove();
                mark(entity);
                logs.logDrop(LogEntry.DEATH_DROP, d.who, entity.getUniqueId(), expected, loc);
                return;
            }
        }
    }

    /** Kapanışta çağrılır ki aynı tick'teki atma ve ölüm kayıtları kaybolmasın. */
    public void flushAll() {
        flushDrops();
        for (PendingDeath d : new ArrayList<>(deaths)) flush(d);
    }

    private void flush(PendingDeath d) {
        if (!deaths.remove(d) || d.keepInventory) return;   // envanter korunduysa yere düşen bir şey yok
        for (ItemStack stack : d.stacks) {
            logs.logDrop(LogEntry.DEATH_DROP, d.who, null, stack, d.loc);
        }
    }
}
