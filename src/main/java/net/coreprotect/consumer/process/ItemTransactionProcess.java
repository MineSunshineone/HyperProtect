package net.coreprotect.consumer.process;

import java.util.ArrayList;
import java.util.Map;

import org.bukkit.Location;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.logger.ItemLogger;

class ItemTransactionProcess {

    static final long NOT_DEFERRED = -1L;
    private static final int DEFERRED_KEY = 7;

    static long process(ConsumerWriteBatch preparedStmt, int batchCount, int processId, Object[] record, String user, Object object, boolean lastRun) {
        if (object instanceof ItemLogger.PreparedTransaction) {
            ((ItemLogger.PreparedTransaction) object).log(preparedStmt, batchCount, user);
            return 0L;
        }
        if (object instanceof Location) {
            Location location = (Location) object;
            int id = (int) record[0];
            int offset = (int) record[3];
            int time = (int) record[5];
            int forceData = (int) record[6];
            if (record.length > DEFERRED_KEY) {
                record[DEFERRED_KEY] = null;
            }
            String loggingItemId = getLoggingId(user, location);
            ItemLogger.PreparedTransaction prepared;
            synchronized (Queue.class) {
                Integer generation = ConfigHandler.loggingItem.get(loggingItemId);
                if (generation == null || generation != forceData) {
                    return NOT_DEFERRED;
                }
                int currentTime = (int) (System.currentTimeMillis() / 1000L);
                if (!lastRun && currentTime <= time) {
                    if (record.length > DEFERRED_KEY) {
                        record[DEFERRED_KEY] = loggingItemId;
                        return (time + 1L) * 1000L;
                    }
                    if (Queue.queueItemTransaction(user, location, time, offset, forceData)) {
                        return (time + 1L) * 1000L;
                    }
                }
                prepared = ItemLogger.prepare(location, offset, user);
                Consumer.buffers().objects.get(processId).put(id, prepared);
                ConfigHandler.loggingItem.remove(loggingItemId, forceData);
            }
            prepared.log(preparedStmt, batchCount, user);
            return 0L;
        }
        return NOT_DEFERRED;
    }

    // Called under Queue.class. A failed handoff must leave the original row retryable.
    static boolean tryReleaseDeferred(Object[] record, String[] user, Object object) {
        if (record.length <= DEFERRED_KEY || !(record[DEFERRED_KEY] instanceof String key)
                || user == null || user.length == 0 || user[0] == null || !(object instanceof Location location)) {
            return true;
        }
        if (record[6].equals(ConfigHandler.loggingItem.get(key))) {
            try {
                if (!Queue.queueItemTransaction(user[0], location, (int) record[5], (int) record[3], (int) record[6])) {
                    return false;
                }
            }
            catch (IllegalStateException exhausted) {
                // Consumer.enqueueRecord already reports hard queue exhaustion.
                return false;
            }
        }
        record[DEFERRED_KEY] = null;
        return true;
    }

    static String getLoggingId(String user, Location location) {
        return ItemLogger.getLoggingId(user, location);
    }

    static void discard(int forceData, String user, Location location) {
        String loggingId = getLoggingId(user, location);
        synchronized (Queue.class) {
            Integer generation = ConfigHandler.loggingItem.get(loggingId);
            if (generation == null || generation != forceData) {
                return;
            }
            Integer retainedGeneration = null;
            for (Map.Entry<Integer, ArrayList<Object[]>> queue : Consumer.buffers().rows.entrySet()) {
                for (Object[] data : queue.getValue()) {
                    Integer candidate = Process.inventoryTransactionGeneration(queue.getKey(), data, Process.ITEM_TRANSACTION, loggingId);
                    if (candidate != null && (retainedGeneration == null || candidate > retainedGeneration)) {
                        retainedGeneration = candidate;
                    }
                }
            }
            if (retainedGeneration == null) {
                clearItemTransaction(loggingId);
            }
            else {
                ConfigHandler.loggingItem.put(loggingId, retainedGeneration);
            }
        }
    }

    private static void clearItemTransaction(String loggingId) {
        ConfigHandler.itemsPickup.remove(loggingId);
        ConfigHandler.itemsDrop.remove(loggingId);
        ConfigHandler.itemsThrown.remove(loggingId);
        ConfigHandler.itemsShot.remove(loggingId);
        ConfigHandler.itemsBreak.remove(loggingId);
        ConfigHandler.itemsDestroy.remove(loggingId);
        ConfigHandler.itemsCreate.remove(loggingId);
        ConfigHandler.itemsSell.remove(loggingId);
        ConfigHandler.itemsBuy.remove(loggingId);
        ConfigHandler.loggingItem.remove(loggingId);
    }
}
