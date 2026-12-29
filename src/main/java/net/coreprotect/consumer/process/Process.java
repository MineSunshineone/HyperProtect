package net.coreprotect.consumer.process;

import static top.minesunshineone.hyperprotect.ingest.BatchCommitPolicy.*;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.Material;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.BatchEntry;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ConsumerRecord;
import net.coreprotect.consumer.EventPreparationException;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.QueuePayload;
import net.coreprotect.database.ConsumerEntitySpawnUpdates;
import net.coreprotect.database.ConsumerWriteBatch.ReferenceKind;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.logger.EntityInteractionLogger;
import net.coreprotect.database.rollback.EntitySpawnRollbackHandler;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.model.entity.EntityContainerRollbackUpdate;
import net.coreprotect.model.entity.EntityContainerTransaction;
import net.coreprotect.model.entity.EntityInteraction;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.model.entity.EntitySpawnIdentity;
import net.coreprotect.model.rollback.RollbackUpdateTargets;
import net.coreprotect.utility.EntitySpawnSession;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HopperTransactionUtils;

import top.minesunshineone.hyperprotect.ingest.AuditEvent;
import top.minesunshineone.hyperprotect.ingest.BatchCommitPolicy;
import top.minesunshineone.hyperprotect.ingest.BatchPreflight;
import top.minesunshineone.hyperprotect.ingest.PayloadWriter;

public class Process {

    public static final int BLOCK_BREAK = 0;
    public static final int BLOCK_PLACE = 1;
    public static final int SIGN_TEXT = 2;
    public static final int CONTAINER_BREAK = 3;
    public static final int PLAYER_INTERACTION = 4;
    public static final int CONTAINER_TRANSACTION = 5;
    public static final int STRUCTURE_GROWTH = 6;
    public static final int ROLLBACK_UPDATE = 7;
    public static final int CONTAINER_ROLLBACK_UPDATE = 8;
    public static final int WORLD_INSERT = 9;
    public static final int SIGN_UPDATE = 10;
    public static final int SKULL_UPDATE = 11;
    public static final int PLAYER_CHAT = 12;
    public static final int PLAYER_COMMAND = 13;
    public static final int PLAYER_LOGIN = 14;
    public static final int PLAYER_LOGOUT = 15;
    public static final int ENTITY_KILL = 16;
    public static final int ENTITY_SPAWN = 17;
    public static final int NATURAL_BLOCK_BREAK = 20;
    public static final int MATERIAL_INSERT = 21;
    public static final int ART_INSERT = 22;
    public static final int ENTITY_INSERT = 23;
    public static final int PLAYER_KILL = 24;
    public static final int BLOCKDATA_INSERT = 25;
    public static final int ITEM_TRANSACTION = 26;
    public static final int INVENTORY_ROLLBACK_UPDATE = 27;
    public static final int INVENTORY_CONTAINER_ROLLBACK_UPDATE = 28;
    public static final int BLOCK_INVENTORY_ROLLBACK_UPDATE = 29;
    public static final int ENTITY_SPAWN_LOG = 30;
    public static final int ENTITY_SPAWN_UPDATE = 31;
    public static final int ENTITY_CONTAINER_TRANSACTION = 32;
    public static final int ENTITY_CONTAINER_ROLLBACK_UPDATE = 33;
    public static final int ENTITY_CONTAINER_TRANSITION_UPDATE = 34;
    public static final int ENTITY_INTERACTION = 35;
    public static final int SIGN_ROLLBACK_UPDATE = 36;

    public static int lastLockUpdate = 0;
    private static volatile int currentConsumerSize = 0;
    private static final int MAX_EVENT_FAILURES = 3;
    private static final int DEFAULT_LOCK_UPDATE_INTERVAL_SECONDS = 15;
    private static final Map<UUID, Integer> eventFailures = new ConcurrentHashMap<>();
    private static final ThreadLocal<Integer> CONSUMER_WRITE_SCOPE_DEPTH = ThreadLocal.withInitial(() -> 0);

    public static int getCurrentConsumerSize() {
        return currentConsumerSize;
    }

    public static boolean isConsumerWriteFailurePropagationActive() {
        return CONSUMER_WRITE_SCOPE_DEPTH.get() > 0;
    }

    private static void enterConsumerWriteScope() {
        CONSUMER_WRITE_SCOPE_DEPTH.set(CONSUMER_WRITE_SCOPE_DEPTH.get() + 1);
    }

    private static void exitConsumerWriteScope() {
        int depth = CONSUMER_WRITE_SCOPE_DEPTH.get() - 1;
        if (depth <= 0) {
            CONSUMER_WRITE_SCOPE_DEPTH.remove();
        }
        else {
            CONSUMER_WRITE_SCOPE_DEPTH.set(depth);
        }
    }

    protected static void resetPreparationFailures() {
        eventFailures.clear();
        BatchCommitPolicy.reset();
    }

    private static Object preparationEntry(Object[] data) {
        return data;
    }

    public static int consumerDelay(boolean backlog) {
        return consumerDelay(backlog, false);
    }

    public static int consumerDelay(boolean backlog, boolean stalled) {
        if (backlog) {
            return stalled ? 500 : 0;
        }
        return 500;
    }

    public static boolean isRollbackPublication(int action, Object object) {
        if (action == ROLLBACK_UPDATE || action == SIGN_ROLLBACK_UPDATE || action == CONTAINER_ROLLBACK_UPDATE || action == INVENTORY_ROLLBACK_UPDATE || action == INVENTORY_CONTAINER_ROLLBACK_UPDATE || action == BLOCK_INVENTORY_ROLLBACK_UPDATE || action == ENTITY_CONTAINER_ROLLBACK_UPDATE || action == ENTITY_CONTAINER_TRANSITION_UPDATE) {
            return true;
        }
        if (action != ENTITY_SPAWN_UPDATE || !(object instanceof EntitySpawnData)) {
            return false;
        }

        EntitySpawnData.Operation operation = ((EntitySpawnData) object).getOperation();
        return operation == EntitySpawnData.Operation.ROLLBACK || operation == EntitySpawnData.Operation.RESTORE || operation == EntitySpawnData.Operation.KILL_ROLLBACK || operation == EntitySpawnData.Operation.KILL_RESTORE || operation == EntitySpawnData.Operation.COMPOSITE_ROLLBACK || operation == EntitySpawnData.Operation.COMPOSITE_RESTORE || operation == EntitySpawnData.Operation.CLAIM_RELEASE;
    }

    private static boolean shouldSkipDatabaseLockUpdate() {
        return ConfigHandler.databaseType != null && Database.hasActiveRelationalLock();
    }

    private static int lockUpdateIntervalSeconds() {
        return DEFAULT_LOCK_UPDATE_INTERVAL_SECONDS;
    }

    protected static void updateLockTable(ConsumerWriteBatch batch, int locked) {
        if (shouldSkipDatabaseLockUpdate()) {
            return;
        }
        try {
            int unixTimestamp = (int) (System.currentTimeMillis() / 1000L);
            int timeSinceLastUpdate = unixTimestamp - lastLockUpdate;
            if (timeSinceLastUpdate >= lockUpdateIntervalSeconds() || locked == 0) {
                batch.updateDatabaseLock(locked, unixTimestamp);
                lastLockUpdate = unixTimestamp;
            }
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }
    }

    public static void processConsumer(int processId, boolean lastRun) {
        processConsumerWithDeferredUntil(processId, lastRun);
    }

