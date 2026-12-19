package net.coreprotect.listener.entity;

import org.bukkit.Location;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.logger.ItemLogger;
import net.coreprotect.listener.player.PlayerDropItemListener;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;

public final class EntityPickupItemListener implements Listener {

    public static void onItemPickup(Player player, Location location, ItemStack itemStack) {
        onItemPickup(player, location, itemStack, false);
    }

    public static void onItemPickup(Player player, Location location, ItemStack itemStack, boolean playerOwnedDrop) {
        if (itemStack == null || location == null || !Config.getConfig(location.getWorld()).ITEM_PICKUPS) {
            return;
        }
        if (!playerOwnedDrop && !shouldLogItemPickup(player, location, itemStack, FarmControlEngine.active())) {
            return;
        }

        int time = (int) (System.currentTimeMillis() / 1000L) + 1;
        Queue.queuePendingItems(player.getName(), location, time, 0, ItemLogger.ITEM_PICKUP, itemStack);
    }

    public static boolean shouldLogItemPickup(Player player, Location location, ItemStack itemStack, FarmControlEngine engine) {
        if (itemStack == null || location == null) {
            return false;
        }
        if (engine == null) {
            return true;
        }
        String worldName = location.getWorld() == null ? "world" : location.getWorld().getName();
        String playerName = player == null ? "#unknown" : player.getName();
        return engine.evaluateMobFarmDropPickup(playerName, worldName,
                location.getBlockX(), location.getBlockY(), location.getBlockZ(), itemStack) == Decision.ALLOW;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityPickupItem(EntityPickupItemEvent event) {
        if (event.getEntityType() != EntityType.PLAYER) {
            return;
        }

        Player player = (Player) event.getEntity();
        Item item = event.getItem();
        ItemStack itemStack = item.getItemStack();
        if (itemStack == null) {
            return;
        }

        int remaining = event.getRemaining();
        int pickedUp = itemStack.getAmount() - remaining;
        if (pickedUp <= 0) {
            return;
        }
        if (remaining != 0) {
            itemStack = itemStack.clone();
            itemStack.setAmount(pickedUp);
        }

        boolean playerOwnedDrop = PlayerDropItemListener.getDroppedItemUser(item.getUniqueId()) != null;
        onItemPickup(player, item.getLocation(), itemStack, playerOwnedDrop);
    }

}
