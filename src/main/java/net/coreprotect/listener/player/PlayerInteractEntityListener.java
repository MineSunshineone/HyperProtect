package net.coreprotect.listener.player;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Creature;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.logger.ItemLogger;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.listener.player.inspector.ContainerInspector;
import net.coreprotect.listener.player.inspector.EntityInteractionInspector;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ItemUtils;

public final class PlayerInteractEntityListener implements Listener {

    private final ContainerInspector containerInspector = new ContainerInspector();
    private final EntityInteractionInspector entityInteractionInspector = new EntityInteractionInspector();

    @EventHandler(priority = EventPriority.LOWEST)
    protected void onPlayerInspectEntity(PlayerInteractEntityEvent event) {
        if (event instanceof PlayerArmorStandManipulateEvent) {
            return;
        }
        Player player = event.getPlayer();
        if (!Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName())) || !PlayerInteractListener.hasInspectPermission(player)) {
            return;
        }
        event.setCancelled(true);
        if (!PlayerInteractListener.beginEntityInspection(player, event.getHand())) {
            return;
        }
        Entity entity = event.getRightClicked();
        Config config = Config.getConfig(player.getWorld());
        if (entity instanceof ItemFrame) {
            if (BlockGroup.CONTAINERS.contains(Material.ARMOR_STAND)) {
                containerInspector.performHangingLookup(player, entity.getLocation());
            }
        }
        else if (config.CONTAINER_TRANSACTIONS && InventoryChangeListener.isEntityContainer(entity)) {
            containerInspector.performEntityContainerLookup(player, entity.getUniqueId(), entity.getLocation());
        }
        else {
            entityInteractionInspector.performLookup(player, entity.getUniqueId(), entity.getLocation());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (event instanceof PlayerArmorStandManipulateEvent) {
            return;
        }

        Player player = event.getPlayer();
        Entity entity = event.getRightClicked();
        Config config = Config.getConfig(player.getWorld());

        EquipmentSlot hand = event.getHand();
        if (event.isCancelled() || (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND)) {
            return;
        }

        ItemStack handItem = PlayerInteractListener.getHandItem(player, hand);
        boolean holdingItem = PlayerInteractListener.containsItem(handItem);
        if (!holdingItem && hand == EquipmentSlot.OFF_HAND) {
            return;
        }

        if (entity instanceof ItemFrame frame) {
            handleItemFrameInteraction(player, frame, hand, handItem, holdingItem, config);
        }
        else if (entity instanceof Creature creature && entity.getType().name().equals("ALLAY")) {
            handleAllayInteraction(player, creature, handItem, holdingItem);
        }
    }

    private static void handleItemFrameInteraction(Player player, ItemFrame frame, EquipmentSlot hand,
            ItemStack handItem, boolean holdingItem, Config config) {
        if (frame.isFixed()) {
            return;
        }
        if (frame.getItem().getType() != Material.AIR && hand == EquipmentSlot.HAND && config.PLAYER_INTERACTIONS) {
            logItemFrameRotation(player, frame);
        }

        // Fix B10: item-frame placement writes to co_container, so require both ITEM_TRANSACTIONS and CONTAINER_TRANSACTIONS
        if (!config.ITEM_TRANSACTIONS || !config.CONTAINER_TRANSACTIONS) {
            return;
        }

        if (frame.getItem().getType() == Material.AIR && holdingItem) {
            ItemStack[] oldState = new ItemStack[] { new ItemStack(Material.AIR) };
            ItemStack placed = handItem.clone();
            if (placed.getAmount() > 1) {
                placed.setAmount(1); // never add more than 1 item to an item frame at once
            }
            ItemStack[] newState = new ItemStack[] { placed };
            queueContainerSpecifiedItems(player.getName(), Material.ITEM_FRAME, new Object[] { oldState, newState, frame.getFacing() }, frame.getLocation(), false);
        }
    }

    private static void logItemFrameRotation(Player player, ItemFrame frame) {
        Material frameType = BukkitAdapter.ADAPTER.getFrameType(frame);
        if (frameType == null) {
            return;
        }
        Block block = frame.getLocation().getBlock();
        if (FarmControlEngine.active().shouldLogPlayerInteraction(
                block.getWorld(), block.getX(), block.getY(), block.getZ(), player.getName(), frameType)) {
            Queue.queuePlayerInteraction(player.getName(), block.getLocation(), frameType, block.getBlockData().getAsString());
        }
    }

    private static void handleAllayInteraction(Player player, Creature allay, ItemStack handItem, boolean holdingItem) {
        EntityEquipment equipment = allay.getEquipment();
        if (equipment == null) {
            return;
        }
        ItemStack allayItem = equipment.getItemInMainHand();
        boolean allayHoldingItem = PlayerInteractListener.containsItem(allayItem);
        if (holdingItem && !allayHoldingItem) {
            ItemStack removedItem = handItem.clone();
            removedItem.setAmount(1);
            CraftItemListener.logCraftedItem(player.getLocation(), player.getName(), removedItem, ItemLogger.ITEM_SELL);
        }
        else if (!holdingItem && allayHoldingItem) {
            ItemStack addItem = allayItem.clone();
            addItem.setAmount(1);
            CraftItemListener.logCraftedItem(player.getLocation(), player.getName(), addItem, ItemLogger.ITEM_BUY);
        }
    }

    public static void queueContainerSpecifiedItems(String user, Material type, Object container, Location location, boolean logDrop) {
        Object[] event = (Object[]) container;
        ItemStack[] before = (ItemStack[]) event[0];
        ItemStack[] after = (ItemStack[]) event[1];
        BlockFace face = event.length > 2 ? (BlockFace) event[2] : null;
        Queue.queueSpecifiedContainerTransaction(user, location, type, face, before, after);

        if (logDrop && before.length > 0 && before[0] != null && before[0].getType() != Material.AIR) {
            PlayerDropItemListener.playerDropItem(location, user, before[0]);
        }
    }
}
