package com.jestron.itemlog.gui;

import com.jestron.itemlog.ItemLog;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * GUI olayları. InventoryView kullanılmaz (1.21'de sınıftan arayüze dönüştü ve
 * eski sürümlere göre derlenmiş eklentilerde IncompatibleClassChangeError verir);
 * bunun yerine event.getInventory() (üst envanter) ve holder kontrolü kullanılır.
 */
public final class GUIListener implements Listener {

    private final ItemLog plugin;
    private final GUIManager gui;

    public GUIListener(ItemLog plugin, GUIManager gui) {
        this.plugin = plugin;
        this.gui = gui;
    }

    /**
     * Sandık gibi blok envanterlerinde getHolder() her çağrıda bloğun kopyasını çıkarır (dolu shulker/sandıkta
     * pahalı). Bizim GUI'nin konumu yoktur; konumu olanları holder'a hiç bakmadan eleriz.
     */
    private static ItemLogHolder holderOf(Inventory inv) {
        if (inv.getType() != InventoryType.CHEST || inv.getLocation() != null) return null;
        InventoryHolder holder = inv.getHolder();
        return holder instanceof ItemLogHolder ? (ItemLogHolder) holder : null;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        Inventory top = event.getInventory();
        ItemLogHolder holder = holderOf(top);
        if (holder == null) return;

        // Shift-tık, sayı tuşu, çift tık dahil her türlü item hareketini engelle.
        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player)) return;
        final Player player = (Player) event.getWhoClicked();

        final int raw = event.getRawSlot();
        if (raw < 0 || raw >= top.getSize()) return;   // alt (oyuncu) envanteri

        final GUISession.Screen screen = holder.getScreen();
        final GUISession session = holder.getSession();
        if (gui.getSession(player.getUniqueId()) != session) {
            plugin.sync(player::closeInventory);
            return;
        }
        if (!session.tryClick()) return;

        // Bukkit, tıklama olayı içinde envanter açıp kapatmayı desteklemez; bir sonraki tick'te yap.
        plugin.sync(() -> gui.handleClick(player, session, screen, raw));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (holderOf(event.getInventory()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        Inventory inv = event.getInventory();
        ItemLogHolder holder = holderOf(inv);
        if (holder == null) return;
        if (!(event.getPlayer() instanceof Player)) return;
        gui.onInventoryClosed((Player) event.getPlayer(), holder.getSession(), inv);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        gui.removeSession(event.getPlayer().getUniqueId());
    }
}
