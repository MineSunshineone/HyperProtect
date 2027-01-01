package net.coreprotect.listener.player;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.Validate;

public final class HopperPullListener {

    private static final Map<String, PendingPull> pendingPulls = new ConcurrentHashMap<>();

    private HopperPullListener() {
        throw new IllegalStateException("Listener class");
    }

    static void processHopperPull(Location location, String user, InventoryHolder sourceHolder, InventoryHolder destinationHolder, ItemStack item) {
        if (!isValidPullArgs(location, sourceHolder, destinationHolder, item)) {
            return;
        }

        Inventory sourceInventory = sourceHolder.getInventory();
        Inventory destinationInventory = destinationHolder.getInventory();
        Config sourceConfig = Config.getConfig(location.getWorld());
        boolean hopperTransactions = sourceConfig.HOPPER_TRANSACTIONS && FarmControlConfig.active().isHopperContainerTransfer();
        boolean willLog = shouldLogPull(sourceConfig, hopperTransactions, item);
        if (!willLog && !HopperTransactionUtils.hasAnyTransaction()) {
            return;
        }

        String transactionId = HopperTransactionUtils.getTransactionId(location);
        PullDestination destination = resolvePullDestination(destinationHolder, destinationInventory);

        // Fast short-circuit BEFORE cloning destination inventory, while preserving hasTransaction guard!
        if (!willLog && !hasTrackedPullEndpoint(transactionId, destination.transactionId())) {
            return;
        }

        if (!checkPullCapacityOrAbort(location, destinationInventory, item)) {
            return;
        }

        ItemStack movedItem = item.clone();
        HopperTransactionUtils.recordItemRemoved(transactionId, movedItem);
        if (!hopperTransactions) {
            return;
        }

        if (destination.hopper()) {
            if (destination.location() == null) {
                return;
            }
            HopperTransactionUtils.recordItemAdded(destination.transactionId(), movedItem);
        }
        if (willLog) {
            enqueuePendingPull(transactionId, location, user, sourceHolder, sourceInventory, movedItem);
        }
    }

    private static boolean isValidPullArgs(Location location, InventoryHolder sourceHolder,
            InventoryHolder destinationHolder, ItemStack item) {
        return location != null
                && location.getWorld() != null
                && sourceHolder != null
                && destinationHolder != null
                && item != null
                && item.getAmount() > 0;
    }

    private static boolean shouldLogPull(Config sourceConfig, boolean hopperTransactions, ItemStack item) {
        return hopperTransactions
                && sourceConfig.CONTAINER_TRANSACTIONS
                && (!sourceConfig.HOPPER_FILTER_META || item.hasItemMeta());
    }

    private static PullDestination resolvePullDestination(InventoryHolder destinationHolder, Inventory destinationInventory) {
        if (!Validate.isContainer(destinationHolder) || !Validate.isHopper(destinationHolder)) {
            return new PullDestination(false, null, null);
        }
        Location destinationLocation = destinationInventory.getLocation();
        String destTransactionId = destinationLocation != null ? HopperTransactionUtils.getTransactionId(destinationLocation) : null;
        return new PullDestination(true, destinationLocation, destTransactionId);
    }

    private static boolean hasTrackedPullEndpoint(String sourceTxId, String destTxId) {
        return HopperTransactionUtils.hasTransaction(sourceTxId)
                || (destTxId != null && HopperTransactionUtils.hasTransaction(destTxId));
    }

    private static boolean checkPullCapacityOrAbort(Location pullLocation, Inventory destInv, ItemStack pulledItem) {
        String pullId = HopperTransactionUtils.getHopperPullId(pullLocation);
        Object[] previousAbort = ConfigHandler.hopperAbort.get(pullId);
        ItemStack[] currentDest = destInv.getContents();
        if (isRepeatedPullAbort(previousAbort, pulledItem, currentDest)) {
            return false;
        }
        // Zero-clone canAdd check directly on destinationContents (eliminates full-box ItemStack.clone() per hopper tick!)
        if (!ItemUtils.canAddContainer(currentDest, pulledItem, destInv.getMaxStackSize())) {
            Object[] nextAbort = HopperTransactionUtils.createAbortState(
                    previousAbort, ItemUtils.getContainerState(currentDest), pulledItem.clone());
            ConfigHandler.hopperAbort.put(pullId, nextAbort);
            return false;
        }
        ConfigHandler.hopperAbort.remove(pullId);
        return true;
    }

    private static boolean isRepeatedPullAbort(Object[] abortEntry, ItemStack candidate, ItemStack[] currentContents) {
        return abortEntry != null
                && ((Set<?>) abortEntry[0]).contains(candidate)
                && Arrays.equals(currentContents, (ItemStack[]) abortEntry[1]);
    }

