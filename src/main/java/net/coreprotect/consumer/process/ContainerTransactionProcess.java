package net.coreprotect.consumer.process;

import java.util.List;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.ContainerSnapshots;
import net.coreprotect.consumer.QueuePayload;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.logger.ContainerLogger;
import net.coreprotect.database.statement.EntityInteractionStatement;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.model.entity.EntityContainerTransaction;
import net.coreprotect.model.entity.EntitySpawnIdentity;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HopperTransactionUtils;

class ContainerTransactionProcess {

    static EntityProcessResult processEntity(ConsumerWriteBatch preparedStmtContainer, int batchCount, String user, Object object, EntitySpawnIdentity identity) throws Exception {
        if (!(object instanceof EntityContainerTransaction)) {
            return null;
        }

        EntityContainerTransaction transaction = (EntityContainerTransaction) object;
        if (identity == null && (!transaction.hasIdentityPromotion() || transaction.getOrigin() == null)) {
            return null;
        }

        EntitySpawnIdentity[] resolvedIdentity = { identity };
        boolean[] identityActive = { identity != null };
        boolean createdIdentity = identity == null;
        if (transaction.hasIdentityPromotion()) {
            preparedStmtContainer.executeAtomically("entity_container_transaction", () -> {
                if (resolvedIdentity[0] == null) {
                    resolvedIdentity[0] = EntitySpawnStatement.insertIdentity(preparedStmtContainer, transaction.getTime(), transaction.getEntityUuid(), transaction.getOrigin(), transaction.getCurrentLocation());
                }
                identityActive[0] = EntityInteractionStatement.checkpoint(preparedStmtContainer, resolvedIdentity[0], transaction.getCurrentLocation());
                ContainerLogger.logEntity(preparedStmtContainer, batchCount, user, resolvedIdentity[0], transaction);
            });
        }
        else {
            ContainerLogger.logEntity(preparedStmtContainer, batchCount, user, identity, transaction);
        }
        return new EntityProcessResult(resolvedIdentity[0], identityActive[0], createdIdentity);
    }

    static final class EntityProcessResult {

        final EntitySpawnIdentity identity;
        final boolean identityActive;
        final boolean createdIdentity;

        private EntityProcessResult(EntitySpawnIdentity identity, boolean identityActive, boolean createdIdentity) {
            this.identity = identity;
            this.identityActive = identityActive;
            this.createdIdentity = createdIdentity;
        }
    }

    static void process(ConsumerWriteBatch preparedStmtContainer, ConsumerWriteBatch preparedStmtItems, int batchCount, int processId, int id, Material type, int forceData, String user, Object object) {
        if (object instanceof ContainerLogger.PreparedTransaction) {
            ((ContainerLogger.PreparedTransaction) object).log(preparedStmtContainer, preparedStmtItems, batchCount, user);
            return;
        }
        if (!(object instanceof Location)) {
            return;
        }

        Location location = (Location) object;
        Object inventory = QueuePayload.detail(Consumer.buffers().objects.get(processId).get(id));
        if (inventory == null) {
            return;
        }

        String transactingChestId = HopperTransactionUtils.getTransactionId(user, type, location);
        String loggingChestId = HopperTransactionUtils.getLoggingId(user, type, location);
        HopperTransactionUtils.synchronizeTransaction(transactingChestId,
                () -> processTransaction(preparedStmtContainer, preparedStmtItems, batchCount, processId, id, type, forceData, user, inventory, location, transactingChestId, loggingChestId));
    }