    protected static long processConsumerWithDeferredUntil(int processId, boolean lastRun) {
        if (Database.isRelationalLockLost()) {
            Consumer.haltPersistence();
            return -1L;
        }
        ArrayList<Object[]> consumerData = Consumer.consumer.get(processId);
        if (consumerData == null) {
            deferConsumerRetry();
            return -1L;
        }
        if (Consumer.isPersistenceHalted() || Consumer.isShutdownDrainStopped() || Thread.currentThread().isInterrupted()) {
            deferConsumerRetry();
            return -1L;
        }
        return processConsumerAttempt(processId, lastRun, consumerData);
    }

    private static long processConsumerAttempt(int processId, boolean lastRun, ArrayList<Object[]> consumerData) {
        final long trackingSession = EntitySpawnSession.current();
        List<PendingEntitySpawnLog> pendingEntitySpawnLogs = new ArrayList<>();
        Map<UUID, EntitySpawnIdentity> entitySpawnIdentities = new LinkedHashMap<>();
        Map<UUID, Location> pendingEntityIdentityConfirmations = new LinkedHashMap<>();
        Set<UUID> invalidatedEntityIdentityConfirmations = new HashSet<>();
        Set<UUID> promotedEntityIdentities = new HashSet<>();
        List<PendingEntityContainerTransaction> pendingEntityContainerTransactions = new ArrayList<>();
        List<PendingEntityInteraction> pendingEntityInteractions = new ArrayList<>();
        List<EntityContainerRollbackRetry> pendingEntityContainerRollbacks = new ArrayList<>();
        ConsumerEntitySpawnUpdates entitySpawnUpdates = null;
        Map<Integer, String[]> users = null;
        Map<Integer, Object> consumerObject = null;
        List<Object[]> batchData = Collections.emptyList();
        ConsumerWriteBatch writeBatch = null;
        Connection connection = null;
        Statement statement = null;
        boolean pauseClaimed = false;
        boolean processingStarted = false;
        boolean consumerDataCleared = false;
        int previousLockUpdate = lastLockUpdate;
        boolean lockUpdatePending = false;
        int processedThrough = 0;
        long earliestDeferredReadyAtMillis = Long.MAX_VALUE;
        boolean hasNonDeferredWork = false;
        enterConsumerWriteScope();
        try {
            connection = Database.getConnection(false, 500);
            if (connection == null) {
                return -1L;
            }
            pauseClaimed = Consumer.tryClaimConsumerPause();
            if (!pauseClaimed) {
                return -1L;
            }

            statement = connection.createStatement();

            int consumerDataSize;
            synchronized (Queue.class) {
                users = Consumer.consumerUsers.get(processId);
                consumerObject = Consumer.consumerObjects.get(processId);
                consumerDataSize = consumerData.size();
                if (consumerDataSize == 0) {
                    batchData = Collections.emptyList();
                }
                else {
                    batchData = new ArrayList<>(consumerData);
                }
            }
            currentConsumerSize = consumerDataSize;

            if (currentConsumerSize == 0) { // No data, skip processing
                boolean shouldUpdateIdleLock = ConfigHandler.databaseType == null || !shouldSkipDatabaseLockUpdate();
                if (shouldUpdateIdleLock) {
                    writeBatch = Database.openConsumerWriteBatch(connection);
                    if (!beginConsumerTransaction(writeBatch)) {
                        deferConsumerRetry();
                        return -1L;
                    }
                    previousLockUpdate = lastLockUpdate;
                    updateLockTable(writeBatch, (lastRun ? 0 : 1));
                    lockUpdatePending = lastLockUpdate != previousLockUpdate;
                    CommitResult lockCommit = commitChecked(writeBatch);
                    if (lockCommit.outcome != TransactionOutcome.COMMITTED) {
                        deferConsumerRetry();
                        return -1L;
                    }
                    lockUpdatePending = false;
                }
                resetConsumerBufferState(processId, consumerData);
                return -1L;
            }

            ConsumerWriteBatch batch = Database.openConsumerWriteBatch(connection);
            writeBatch = batch;

            if (!beginConsumerTransaction(writeBatch)) {
                deferConsumerRetry();
                return -1L;
            }

            BatchPreflight preflight = BatchPreflight.collect(writeBatch, batchData, users, consumerObject);
            previousLockUpdate = lastLockUpdate;
            updateLockTable(writeBatch, (lastRun ? 0 : 1));
            lockUpdatePending = lastLockUpdate != previousLockUpdate;
            boolean separatePreflight = preflight.wroteUsers() || lockUpdatePending;
            if (separatePreflight) {
                CommitResult preflightCommit = commitChecked(writeBatch);
                if (preflightCommit.outcome != TransactionOutcome.COMMITTED) {
                    failConsumerBatch(processId, consumerData, batchData, users, consumerObject, 0, 0);
                    return -1L;
                }
                lockUpdatePending = false;
            }

            preflight.loadIdentities(connection, entitySpawnIdentities);

            // An empty preflight already has a usable transaction.
            if (separatePreflight && !beginConsumerTransaction(writeBatch)) {
                deferConsumerRetry();
                return -1L;
            }
            entitySpawnUpdates = preflight.hasUpdates() ? writeBatch.entitySpawnUpdates() : null;
            if (entitySpawnUpdates != null) {
                preflight.prefetchRemaining(entitySpawnUpdates, -1);
            }
            processingStarted = true;
            int subbatchLimit = BatchCommitPolicy.retryLimit(processId);
            int subbatchEventCount = 0;
            for (int i = 0; i < consumerDataSize; i++) {
                Object[] data = batchData.get(i);
                if (data != null) {
                    AuditEvent event;
                    int id;
                    int action;
                    Material blockType;
                    int blockData;
                    Material replaceType;
                    int replaceData;
                    int forceData;
                    try {
                        id = (int) data[0];
                        event = AuditEvent.fromRow(data);
                        action = event.action();
                        blockType = event.type();
                        blockData = event.data();
                        replaceType = event.replacedType();
                        replaceData = event.replacedData();
                        forceData = event.value();
                    }
                    catch (EventPreparationException e) {
                        throw e;
                    }
                    catch (Exception e) {
                        throw new EventPreparationException(preparationEntry(data), e);
                    }

                    subbatchEventCount++;
                    Object payload;
                    String[] userData;
                    boolean processEntry;
                    String user = null;
                    Object object = null;
                    try {
                        payload = consumerObject.get(id);
                        userData = users.get(id);
                        processEntry = userData != null && payload != null;
                        if (processEntry) {
                            user = userData[0];
                            object = QueuePayload.primary(payload);
                        }
                    }
                    catch (EventPreparationException e) {
                        throw e;
                    }
                    catch (Exception e) {
                        throw new EventPreparationException(preparationEntry(data), e);
                    }

                    if (processEntry) {
                        try {
                            switch (action) {
                                case Process.BLOCK_BREAK:
                                    BlockBreakProcess.process(writeBatch, writeBatch, i, processId, id, blockType, blockData, replaceType, forceData, user, object, event.blockData());
                                    break;
                                case Process.BLOCK_PLACE:
                                    Object placeDetail = QueuePayload.detail(payload);
                                    if (placeDetail instanceof String) {
                                        BlockPlaceProcess.process(writeBatch, writeBatch, i, blockType, blockData, replaceType, replaceData, forceData, user, object, event.blockData(), event.extra(), (String) placeDetail);
                                    }
                                    else {
                                        BlockPlaceProcess.process(writeBatch, writeBatch, i, blockType, blockData, replaceType, replaceData, forceData, user, object, event.blockData(), event.extra());
                                    }
                                    break;
                                case Process.SIGN_TEXT:
                                    PayloadWriter.sign(writeBatch, i, user, object, QueuePayload.detail(payload), event);
                                    break;
                                case Process.CONTAINER_BREAK:
                                    ContainerBreakProcess.process(writeBatch, i, processId, id, blockType, user, object);
                                    break;
                                case Process.PLAYER_INTERACTION:
                                    PlayerInteractionProcess.process(writeBatch, i, user, object, blockType, event.blockData());
                                    break;
                                case Process.CONTAINER_TRANSACTION:
                                    ContainerTransactionProcess.process(writeBatch, writeBatch, i, processId, id, blockType, forceData, user, object);
                                    break;
                                case Process.ENTITY_CONTAINER_TRANSACTION:
                                    EntityContainerTransaction transaction = (EntityContainerTransaction) object;
                                    EntitySpawnIdentity identity = entitySpawnIdentities.get(transaction.getEntityUuid());
                                    ContainerTransactionProcess.EntityProcessResult entityContainerResult;
                                    try {
                                        entityContainerResult = ContainerTransactionProcess.processEntity(writeBatch, i, user, transaction, identity);
                                    }
                                    catch (Exception e) {
                                        pendingEntityContainerTransactions.add(new PendingEntityContainerTransaction(user, transaction, false, true));
                                        throw e;
                                    }
                                    if (entityContainerResult == null) {
                                        pendingEntityContainerTransactions.add(new PendingEntityContainerTransaction(user, transaction, false, true));
                                    }
                                    else {
                                        entitySpawnIdentities.put(transaction.getEntityUuid(), entityContainerResult.identity);
                                        if (entityContainerResult.createdIdentity) {
                                            promotedEntityIdentities.add(transaction.getEntityUuid());
                                        }
                                        if (transaction.hasIdentityPromotion()) {
                                            pendingEntityContainerTransactions.add(new PendingEntityContainerTransaction(user, transaction, entityContainerResult.identityActive, false));
                                        }
                                    }
                                    break;
                                case Process.ENTITY_INTERACTION:
                                    EntityInteraction interaction = (EntityInteraction) object;
                                    EntityInteractionLogger.LogContext logContext = EntityInteractionLogger.prepare(user, interaction);
                                    if (logContext == null) {
                                        EntitySpawnSession.applyCommit(trackingSession, () -> cancelEntityInteractionPromotion(interaction));
                                        break;
                                    }

                                    EntitySpawnIdentity existingIdentity = entitySpawnIdentities.get(interaction.getEntityUuid());
                                    EntitySpawnIdentity[] loggedIdentity = { existingIdentity };
                                    boolean[] identityActive = new boolean[1];
                                    try {
                                        logEntityInteraction(writeBatch, interaction, logContext, loggedIdentity, identityActive);
                                    }
                                    catch (Exception e) {
                                        pendingEntityInteractions.add(new PendingEntityInteraction(user, interaction, false, true));
                                        throw e;
                                    }

                                    entitySpawnIdentities.put(interaction.getEntityUuid(), loggedIdentity[0]);
                                    pendingEntityInteractions.add(new PendingEntityInteraction(user, interaction, identityActive[0], false));
                                    if (existingIdentity == null) {
                                        promotedEntityIdentities.add(interaction.getEntityUuid());
                                    }
                                    if (identityActive[0]) {
                                        pendingEntityIdentityConfirmations.put(interaction.getEntityUuid(), interaction.getCurrentLocation());
                                        if (entitySpawnUpdates != null) {
                                            entitySpawnUpdates.identityFound(interaction.getEntityUuid());
                                        }
                                    }
                                    break;
                                case Process.ITEM_TRANSACTION:
                                    long itemResult = ItemTransactionProcess.process(writeBatch, i, processId, data, user, object, lastRun);
                                    if (itemResult > 0L) {
                                        earliestDeferredReadyAtMillis = Math.min(earliestDeferredReadyAtMillis, itemResult);
                                    }
                                    else if (itemResult == 0L) {
                                        hasNonDeferredWork = true;
                                    }
                                    break;
                                case Process.STRUCTURE_GROWTH:
                                    StructureGrowthProcess.process(statement, writeBatch, i, processId, id, user, object, forceData);
                                    break;
                                case Process.ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.BLOCK);
                                    break;
                                case Process.SIGN_ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.SIGN);
                                    break;
                                case Process.CONTAINER_ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.CONTAINER);
                                    break;
                                case Process.INVENTORY_ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.INVENTORY_ITEM);
                                    break;
                                case Process.INVENTORY_CONTAINER_ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.INVENTORY_CONTAINER);
                                    break;
                                case Process.BLOCK_INVENTORY_ROLLBACK_UPDATE:
                                    RollbackUpdateProcess.process(writeBatch, processId, id, forceData, RollbackUpdateTargets.BLOCK_INVENTORY);
                                    break;
                                case Process.ENTITY_CONTAINER_ROLLBACK_UPDATE:
                                    List<Object[]> entityContainerRows = QueuePayload.detail(payload);
                                    if (entityContainerRows != null) {
                                        try {
                                            writeBatch.executeAtomically("entity_container_rollback", () -> RollbackUpdateProcess.processChecked(batch, entityContainerRows, forceData, RollbackUpdateTargets.ENTITY_CONTAINER, blockData == 1));
                                            pendingEntityContainerRollbacks.add(new EntityContainerRollbackRetry(user, object instanceof Location ? (Location) object : null, entityContainerRows, forceData, blockData == 1, false));
                                        }
                                        catch (Exception e) {
                                            pendingEntityContainerRollbacks.add(new EntityContainerRollbackRetry(user, object instanceof Location ? (Location) object : null, entityContainerRows, forceData, blockData == 1, true));
                                            throw e;
                                        }
                                    }
                                    break;
                                case Process.ENTITY_CONTAINER_TRANSITION_UPDATE:
                                    EntityContainerRollbackUpdate containerUpdate = (EntityContainerRollbackUpdate) object;
                                    entitySpawnUpdates.applyCombined(containerUpdate, () -> RollbackUpdateProcess.processChecked(batch, containerUpdate.getRows(), containerUpdate.getRollbackType(), RollbackUpdateTargets.ENTITY_CONTAINER, containerUpdate.isInventoryRollback()));
                                    break;
                                case Process.WORLD_INSERT:
                                    ConfigHandler.insertQueuedIdentifier(writeBatch, statement, ReferenceKind.WORLD, i, object, forceData);
                                    break;
                                case Process.SIGN_UPDATE:
                                    SignUpdateProcess.process(connection, object, replaceData, blockData, forceData);
                                    break;
                                case Process.SKULL_UPDATE:
                                    SkullUpdateProcess.process(statement, object, forceData);
                                    break;
                                case Process.PLAYER_CHAT:
                                    PayloadWriter.message(writeBatch, i, object, user, QueuePayload.detail(payload), false);
                                    break;
                                case Process.PLAYER_COMMAND:
                                    PayloadWriter.message(writeBatch, i, object, user, QueuePayload.detail(payload), true);
                                    break;
                                case Process.PLAYER_LOGIN:
                                    PlayerLoginProcess.process(writeBatch, i, processId, id, object, blockData, replaceData, forceData, user);
                                    break;
                                case Process.PLAYER_LOGOUT:
                                    PlayerLogoutProcess.process(writeBatch, i, object, forceData, user);
                                    break;
                                case Process.ENTITY_KILL:
                                    PayloadWriter.entityKill(writeBatch, i, user, object, QueuePayload.detail(payload));
                                    break;
                                case Process.ENTITY_SPAWN:
                                    PayloadWriter.spawn(statement, object, forceData);
                                    break;
                                case Process.NATURAL_BLOCK_BREAK:
                                    String deferredArtName = event.extra();
                                    if (deferredArtName != null) {
                                        NaturalBlockBreakProcess.process(statement, writeBatch, i, processId, id, user, object, blockType, blockData, event.blockData(), deferredArtName);
                                    }
                                    else {
                                        NaturalBlockBreakProcess.process(statement, writeBatch, i, processId, id, user, object, blockType, blockData, event.blockData());
                                    }
                                    break;
                                case Process.MATERIAL_INSERT:
                                    ConfigHandler.insertQueuedIdentifier(writeBatch, statement, ReferenceKind.MATERIAL, i, object, forceData);
                                    break;
                                case Process.ART_INSERT:
                                    ConfigHandler.insertQueuedIdentifier(writeBatch, statement, ReferenceKind.ART, i, object, forceData);
                                    break;
                                case Process.ENTITY_INSERT:
                                    ConfigHandler.insertQueuedIdentifier(writeBatch, statement, ReferenceKind.ENTITY, i, object, forceData);
                                    break;
                                case Process.PLAYER_KILL:
                                    PayloadWriter.playerKill(writeBatch, i, user, object);
                                    break;
                                case Process.BLOCKDATA_INSERT:
                                    ConfigHandler.insertQueuedIdentifier(writeBatch, statement, ReferenceKind.BLOCK_DATA, i, object, forceData);
                                    break;
                                case Process.ENTITY_SPAWN_LOG:
                                    if (!(object instanceof EntitySpawnData)) {
                                        break;
                                    }
                                    EntitySpawnData spawnData = (EntitySpawnData) object;
                                    EntitySpawnIdentity existingSpawnIdentity = entitySpawnIdentities.get(spawnData.getUuid());
                                    EntitySpawnIdentity spawnIdentity;
                                    try {
                                        spawnIdentity = EntitySpawnLogProcess.process(writeBatch, spawnData, user, existingSpawnIdentity);
                                    }
                                    catch (Exception e) {
                                        pendingEntitySpawnLogs.add(new PendingEntitySpawnLog(user, spawnData, false, true));
                                        throw e;
                                    }
                                    if (spawnIdentity != null) {
                                        entitySpawnIdentities.put(spawnData.getUuid(), spawnIdentity);
                                        if (existingSpawnIdentity == null) {
                                            pendingEntitySpawnLogs.add(new PendingEntitySpawnLog(user, spawnData, true, false));
                                            if (entitySpawnUpdates != null) {
                                                entitySpawnUpdates.identityFound(spawnData.getUuid());
                                            }
                                        }
                                    }
                                    else if (existingSpawnIdentity == null) {
                                        pendingEntitySpawnLogs.add(new PendingEntitySpawnLog(user, spawnData, false, false));
                                    }
                                    break;
                                case Process.ENTITY_SPAWN_UPDATE:
                                    if (object instanceof EntitySpawnData) {
                                        EntitySpawnData update = (EntitySpawnData) object;
                                        invalidateEntityInteractionIdentityConfirmation(update, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations);
                                        if (update.getPreviousUuid() != null) {
                                            EntitySpawnIdentity previousIdentity = entitySpawnIdentities.get(update.getPreviousUuid());
                                            if (previousIdentity != null) {
                                                entitySpawnIdentities.putIfAbsent(update.getUuid(), previousIdentity);
                                            }
                                        }
                                        EntitySpawnIdentity createdIdentity = entitySpawnUpdates.apply(update);
                                        if (createdIdentity != null) {
                                            entitySpawnIdentities.put(createdIdentity.getUuid(), createdIdentity);
                                            promotedEntityIdentities.add(createdIdentity.getUuid());
                                        }
                                    }
                                    break;
                            }
                            if (action != Process.ITEM_TRANSACTION) {
                                hasNonDeferredWork = true;
                            }
                        }
                        catch (EventPreparationException e) {
                            throw e;
                        }
                        catch (Exception e) {
                            Throwable deferredFailure = writeBatch.getDeferredFlushFailure();
                            if (deferredFailure != null) {
                                CommitResult commitResult = failDeferredFlushSubbatch(processId, writeBatch, batchData, processedThrough, i + 1, deferredFailure);
                                completeTransactionState(entitySpawnUpdates, pendingEntityContainerTransactions, pendingEntityContainerRollbacks, pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, pendingEntitySpawnLogs, commitResult.outcome, trackingSession);
                                completeFailedSubbatch(processId, consumerData, batchData, users, consumerObject, processedThrough, i + 1, commitResult, trackingSession);
                                return -1L;
                            }
                            throw new EventPreparationException(preparationEntry(data), e);
                        }
                    }

                    // Commit full or interrupted batches before continuing.
                    boolean interrupted = Consumer.interrupt;
                    boolean subbatchLimitReached = subbatchLimit > 0 && subbatchEventCount >= subbatchLimit && i + 1 < consumerDataSize;
                    boolean batchLimitReached = writeBatch.shouldCommit() || subbatchLimitReached;
                    if (interrupted || batchLimitReached) {
                        CommitResult commitResult = commitSubbatch(processId, writeBatch, batchData, processedThrough, i + 1);
                        if (commitResult.outcome == TransactionOutcome.COMMITTED) {
                            lockUpdatePending = false;
                            processedThrough = i + 1;
                            subbatchEventCount = 0;
                        }
                        completeTransactionState(entitySpawnUpdates, pendingEntityContainerTransactions, pendingEntityContainerRollbacks, pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, pendingEntitySpawnLogs, commitResult.outcome, trackingSession);
                        if (commitResult.outcome != TransactionOutcome.COMMITTED) {
                            completeFailedSubbatch(processId, consumerData, batchData, users, consumerObject, processedThrough, i + 1, commitResult, trackingSession);
                            return -1L;
                        }
                        int continuationDelay = interrupted ? consumerDelay(true, true) : 0;
                        if (continuationDelay > 0) {
                            try {
                                Thread.sleep(continuationDelay);
                            }
                            catch (InterruptedException exception) {
                                Thread.currentThread().interrupt();
                                retryConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough);
                                return -1L;
                            }
                        }
                        if (!beginConsumerTransaction(writeBatch)) {
                            retryConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough);
                            return -1L;
                        }
                        if (entitySpawnUpdates != null) {
                            preflight.prefetchRemaining(entitySpawnUpdates, i);
                        }
                    }

                    // If database connection goes missing, abort and roll back the transaction
                    if (statement.isClosed()) {
                        throw new IllegalStateException("Database connection closed during consumer processing");
                    }
                }
                currentConsumerSize--;
            }

            // commit data to database
            CommitResult commitResult = commitSubbatch(processId, writeBatch, batchData, processedThrough, consumerDataSize);
            if (commitResult.outcome == TransactionOutcome.COMMITTED) {
                lockUpdatePending = false;
                processedThrough = consumerDataSize;
            }
            completeTransactionState(entitySpawnUpdates, pendingEntityContainerTransactions, pendingEntityContainerRollbacks, pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, pendingEntitySpawnLogs, commitResult.outcome, trackingSession);
            if (commitResult.outcome != TransactionOutcome.COMMITTED) {
                completeFailedSubbatch(processId, consumerData, batchData, users, consumerObject, processedThrough, consumerDataSize, commitResult, trackingSession);
                return -1L;
            }
            consumerDataCleared = clearConsumerData(processId, consumerData, batchData, users, consumerObject, consumerDataSize);
            BatchCommitPolicy.finished(processId);
        }
        catch (Exception e) {
            if (Database.isLockOwnershipFailure(e)) {
                Consumer.haltPersistence();
            }
            if (writeBatch != null && Consumer.transacting) {
                writeBatch.rollback();
            }
            if (processingStarted && !consumerDataCleared && consumerData != null && users != null && consumerObject != null) {
                try {
                    completeTransactionState(entitySpawnUpdates, pendingEntityContainerTransactions, pendingEntityContainerRollbacks, pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, pendingEntitySpawnLogs, TransactionOutcome.RETAINED, trackingSession);
                    consumerDataCleared = discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, processedThrough);
                }
                catch (Exception cleanupException) {
                    e.addSuppressed(cleanupException);
                }
            }
            EventPreparationException preparation = EventPreparationException.find(e);
            Object failedEntry = preparation != null ? preparation.entry() : null;
            Object[] failedEvent = failedEntry instanceof ConsumerRecord
                    ? ((ConsumerRecord) failedEntry).data()
                    : (failedEntry instanceof Object[] ? (Object[]) failedEntry : null);
            UUID failedToken = failedEntry instanceof BatchEntry
                    ? ((BatchEntry) failedEntry).storageToken()
                    : resolveStorageToken(failedEvent);
            if (!Consumer.isPersistenceHalted()
                    && !Database.isLockOwnershipFailure(e)
                    && failedEvent != null && failedToken != null
                    && EventPreparationException.shouldLimitRetries(e, ConfigHandler.databaseType)
                    && eventFailures.merge(failedToken, 1, Integer::sum) >= MAX_EVENT_FAILURES) {
                try {
                    consumerDataCleared = discardFailedConsumerData(processId, consumerData, users, consumerObject, failedEvent, e, trackingSession);
                    ErrorReporter.report(new IllegalStateException("Dropped consumer record after " + MAX_EVENT_FAILURES + " failed attempts", e));
                }
                catch (Exception cleanupException) {
                    e.addSuppressed(cleanupException);
                }
            }
            Database.reportDatabaseFailure(e);
        }
        finally {
            exitConsumerWriteScope();
            if (lockUpdatePending) {
                lastLockUpdate = previousLockUpdate;
            }
            if (statement != null) {
                try {
                    statement.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (writeBatch != null) {
                try {
                    writeBatch.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (connection != null) {
                try {
                    connection.close();
                }
                catch (Exception e) {
                    Database.reportDatabaseFailure(e);
                }
            }
            if (pauseClaimed) {
                Consumer.releaseOperationPause();
            }
        }
        TransactionOutcome cleanupOutcome = TransactionOutcome.RETRY;
        completeEntityInteractions(pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, cleanupOutcome, trackingSession);
        completeEntitySpawnLogs(pendingEntitySpawnLogs, cleanupOutcome, trackingSession);

        if (consumerDataCleared) {
            currentConsumerSize = 0;
            resetConsumerBufferState(processId, consumerData);
            if (earliestDeferredReadyAtMillis != Long.MAX_VALUE && !hasNonDeferredWork) {
                return earliestDeferredReadyAtMillis;
            }
        }
        else if (!Consumer.isPersistenceHalted()) {
            deferConsumerRetry();
        }
        return -1L;
    }

    private static void retryEntityContainerTransaction(String user, EntityContainerTransaction transaction) {
        EntityContainerTransaction retry = transaction.retry();
        if (retry != null) {
            Queue.queueEntityContainerTransaction(user, retry);
        }
        else { // only print exception on development branch
            cancelEntityContainerPromotion(transaction);
            ErrorReporter.report(new IllegalStateException("Dropped entity container transaction without tracking row: " + transaction.getEntityUuid()), ConfigHandler.EDITION_BRANCH.contains("-dev"));
        }
    }

    private static void cancelEntityContainerPromotion(EntityContainerTransaction transaction) {
        if (transaction.hasIdentityPromotion()) {
            EntitySpawnTracking.cancelDatabaseIdentityPromotion(transaction.getEntityUuid(), transaction.getCurrentLocation());
        }
    }

    private static void retryEntityInteraction(String user, EntityInteraction interaction, long trackingSession) {
        EntityInteraction retry = interaction.retry();
        if (retry != null) {
            EntitySpawnSession.applyCommit(trackingSession, () -> Queue.queueEntityInteraction(user, retry));
        }
        else {
            EntitySpawnSession.applyCommit(trackingSession, () -> cancelEntityInteractionPromotion(interaction));
            ErrorReporter.report(new IllegalStateException("Dropped entity interaction after repeated persistence failures: " + interaction.getEntityUuid()), ConfigHandler.EDITION_BRANCH.contains("-dev"));
        }
    }

    private static void cancelEntityInteractionPromotion(EntityInteraction interaction) {
        if (interaction.hasIdentityPromotion()) {
            EntitySpawnTracking.cancelDatabaseIdentityPromotion(interaction.getEntityUuid(), interaction.getCurrentLocation());
        }
    }

    static void invalidateEntityInteractionIdentityConfirmation(EntitySpawnData data, Map<UUID, Location> identityConfirmations, Set<UUID> invalidatedIdentities) {
        if (data.getOperation() != EntitySpawnData.Operation.REMOVED || data.getUuid() == null) {
            return;
        }
        identityConfirmations.remove(data.getUuid());
        invalidatedIdentities.add(data.getUuid());
    }

    private static void completeEntityInteractions(List<PendingEntityInteraction> interactions, Map<UUID, Location> identityConfirmations, Set<UUID> invalidatedIdentities, Set<UUID> promotedIdentities, Map<UUID, EntitySpawnIdentity> identities, TransactionOutcome outcome) {
        completeEntityInteractions(interactions, identityConfirmations, invalidatedIdentities, promotedIdentities, identities, outcome, EntitySpawnSession.current());
    }

    private static void completeEntityInteractions(List<PendingEntityInteraction> interactions, Map<UUID, Location> identityConfirmations, Set<UUID> invalidatedIdentities, Set<UUID> promotedIdentities, Map<UUID, EntitySpawnIdentity> identities, TransactionOutcome outcome, long trackingSession) {
        if (outcome == TransactionOutcome.COMMITTED) {
            for (Map.Entry<UUID, Location> entry : identityConfirmations.entrySet()) {
                if (invalidatedIdentities.contains(entry.getKey())) {
                    continue;
                }
                try {
                    EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.confirmDatabaseIdentity(entry.getKey(), entry.getValue()));
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
            Set<UUID> clearedIdentities = new HashSet<>(invalidatedIdentities);
            for (PendingEntityInteraction pending : interactions) {
                if (!pending.retryRequired && !pending.identityActive) {
                    clearedIdentities.add(pending.interaction.getEntityUuid());
                }
            }
            for (UUID uuid : clearedIdentities) {
                try {
                    EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.clearTracking(uuid));
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
        else if (outcome == TransactionOutcome.DISCARDED) {
            Set<UUID> verifiedIdentities = new HashSet<>();
            for (PendingEntityInteraction pending : interactions) {
                if (pending.retryRequired) {
                    EntitySpawnSession.applyCommit(trackingSession, () -> cancelEntityInteractionPromotion(pending.interaction));
                    continue;
                }
                UUID uuid = pending.interaction.getEntityUuid();
                if (!verifiedIdentities.add(uuid)) {
                    continue;
                }
                try {
                    EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.verifyPendingDatabaseIdentity(uuid, pending.interaction.getCurrentLocation()));
                }
                catch (Exception e) {
                    verifiedIdentities.remove(uuid);
                    ErrorReporter.report(e);
                }
            }
            for (PendingEntityInteraction pending : interactions) {
                if (!pending.retryRequired && verifiedIdentities.contains(pending.interaction.getEntityUuid())) {
                    EntitySpawnSession.applyCommit(trackingSession, () -> cancelEntityInteractionPromotion(pending.interaction));
                }
            }
        }
        if (outcome == TransactionOutcome.COMMITTED || outcome == TransactionOutcome.RETRY) {
            for (PendingEntityInteraction pending : interactions) {
                if (outcome == TransactionOutcome.COMMITTED && !pending.retryRequired) {
                    continue;
                }
                try {
                    retryEntityInteraction(pending.user, pending.interaction, trackingSession);
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
        if (outcome != TransactionOutcome.COMMITTED) {
            for (UUID uuid : promotedIdentities) {
                identities.remove(uuid);
            }
        }
        interactions.clear();
        identityConfirmations.clear();
        invalidatedIdentities.clear();
        promotedIdentities.clear();
    }

    private static void retryEntityContainerRollbacks(List<EntityContainerRollbackRetry> updates, TransactionOutcome outcome) {
        if (outcome == TransactionOutcome.COMMITTED || outcome == TransactionOutcome.RETRY) {
            for (EntityContainerRollbackRetry update : updates) {
                if (outcome == TransactionOutcome.COMMITTED && !update.retryRequired) {
                    continue;
                }
                try {
                    Queue.queueEntityContainerRollbackUpdate(update.user, update.location, update.rows, update.rollbackType, update.inventoryRollback);
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
        updates.clear();
    }

    private static boolean beginConsumerTransaction(ConsumerWriteBatch batch) {
        try {
            batch.begin();
            return true;
        }
        catch (Exception e) {
            if (Database.isLockOwnershipFailure(e)) {
                Consumer.haltPersistence();
            }
            Database.reportDatabaseFailure(e);
            return false;
        }
    }

    private static void deferConsumerRetry() {
        currentConsumerSize = 0;
    }

    private static int resolveProcessId(ArrayList<Object[]> consumerData) {
        if (consumerData == null) {
            return -1;
        }
        for (int id = 0; id < 2; id++) {
            if (Consumer.consumer.get(id) == consumerData) {
                return id;
            }
        }
        return -1;
    }

    private static void resetConsumerBufferState(int processId, ArrayList<Object[]> consumerData) {
        synchronized (Queue.class) {
            if (consumerData != null && consumerData.isEmpty()) {
                synchronized (Consumer.consumer_id) {
                    Integer[] state = Consumer.consumer_id.get(processId);
                    if (state == null || state[1] == 0) {
                        Consumer.consumer_id.put(processId, new Integer[] { 0, 0 });
                    }
                }
            }
        }
    }

    private static int indexOfIdentity(List<Object[]> list, Object[] target) {
        for (int index = 0; index < list.size(); index++) {
            if (list.get(index) == target) {
                return index;
            }
        }
        return -1;
    }

    static void retryConsumerBatch(ArrayList<Object[]> consumerData, Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int processedThrough) {
        retryConsumerBatch(resolveProcessId(consumerData), consumerData, consumerData, users, consumerObject, processedThrough);
    }

    private static void retryConsumerBatch(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int processedThrough) {
        discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, processedThrough);
        deferConsumerRetry();
    }

    static void failConsumerBatch(ArrayList<Object[]> consumerData, Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int processedThrough, int discardThrough) {
        failConsumerBatch(resolveProcessId(consumerData), consumerData, consumerData, users, consumerObject, processedThrough, discardThrough);
    }

    private static void failConsumerBatch(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int processedThrough, int discardThrough) {
        int remainingDiscard = Math.max(0, discardThrough - processedThrough);
        discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, processedThrough);
        discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, remainingDiscard);
        deferConsumerRetry();
    }

    static void completeFailedConsumerBatch(ArrayList<Object[]> consumerData, Map<Integer, String[]> users,
            Map<Integer, Object> consumerObject, int processedThrough, int attemptedThrough, boolean retainAttemptedRows) {
        completeFailedConsumerBatch(resolveProcessId(consumerData), consumerData, consumerData, users, consumerObject, processedThrough, attemptedThrough, retainAttemptedRows);
    }

    private static void completeFailedConsumerBatch(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int processedThrough, int attemptedThrough, boolean retainAttemptedRows) {
        if (retainAttemptedRows) {
            retryConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough);
        }
        else {
            failConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough, attemptedThrough);
        }
    }

    private static boolean discardProcessedConsumerData(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int count) {
        synchronized (Queue.class) {
            int processed = Math.min(count, batchData.size());
            if (processed <= 0) {
                return consumerData.isEmpty();
            }
            if (batchData == consumerData) {
                releaseConsumerEntries(consumerData, batchData, users, consumerObject, 0, processed, false);
                consumerData.subList(0, processed).clear();
            }
            else {
                List<Object[]> removing = new ArrayList<>(batchData.subList(0, processed));
                releaseConsumerEntries(consumerData, batchData, users, consumerObject, 0, processed, false);
                batchData.subList(0, processed).clear();
                removeBatchEntriesFromConsumerData(consumerData, removing);
            }
            return consumerData.isEmpty();
        }
    }

    private static void removeBatchEntriesFromConsumerData(ArrayList<Object[]> consumerData, List<Object[]> removing) {
        int count = removing.size();
        if (count == 0 || consumerData.isEmpty()) {
            return;
        }
        if (consumerData.size() >= count) {
            boolean exactPrefixMatch = true;
            for (int index = 0; index < count; index++) {
                if (consumerData.get(index) != removing.get(index)) {
                    exactPrefixMatch = false;
                    break;
                }
            }
            if (exactPrefixMatch) {
                consumerData.subList(0, count).clear();
                return;
            }
        }
        for (int index = 0; index < count; index++) {
            Object[] target = removing.get(index);
            int consumerIndex = indexOfIdentity(consumerData, target);
            if (consumerIndex >= 0) {
                consumerData.remove(consumerIndex);
            }
        }
    }

    private static void releaseConsumerEntries(ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int fromIndex, int toIndex, boolean nullConsumerSlots) {
        for (int index = fromIndex; index < toIndex; index++) {
            Object[] data = batchData.get(index);
            if (data == null) {
                continue;
            }
            Integer id = (Integer) data[0];
            if ((int) data[1] == ITEM_TRANSACTION
                    && !ItemTransactionProcess.tryReleaseDeferred(data, users.get(id), QueuePayload.primary(consumerObject.get(id)))) {
                // Cleanup removes only the original prefix. Keep this row, payload and token
                // at the tail without replaying already committed neighbours.
                consumerData.add(data);
                continue;
            }
            UUID token = removeStorageToken(data);
            if (token != null) {
                eventFailures.remove(token);
                BatchCommitPolicy.forget(token);
            }
            discardConsumerData(users, consumerObject, id, (int) data[1]);
            if (batchData != consumerData) {
                batchData.set(index, null);
            }
            if (nullConsumerSlots) {
                if (batchData == consumerData) {
                    consumerData.set(index, null);
                }
                else if (index < consumerData.size() && consumerData.get(index) == data) {
                    consumerData.set(index, null);
                }
                else {
                    int consumerIndex = indexOfIdentity(consumerData, data);
                    if (consumerIndex >= 0) {
                        consumerData.set(consumerIndex, null);
                    }
                }
            }
        }
    }

    private static boolean discardFailedConsumerData(int processId, ArrayList<Object[]> consumerData, Map<Integer, String[]> users,
            Map<Integer, Object> consumerObject, Object[] failedEvent, Exception failure, long trackingSession) {
        int failedIndex;
        Set<Integer> failedIds;
        int action = failedEvent.length > 1 && failedEvent[1] instanceof Integer ? (int) failedEvent[1] : -1;
        Map<Integer, Object> primaryObjects = new LinkedHashMap<>();
        Map<Integer, String[]> failedUsers = new LinkedHashMap<>();
        boolean emptyAfterDiscard;
        synchronized (Queue.class) {
            failedIndex = indexOfIdentity(consumerData, failedEvent);
            if (failedIndex == -1) {
                return consumerData.isEmpty();
            }
            consumerData.remove(failedIndex);
            UUID token = removeStorageToken(failedEvent);
            if (token != null) {
                eventFailures.remove(token);
                BatchCommitPolicy.forget(token);
            }
            if (failedEvent.length > 0 && failedEvent[0] instanceof Integer) {
                failedIds = Collections.singleton((Integer) failedEvent[0]);
            }
            else {
                failedIds = new HashSet<>(users.keySet());
                failedIds.addAll(consumerObject.keySet());
                for (Object[] data : consumerData) {
                    if (data != null && data.length > 0 && data[0] instanceof Integer) {
                        failedIds.remove((Integer) data[0]);
                    }
                }
            }
            for (int id : failedIds) {
                primaryObjects.put(id, QueuePayload.primary(consumerObject.get(id)));
                failedUsers.put(id, users.get(id));
            }
            emptyAfterDiscard = consumerData.isEmpty();
        }
        for (int id : failedIds) {
            Object object = primaryObjects.get(id);
            try {
                String[] userData = failedUsers.get(id);
                if (object instanceof Location && userData != null && userData.length > 0 && userData[0] != null
                        && failedEvent.length > 6 && failedEvent[6] instanceof Integer) {
                    if (action == CONTAINER_TRANSACTION) {
                        Material type = failedEvent[2] instanceof Material ? (Material) failedEvent[2] : null;
                        ContainerTransactionProcess.discard(processId, failedIndex, type, (int) failedEvent[6], userData[0], (Location) object);
                    }
                    else if (action == ITEM_TRANSACTION) {
                        ItemTransactionProcess.discard((int) failedEvent[6], userData[0], (Location) object);
                    }
                }
                if (object instanceof EntityInteraction) {
                    EntitySpawnSession.applyCommit(trackingSession, () -> cancelEntityInteractionPromotion((EntityInteraction) object));
                }
                if (object instanceof EntityContainerTransaction) {
                    cancelEntityContainerPromotion((EntityContainerTransaction) object);
                }
                EntitySpawnData spawnData = BatchPreflight.getEntitySpawnUpdate(object);
                if (spawnData != null) {
                    int trackingRowId = spawnData.getTrackingRowId();
                    if (trackingRowId > 0) {
                        synchronized (Queue.class) {
                            if (!hasRetainedTrackingRow(consumerObject, failedIds, trackingRowId)) {
                                EntitySpawnRollbackHandler.releaseTrackingRow(trackingRowId);
                            }
                        }
                    }
                    if (spawnData.getOperation() == null) {
                        EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.reverifyDatabaseRow(spawnData.getUuid(), spawnData.getLocation()));
                    }
                    else if (spawnData.getOperation() == EntitySpawnData.Operation.VERIFY) {
                        EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.abandonDatabaseIdentityVerification(spawnData.getUuid(), spawnData.getVerificationEpoch()));
                    }
                }
            }
            catch (Exception cleanupException) {
                failure.addSuppressed(cleanupException);
            }
            finally {
                synchronized (Queue.class) {
                    discardConsumerData(users, consumerObject, id, action);
                    emptyAfterDiscard = consumerData.isEmpty();
                }
            }
        }
        return emptyAfterDiscard;
    }

    static Integer inventoryTransactionGeneration(int processId, Object[] data, int action, String loggingId) {
        if (data == null || data.length < 7 || !(data[0] instanceof Integer) || !(data[1] instanceof Integer)
                || (int) data[1] != action || !(data[6] instanceof Integer)) {
            return null;
        }
        int id = (int) data[0];
        String[] userData = Consumer.consumerUsers.get(processId).get(id);
        Object object = QueuePayload.primary(Consumer.consumerObjects.get(processId).get(id));
        if (userData == null || userData.length == 0 || userData[0] == null || !(object instanceof Location)) {
            return null;
        }
        Location location = (Location) object;
        if (action == CONTAINER_TRANSACTION && location.getWorld() == null) {
            return null;
        }
        Material type = data[2] instanceof Material ? (Material) data[2] : null;
        String candidate = action == CONTAINER_TRANSACTION ? HopperTransactionUtils.getLoggingId(userData[0], type, location)
                : ItemTransactionProcess.getLoggingId(userData[0], location);
        return loggingId.equals(candidate) ? (Integer) data[6] : null;
    }

    private static boolean hasRetainedTrackingRow(Map<Integer, Object> consumerObject, Set<Integer> failedIds, int trackingRowId) {
        for (Map.Entry<Integer, Object> entry : consumerObject.entrySet()) {
            if (!failedIds.contains(entry.getKey())) {
                EntitySpawnData data = BatchPreflight.getEntitySpawnUpdate(entry.getValue());
                if (data != null && data.getTrackingRowId() == trackingRowId) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void discardConsumerData(Map<Integer, String[]> users, Map<Integer, Object> consumerObject, Integer id, int action) {
        Object object = QueuePayload.primary(consumerObject.get(id));
        if (action == -1) {
            if (object instanceof EntityContainerRollbackUpdate) {
                action = ENTITY_CONTAINER_TRANSITION_UPDATE;
            }
            else if (object instanceof EntitySpawnData) {
                action = ENTITY_SPAWN_UPDATE;
            }
        }
        if (isRollbackPublication(action, object)) {
            Consumer.completeRollbackPublications(1);
        }
        users.remove(id);
        consumerObject.remove(id);
    }

    private static void completeFailedSubbatch(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject,
            int processedThrough, int attemptedThrough, CommitResult commitResult, long trackingSession) {
        if (commitResult.outcome == TransactionOutcome.RETAINED) {
            completeFailedConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough, attemptedThrough, true);
            return;
        }
        if (commitResult.isolatedPoisonEntry != null) {
            discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, processedThrough);
            Exception failure = commitResult.failure instanceof Exception
                    ? (Exception) commitResult.failure
                    : new IllegalStateException("Consumer transaction failed", commitResult.failure);
            discardFailedConsumerData(processId, consumerData, users, consumerObject, commitResult.isolatedPoisonEntry, failure, trackingSession);
            BatchCommitPolicy.finished(processId);
            deferConsumerRetry();
            return;
        }
        completeFailedConsumerBatch(processId, consumerData, batchData, users, consumerObject, processedThrough, attemptedThrough, false);
    }

    private static void logEntityInteraction(ConsumerWriteBatch batch,
            EntityInteraction interaction, EntityInteractionLogger.LogContext context,
            EntitySpawnIdentity[] identity, boolean[] active) throws Exception {
        batch.executeAtomically("entity_interaction_log", () -> {
            if (identity[0] == null) {
                identity[0] = EntitySpawnStatement.insertIdentity(batch, interaction.getTime(), interaction.getEntityUuid(), interaction.getOrigin(), interaction.getCurrentLocation());
            }
            active[0] = EntityInteractionLogger.log(batch, identity[0], interaction, context);
        });
    }

    private static boolean clearConsumerData(int processId, ArrayList<Object[]> consumerData, List<Object[]> batchData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, int count) {
        synchronized (Queue.class) {
            boolean empty = discardProcessedConsumerData(processId, consumerData, batchData, users, consumerObject, count);
            if (empty) {
                users.clear();
                consumerObject.clear();
            }
            return empty;
        }
    }

    private static void completeEntityContainerTransactions(List<PendingEntityContainerTransaction> transactions, TransactionOutcome outcome) {
        if (outcome == TransactionOutcome.COMMITTED) {
            confirmEntityContainerPromotions(transactions);
        }
        else if (outcome == TransactionOutcome.DISCARDED) {
            verifyEntityContainerPromotions(transactions);
        }
        if (outcome == TransactionOutcome.COMMITTED || outcome == TransactionOutcome.RETRY) {
            retryEntityContainerTransactions(transactions, outcome);
        }
        transactions.clear();
    }

    private static void confirmEntityContainerPromotions(List<PendingEntityContainerTransaction> transactions) {
        for (PendingEntityContainerTransaction pending : transactions) {
            if (pending.retryRequired || !pending.transaction.hasIdentityPromotion()) {
                continue;
            }
            try {
                if (pending.identityActive) {
                    EntitySpawnTracking.confirmDatabaseIdentity(pending.transaction.getEntityUuid(), pending.transaction.getCurrentLocation());
                }
                else {
                    EntitySpawnTracking.clearTracking(pending.transaction.getEntityUuid());
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private static void verifyEntityContainerPromotions(List<PendingEntityContainerTransaction> transactions) {
        Set<UUID> verifiedIdentities = new HashSet<>();
        for (PendingEntityContainerTransaction pending : transactions) {
            if (!pending.transaction.hasIdentityPromotion() || !verifiedIdentities.add(pending.transaction.getEntityUuid())) {
                continue;
            }
            try {
                EntitySpawnTracking.verifyPendingDatabaseIdentity(pending.transaction.getEntityUuid(), pending.transaction.getCurrentLocation());
            }
            catch (Exception e) {
                verifiedIdentities.remove(pending.transaction.getEntityUuid());
                ErrorReporter.report(e);
            }
        }
        for (PendingEntityContainerTransaction pending : transactions) {
            try {
                cancelEntityContainerPromotion(pending.transaction);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private static void retryEntityContainerTransactions(List<PendingEntityContainerTransaction> transactions, TransactionOutcome outcome) {
        for (PendingEntityContainerTransaction pending : transactions) {
            if (outcome == TransactionOutcome.COMMITTED && !pending.retryRequired) {
                continue;
            }
            try {
                retryEntityContainerTransaction(pending.user, pending.transaction);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    private static void completeEntitySpawnLogs(List<PendingEntitySpawnLog> pendingEntitySpawnLogs, TransactionOutcome outcome) {
        completeEntitySpawnLogs(pendingEntitySpawnLogs, outcome, EntitySpawnSession.current());
    }

    private static void completeEntitySpawnLogs(List<PendingEntitySpawnLog> pendingEntitySpawnLogs, TransactionOutcome outcome, long trackingSession) {
        for (PendingEntitySpawnLog pending : pendingEntitySpawnLogs) {
            EntitySpawnData spawnData = pending.data;
            if (outcome == TransactionOutcome.COMMITTED) {
                if (pending.retryRequired) {
                    retryEntitySpawnLog(pending, trackingSession);
                }
                else {
                    try {
                        if (pending.confirmIdentity) {
                            EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.confirmDatabaseIdentity(spawnData.getUuid(), spawnData.getLocation()));
                        }
                        else {
                            EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.clearTracking(spawnData.getUuid()));
                        }
                    }
                    catch (Exception e) {
                        ErrorReporter.report(e);
                    }
                }
            }
            else if (outcome != TransactionOutcome.RETAINED) {
                try {
                    EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.reverifyDatabaseRow(spawnData.getUuid(), spawnData.getLocation()));
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
        pendingEntitySpawnLogs.clear();
    }

    private static void retryEntitySpawnLog(PendingEntitySpawnLog pending, long trackingSession) {
        EntitySpawnData spawnData = pending.data;
        try {
            EntitySpawnData retry = spawnData.retryLog();
            if (retry != null) {
                EntitySpawnSession.applyCommit(trackingSession, () -> Queue.queueEntitySpawnLog(pending.user, retry));
            }
            else {
                EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.clearTracking(spawnData.getUuid()));
                ErrorReporter.report(new IllegalStateException("Dropped entity spawn log after repeated persistence failures: " + spawnData.getUuid()), ConfigHandler.EDITION_BRANCH.contains("-dev"));
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static void completeTransactionState(ConsumerEntitySpawnUpdates entitySpawnUpdates, List<PendingEntityContainerTransaction> pendingEntityContainerTransactions, List<EntityContainerRollbackRetry> pendingEntityContainerRollbacks, List<PendingEntityInteraction> pendingEntityInteractions, Map<UUID, Location> pendingEntityIdentityConfirmations, Set<UUID> invalidatedEntityIdentityConfirmations, Set<UUID> promotedEntityIdentities, Map<UUID, EntitySpawnIdentity> entitySpawnIdentities, List<PendingEntitySpawnLog> pendingEntitySpawnLogs, TransactionOutcome outcome, long trackingSession) {
        try {
            if (entitySpawnUpdates != null) {
                if (outcome == TransactionOutcome.RETAINED) {
                    entitySpawnUpdates.afterRetain();
                }
                else if (outcome == TransactionOutcome.DISCARDED) {
                    entitySpawnUpdates.afterDiscard();
                }
                else {
                    entitySpawnUpdates.afterCommit(outcome == TransactionOutcome.COMMITTED);
                }
            }
        }
        finally {
            try {
                EntitySpawnSession.applyCommit(trackingSession, () -> completeEntityContainerTransactions(pendingEntityContainerTransactions, outcome));
            }
            finally {
                try {
                    retryEntityContainerRollbacks(pendingEntityContainerRollbacks, outcome);
                }
                finally {
                    try {
                        completeEntityInteractions(pendingEntityInteractions, pendingEntityIdentityConfirmations, invalidatedEntityIdentityConfirmations, promotedEntityIdentities, entitySpawnIdentities, outcome, trackingSession);
                    }
                    finally {
                        completeEntitySpawnLogs(pendingEntitySpawnLogs, outcome, trackingSession);
                    }
                }
            }
        }
    }

    private static final class PendingEntityContainerTransaction {

        private final String user;
        private final EntityContainerTransaction transaction;
        private final boolean identityActive;
        private final boolean retryRequired;

        private PendingEntityContainerTransaction(String user, EntityContainerTransaction transaction, boolean identityActive, boolean retryRequired) {
            this.user = user;
            this.transaction = transaction;
            this.identityActive = identityActive;
            this.retryRequired = retryRequired;
        }
    }

    private static final class EntityContainerRollbackRetry {

        private final String user;
        private final Location location;
        private final List<Object[]> rows;
        private final int rollbackType;
        private final boolean inventoryRollback;
        private final boolean retryRequired;

        private EntityContainerRollbackRetry(String user, Location location, List<Object[]> rows, int rollbackType, boolean inventoryRollback, boolean retryRequired) {
            this.user = user;
            this.location = location == null ? null : location.clone();
            this.rows = new ArrayList<>(rows.size());
            for (Object[] row : rows) {
                if (row != null && row.length > 9 && row[0] instanceof Long && row[9] instanceof Integer) {
                    Object[] copy = new Object[10];
                    copy[0] = row[0];
                    copy[1] = row[1];
                    copy[9] = row[9];
                    this.rows.add(copy);
                }
            }
            this.rollbackType = rollbackType;
            this.inventoryRollback = inventoryRollback;
            this.retryRequired = retryRequired;
        }
    }

    private static final class PendingEntitySpawnLog {

        private final String user;
        private final EntitySpawnData data;
        private final boolean confirmIdentity;
        private final boolean retryRequired;

        private PendingEntitySpawnLog(String user, EntitySpawnData data, boolean confirmIdentity, boolean retryRequired) {
            this.user = user;
            this.data = data;
            this.confirmIdentity = confirmIdentity;
            this.retryRequired = retryRequired;
        }
    }

    private static final class PendingEntityInteraction {

        private final String user;
        private final EntityInteraction interaction;
        private final boolean identityActive;
        private final boolean retryRequired;

        private PendingEntityInteraction(String user, EntityInteraction interaction, boolean identityActive, boolean retryRequired) {
            this.user = user;
            this.interaction = interaction;
            this.identityActive = identityActive;
            this.retryRequired = retryRequired;
        }
    }
}