    private static void enqueuePendingPull(String transactionId, Location location, String user,
            InventoryHolder sourceHolder, Inventory sourceInventory, ItemStack movedItem) {
        Material sourceType = InventoryChangeListener.resolveContainerType(sourceHolder);
        PendingPull pending = pendingPulls.compute(transactionId, (key, current) -> {
            PendingPull value = current != null
                    ? current
                    : new PendingPull(sourceInventory, location.clone(), sourceType, sourceInventory.getMaxStackSize());
            value.accumulator.add(user, movedItem);
            return value;
        });

        if (pending.scheduled.compareAndSet(false, true)) {
            Scheduler.runTask(CoreProtect.getInstance(), () -> capturePendingPull(transactionId, pending), pending.location);
        }
    }

    private record PullDestination(boolean hopper, Location location, String transactionId) {
    }

    static boolean hasPendingPull(Location location) {
        if (pendingPulls.isEmpty() || location == null || location.getWorld() == null) {
            return false;
        }
        return pendingPulls.containsKey(HopperTransactionUtils.getTransactionId(location));
    }

    static void flushPendingPull(Location location, ItemStack[] checkpoint) {
        if (pendingPulls.isEmpty() || location == null || location.getWorld() == null || checkpoint == null) {
            return;
        }

        String transactionId = HopperTransactionUtils.getTransactionId(location);
        PendingPull pending = pendingPulls.remove(transactionId);
        if (pending == null) {
            return;
        }

        submitPendingPull(pending, checkpoint);
    }

    static void flushPendingPull(Location location) {
        flushPendingPull(location, (Inventory) null);
    }

    static void flushPendingPull(Location location, Inventory inventory) {
        if (location == null || location.getWorld() == null || !ownedByCurrentRegion(location)) {
            return;
        }

        String transactionId = HopperTransactionUtils.getTransactionId(location);
        PendingPull pending = pendingPulls.get(transactionId);
        if (pending == null) {
            return;
        }

        Inventory checkpointInventory = inventory == null ? pending.inventory : inventory;
        ItemStack[] checkpoint = ItemUtils.getContainerState(checkpointInventory.getContents());
        if (pendingPulls.remove(transactionId, pending)) {
            submitPendingPull(pending, checkpoint);
        }
    }

    static void flushPendingPullsForShutdown() {
        for (Map.Entry<String, PendingPull> entry : pendingPulls.entrySet()) {
            PendingPull pending = entry.getValue();
            try {
                if (!ownedByCurrentRegion(pending.location)) {
                    pendingPulls.remove(entry.getKey(), pending);
                    continue;
                }
                ItemStack[] checkpoint = ItemUtils.getContainerState(pending.inventory.getContents());
                if (pendingPulls.remove(entry.getKey(), pending)) {
                    submitPendingPull(pending, checkpoint);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private static boolean ownedByCurrentRegion(Location location) {
        return !ConfigHandler.isFolia || location.isWorldLoaded() && PaperAdapter.ADAPTER.isOwnedByCurrentRegion(
                location.getWorld(), location.getBlockX() >> 4, location.getBlockZ() >> 4);
    }

    static int pendingLocations() {
        return pendingPulls.size();
    }

    static long pendingMoves() {
        long count = 0;
        for (PendingPull pending : pendingPulls.values()) {
            count += pending.accumulator.moveCount();
        }
        return count;
    }

    private static void capturePendingPull(String transactionId, PendingPull pending) {
        if (!pendingPulls.remove(transactionId, pending)) {
            return;
        }

        ItemStack[] checkpoint = ItemUtils.getContainerState(pending.inventory.getContents());
        submitPendingPull(pending, checkpoint);
    }

    private static void submitPendingPull(PendingPull pending, ItemStack[] checkpoint) {
        if (pending == null || checkpoint == null || pending.accumulator.isEmpty()) {
            return;
        }

        ContainerTransactionDispatcher.submit(pending.location, () -> pending.accumulator.replayBatched(checkpoint, pending.maxStackSize,
                (user, sourceBefore, sourceAfter) -> {
                    if (pending.sourceType == Material.CHEST) {
                        InventoryChangeListener.queueHopperInventoryChange(user, pending.location, sourceBefore, sourceAfter);
                    }
                    else {
                        InventoryChangeListener.queueHopperInventoryChange(user, pending.location, pending.sourceType, sourceBefore, sourceAfter);
                    }
                }));
    }

    private static final class PendingPull {
        private final Inventory inventory;
        private final Location location;
        private final Material sourceType;
        private final int maxStackSize;
        private final HopperPullAccumulator accumulator = new HopperPullAccumulator();
        private final AtomicBoolean scheduled = new AtomicBoolean(false);

        private PendingPull(Inventory inventory, Location location, Material sourceType, int maxStackSize) {
            this.inventory = inventory;
            this.location = location;
            this.sourceType = sourceType == null ? Material.CHEST : sourceType;
            this.maxStackSize = maxStackSize;
        }
    }
}