    private static void processTransaction(ConsumerWriteBatch preparedStmtContainer, ConsumerWriteBatch preparedStmtItems, int batchCount, int processId, int id, Material type, int forceData, String user, Object inventory,
            Location location, String transactingChestId, String loggingChestId) {
        Integer currentChest = ConfigHandler.loggingChest.get(loggingChestId);
        if (currentChest == null) {
            return;
        }

        ContainerSnapshots oldSnapshots = ConfigHandler.oldContainer.get(loggingChestId);
        if (oldSnapshots == null) {
            clearContainerTransaction(transactingChestId, loggingChestId);
            return;
        }
        int forceSize = Queue.getForceContainerSize(loggingChestId);
        if (currentChest == forceData || forceSize > 0) { // This prevents client side chest sorting mods from messing things up.
            try {
                ContainerLogger.log(preparedStmtContainer, preparedStmtItems, batchCount, user, type, inventory, location,
                        prepared -> Consumer.buffers().objects.get(processId).put(id, prepared));
            }
            finally {
                ContainerSnapshots old = ConfigHandler.oldContainer.get(loggingChestId);
                if (old == null || old.isEmpty()) {
                    clearContainerTransaction(transactingChestId, loggingChestId);
                }
            }
        }
        else if (loggingChestId.startsWith("#hopper")) {
            if (forceSize == 0 && oldSnapshots.size() == 1
                    && HopperTransactionUtils.pendingDeltaCount(transactingChestId) == 0) {
                int maxInventorySize = 99 * (inventory instanceof ItemStack[] ? ((ItemStack[]) inventory).length : 54);
                if (currentChest > maxInventorySize) {
                    ItemStack[] destinationContents = null;
                    ItemStack movedItem = null;

                    String hopperPush = HopperTransactionUtils.getHopperPushId(location);
                    Object[] hopperPushData = ConfigHandler.hopperSuccess.remove(hopperPush);
                    if (hopperPushData != null) {
                        destinationContents = (ItemStack[]) hopperPushData[0];
                        movedItem = (ItemStack) hopperPushData[1];
                    }

                    if (destinationContents != null) {
                        Object[] lastAbort = ConfigHandler.hopperAbort.get(hopperPush);
                        ConfigHandler.hopperAbort.put(hopperPush, HopperTransactionUtils.createAbortState(lastAbort, destinationContents, movedItem));
                    }
                }
            }
        }
    }

    private static void clearContainerTransaction(String transactionId, String loggingId) {
        ConfigHandler.oldContainer.remove(loggingId);
        ConfigHandler.loggingChest.remove(loggingId);
        Queue.removeForceContainer(loggingId);
        HopperTransactionUtils.removeOwner(transactionId, loggingId);
    }

    static void discard(int processId, int failedIndex, Material type, int forceData, String user, Location location) {
        if (location.getWorld() == null) {
            return;
        }
        String transactionId = HopperTransactionUtils.getTransactionId(user, type, location);
        String loggingId = HopperTransactionUtils.getLoggingId(user, type, location);
        HopperTransactionUtils.synchronizeTransaction(transactionId, () -> {
            ContainerSnapshots old = ConfigHandler.oldContainer.get(loggingId);
            if (old == null || old.isEmpty()) {
                clearContainerTransaction(transactionId, loggingId);
                return;
            }
            Integer generation = ConfigHandler.loggingChest.get(loggingId);
            int forceSize = Queue.getForceContainerSize(loggingId);
            int snapshotIndex = 0;
            List<Object[]> queued = Consumer.buffers().rows.get(processId);
            for (int index = 0; index < failedIndex; index++) {
                if (Process.inventoryTransactionGeneration(processId, queued.get(index), Process.CONTAINER_TRANSACTION, loggingId) != null) {
                    snapshotIndex++;
                }
            }
            if (snapshotIndex >= forceSize) {
                if (generation == null || generation != forceData) {
                    return;
                }
                snapshotIndex = forceSize;
            }
            if (snapshotIndex < old.size()) {
                old.remove(snapshotIndex);
                if (snapshotIndex < forceSize) {
                    Queue.pollForceContainer(loggingId, snapshotIndex);
                }
                if (type != Material.ENDER_CHEST) {
                    HopperTransactionUtils.consumeSnapshot(transactionId, loggingId, snapshotIndex);
                }
            }
            if (old.isEmpty()) {
                clearContainerTransaction(transactionId, loggingId);
            }
        });
    }
}
