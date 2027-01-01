package net.coreprotect.listener.player;

import java.util.Arrays;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.Validate;

public final class HopperPushListener {

    private HopperPushListener() {
        throw new IllegalStateException("Listener class");
    }

    static boolean shouldLogTransfer(String actor, Config config, FarmControlConfig farm, ItemStack item) {
        if (!config.CONTAINER_TRANSACTIONS) return false;
        if ("#crafter".equals(actor)) return farm.isCrafterTransactions();
        return config.HOPPER_TRANSACTIONS && farm.isHopperContainerTransfer()
                && (!config.HOPPER_FILTER_META || item.hasItemMeta());
    }

    static void processHopperPush(Location location, String user, InventoryHolder sourceHolder, InventoryHolder destinationHolder, ItemStack item) {
        if (location == null || location.getWorld() == null || sourceHolder == null || destinationHolder == null
                || item == null || item.getAmount() <= 0) {
            return;
        }
        // Resolve the location and contents from the same inventory, including virtual holders.
        Inventory destinationInventory = destinationHolder.getInventory();
        Location destinationLocation = resolvePushDestinationLocation(destinationInventory);
        if (destinationLocation == null) {
            return;
        }

        // Fix B12: check destination world config rather than source world config
        Config destConfig = Config.getConfig(destinationLocation.getWorld());
        boolean willLog = shouldLogTransfer(user, destConfig, FarmControlConfig.active(), item);
        if (!willLog && !HopperTransactionUtils.hasAnyTransaction()) {
            return;
        }

        String sourceTxId = resolvePushSourceTransactionId(location, sourceHolder);
        String destTxId = HopperTransactionUtils.getTransactionId(destinationLocation);

        // Fast short-circuit BEFORE cloning destination inventory while preserving active hasTransaction guards
        if (!willLog && !hasTrackedPushTransaction(sourceTxId, destTxId)) {
            return;
        }

        ItemStack[] destinationContents = acquirePushDestinationContents(destinationLocation, destinationInventory, item);
        if (destinationContents == null) {
            return;
        }

        ItemStack movedItem = item.clone();
        if (sourceTxId != null) {
            HopperTransactionUtils.recordItemRemoved(sourceTxId, movedItem);
        }
        if (!willLog) {
            if (HopperTransactionUtils.hasTransaction(destTxId)) {
                HopperTransactionUtils.recordItemAdded(destTxId, movedItem);
            }
            return;
        }

        beginPushCapture(user, destinationHolder, destinationInventory, destinationLocation, destinationContents);
    }

    private static Location resolvePushDestinationLocation(Inventory destinationInventory) {
        Location destinationLocation = destinationInventory.getLocation();
        if (destinationLocation == null) {
            destinationLocation = CraftEngineBridge.resolveContainerLocation(destinationInventory);
        }
        return (destinationLocation != null && destinationLocation.getWorld() != null) ? destinationLocation : null;
    }

    private static String resolvePushSourceTransactionId(Location sourceLocation, InventoryHolder sourceHolder) {
        if (Validate.isContainer(sourceHolder) && Validate.isHopper(sourceHolder)) {
            return HopperTransactionUtils.getTransactionId(sourceLocation);
        }
        return null;
    }

    private static boolean hasTrackedPushTransaction(String sourceTxId, String destTxId) {
        return (sourceTxId != null && HopperTransactionUtils.hasTransaction(sourceTxId))
                || HopperTransactionUtils.hasTransaction(destTxId);
    }

    private static ItemStack[] acquirePushDestinationContents(Location destinationLocation, Inventory destinationInventory, ItemStack item) {
        String pushAbortKey = HopperTransactionUtils.getHopperPushId(destinationLocation);
        Object[] cachedAbort = ConfigHandler.hopperAbort.get(pushAbortKey);
        ItemStack[] rawContents = destinationInventory.getContents();
        if (cachedAbort != null && ((Set<?>) cachedAbort[0]).contains(item)
                && Arrays.equals(rawContents, (ItemStack[]) cachedAbort[1])) {
            return null;
        }
        // Zero-clone canAdd check directly on destinationContents (eliminates full-box ItemStack.clone() per hopper push!)
        if (!ItemUtils.canAddContainer(rawContents, item, destinationInventory.getMaxStackSize())) {
            ItemStack[] snapshot = ItemUtils.getContainerState(rawContents);
            ConfigHandler.hopperAbort.put(pushAbortKey, HopperTransactionUtils.createAbortState(cachedAbort, snapshot, item.clone()));
            return null;
        }
        ConfigHandler.hopperAbort.remove(pushAbortKey);
        return rawContents;
    }

    private static void beginPushCapture(String user, InventoryHolder destinationHolder, Inventory destinationInventory,
            Location destinationLocation, ItemStack[] destinationContents) {
        Material destinationType = InventoryChangeListener.resolveContainerType(destinationHolder);
        // C2a: skip full container deep-clone + Location clone when an identical capture is already pending
        // on this tick and no pending hopper-pull needs checkpoint reconciliation at this location.
        if (ContainerCapture.isDuplicatePending(user, destinationType, destinationLocation, null)
                && !HopperPullListener.hasPendingPull(destinationLocation)) {
            return;
        }

        ItemStack[] destinationContainer = ItemUtils.getContainerState(destinationContents);
        HopperPullListener.flushPendingPull(destinationLocation, destinationContainer);
        ContainerCapture.begin(user, destinationType, destinationLocation.clone(), destinationInventory, destinationContainer, null);
    }
}
