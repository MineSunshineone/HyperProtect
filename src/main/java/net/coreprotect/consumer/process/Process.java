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

import org.bukkit.Location;
import org.bukkit.Material;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.BatchEntry;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ConsumerRecord;
import net.coreprotect.consumer.ConsumerState;
import net.coreprotect.consumer.EventPreparationException;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.QueuePayload;
import net.coreprotect.database.ConsumerWriteBatch.ReferenceKind;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.rollback.EntitySpawnRollbackHandler;
import net.coreprotect.model.entity.EntityContainerRollbackUpdate;
import net.coreprotect.model.entity.EntityContainerTransaction;
import net.coreprotect.model.entity.EntityInteraction;
import net.coreprotect.model.entity.EntitySpawnData;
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

    /** Legacy observation only; lease callbacks retain the consumer they were created for. */
    public static volatile int lastLockUpdate = 0;
    private static final int MAX_EVENT_FAILURES = 3;
    private static final int DEFAULT_LOCK_UPDATE_INTERVAL_SECONDS = 15;

    public static int getCurrentConsumerSize() {
        return Consumer.buffers().processing;
    }

    public static boolean isConsumerWriteFailurePropagationActive() {
        return ConsumerState.active().inWriteScope();
    }

    protected static void resetPreparationFailures() {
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

    private static final Set<EntitySpawnData.Operation> ROLLBACK_SPAWN_OPERATIONS = Set.of(
            EntitySpawnData.Operation.ROLLBACK,
            EntitySpawnData.Operation.RESTORE,
            EntitySpawnData.Operation.KILL_ROLLBACK,
            EntitySpawnData.Operation.KILL_RESTORE,
            EntitySpawnData.Operation.COMPOSITE_ROLLBACK,
            EntitySpawnData.Operation.COMPOSITE_RESTORE,
            EntitySpawnData.Operation.CLAIM_RELEASE);

    public static boolean isRollbackPublication(int action, Object object) {
        if (isDirectRollbackUpdateAction(action)) {
            return true;
        }
        if (action != ENTITY_SPAWN_UPDATE || !(object instanceof EntitySpawnData spawnData)) {
            return false;
        }
        EntitySpawnData.Operation operation = spawnData.getOperation();
        return operation != null && ROLLBACK_SPAWN_OPERATIONS.contains(operation);
    }

    private static boolean isDirectRollbackUpdateAction(int action) {
        switch (action) {
            case ROLLBACK_UPDATE:
            case SIGN_ROLLBACK_UPDATE:
            case CONTAINER_ROLLBACK_UPDATE:
            case INVENTORY_ROLLBACK_UPDATE:
            case INVENTORY_CONTAINER_ROLLBACK_UPDATE:
            case BLOCK_INVENTORY_ROLLBACK_UPDATE:
            case ENTITY_CONTAINER_ROLLBACK_UPDATE:
            case ENTITY_CONTAINER_TRANSITION_UPDATE:
                return true;
            default:
                return false;
        }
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
            ConsumerState owner = ConsumerState.active();
            int timeSinceLastUpdate = unixTimestamp - owner.lastLockUpdate();
            if (timeSinceLastUpdate >= lockUpdateIntervalSeconds() || locked == 0) {
                batch.updateDatabaseLock(locked, unixTimestamp);
                owner.recordLockUpdate(unixTimestamp);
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
        ArrayList<Object[]> consumerData = Consumer.buffers().rows.get(processId);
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
        ConsumerAttemptState state = new ConsumerAttemptState(processId, lastRun, consumerData);
        state.owner.enterWriteScope();
        try {
            if (!openAttemptResources(state)) {
                return -1L;
            }
            int consumerDataSize = snapshotConsumerBatch(state);
            if (consumerDataSize == 0) {
                handleEmptyConsumerBatch(state);
                return -1L;
            }
            if (!prepareBatchPreflight(state)
                    || !processConsumerRows(state, consumerDataSize)
                    || !commitFinalSubbatch(state, consumerDataSize)) {
                return -1L;
            }
        }
        catch (Exception e) {
            handleConsumerAttemptException(state, e);
        }
        finally {
            cleanupAttemptResources(state);
        }
        return finalizeCompletedConsumerAttempt(state);
    }

    private static final class ConsumerAttemptState {
        private final int processId;
        private final ConsumerState owner = ConsumerState.active();
        private final ConsumerState.Buffers buffers = owner.buffers();
        private final boolean lastRun;
        private final ArrayList<Object[]> consumerData;
        private final EntityBatch entities = new EntityBatch();
        private Map<Integer, String[]> users = null;
        private Map<Integer, Object> consumerObject = null;
        private List<Object[]> batchData = Collections.emptyList();
        private BatchPreflight preflight = null;
        private ConsumerWriteBatch writeBatch = null;
        private Connection connection = null;
        private Statement statement = null;
        private boolean pauseClaimed = false;
        private boolean processingStarted = false;
        private boolean consumerDataCleared = false;
        private int previousLockUpdate = owner.lastLockUpdate();
        private boolean lockUpdatePending = false;
        private int processedThrough = 0;
        private long earliestDeferredReadyAtMillis = Long.MAX_VALUE;
        private boolean hasNonDeferredWork = false;

        private ConsumerAttemptState(int processId, boolean lastRun, ArrayList<Object[]> consumerData) {
            this.processId = processId;
            this.lastRun = lastRun;
            this.consumerData = consumerData;
        }
    }

    private static final class PreparedConsumerRow {
        private final int id;
        private final AuditEvent event;
        private final Object payload;
        private final boolean processEntry;
        private final String user;
        private final Object object;

        private PreparedConsumerRow(int id, AuditEvent event, Object payload, boolean processEntry, String user, Object object) {
            this.id = id;
            this.event = event;
            this.payload = payload;
            this.processEntry = processEntry;
            this.user = user;
            this.object = object;
        }

        private static PreparedConsumerRow prepare(ConsumerAttemptState state, Object[] data) {
            try {
                int id = (int) data[0];
                AuditEvent event = AuditEvent.fromRow(data);
                Object payload = state.consumerObject.get(id);
                String[] userData = state.users.get(id);
                boolean processEntry = userData != null && payload != null;
                String user = processEntry ? userData[0] : null;
                Object object = processEntry ? QueuePayload.primary(payload) : null;
                return new PreparedConsumerRow(id, event, payload, processEntry, user, object);
            }
            catch (EventPreparationException e) {
                throw e;
            }
            catch (Exception e) {
                throw new EventPreparationException(preparationEntry(data), e);
            }
        }
    }

    private static boolean openAttemptResources(ConsumerAttemptState state) throws Exception {
        state.connection = Database.getConnection(false, 500);
        if (state.connection == null) {
            return false;
        }
        state.pauseClaimed = state.owner.tryPause();
        if (!state.pauseClaimed) {
            return false;
        }
        state.statement = state.connection.createStatement();
        return true;
    }

    private static int snapshotConsumerBatch(ConsumerAttemptState state) {
        int consumerDataSize;
        synchronized (Queue.class) {
            state.users = state.buffers.users.get(state.processId);
            state.consumerObject = state.buffers.objects.get(state.processId);
            consumerDataSize = state.consumerData.size();
            state.batchData = consumerDataSize == 0 ? Collections.emptyList() : new ArrayList<>(state.consumerData);
        }
        state.buffers.processing = consumerDataSize;
        return consumerDataSize;
    }

    private static void handleEmptyConsumerBatch(ConsumerAttemptState state) throws Exception {
        boolean shouldUpdateIdleLock = ConfigHandler.databaseType == null || !shouldSkipDatabaseLockUpdate();
        if (shouldUpdateIdleLock) {
            state.writeBatch = Database.openConsumerWriteBatch(state.connection);
            if (!beginConsumerTransaction(state.writeBatch)) {
                deferConsumerRetry();
                return;
            }
            state.previousLockUpdate = state.owner.lastLockUpdate();
            updateLockTable(state.writeBatch, state.lastRun ? 0 : 1);
            state.lockUpdatePending = state.owner.lastLockUpdate() != state.previousLockUpdate;
            CommitResult lockCommit = commitChecked(state.writeBatch);
            if (lockCommit.outcome != TransactionOutcome.COMMITTED) {
                deferConsumerRetry();
                return;
            }
            state.lockUpdatePending = false;
        }
        resetConsumerBufferState(state.processId, state.consumerData);
    }

    private static boolean prepareBatchPreflight(ConsumerAttemptState state) throws Exception {
        state.writeBatch = Database.openConsumerWriteBatch(state.connection);
        if (!beginConsumerTransaction(state.writeBatch)) {
            deferConsumerRetry();
            return false;
        }
        state.preflight = BatchPreflight.collect(state.writeBatch, state.batchData, state.users, state.consumerObject);
        state.previousLockUpdate = state.owner.lastLockUpdate();
        updateLockTable(state.writeBatch, state.lastRun ? 0 : 1);
        state.lockUpdatePending = state.owner.lastLockUpdate() != state.previousLockUpdate;
        boolean separatePreflight = state.preflight.wroteUsers() || state.lockUpdatePending;
        if (separatePreflight) {
            CommitResult preflightCommit = commitChecked(state.writeBatch);
            if (preflightCommit.outcome != TransactionOutcome.COMMITTED) {
                failConsumerBatch(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, 0, 0);
                return false;
            }
            state.lockUpdatePending = false;
        }
        state.preflight.loadIdentities(state.connection, state.entities.identities);
        if (separatePreflight && !beginConsumerTransaction(state.writeBatch)) {
            deferConsumerRetry();
            return false;
        }
        state.entities.updates = state.preflight.hasUpdates() ? state.writeBatch.entitySpawnUpdates() : null;
        if (state.entities.updates != null) {
            state.preflight.prefetchRemaining(state.entities.updates, -1);
        }
        state.processingStarted = true;
        return true;
    }

    private static boolean processConsumerRows(ConsumerAttemptState state, int consumerDataSize) throws Exception {
        int subbatchLimit = BatchCommitPolicy.retryLimit(state.processId);
        int subbatchEventCount = 0;
        for (int i = 0; i < consumerDataSize; i++) {
            Object[] data = state.batchData.get(i);
            if (data != null) {
                PreparedConsumerRow row = PreparedConsumerRow.prepare(state, data);
                subbatchEventCount++;
                if (row.processEntry && !executeConsumerRowAction(state, i, data, row)) {
                    return false;
                }
                boolean interrupted = Consumer.interrupt;
                boolean batchLimitReached = isSubbatchLimitReached(state.writeBatch, i, consumerDataSize, subbatchLimit, subbatchEventCount);
                if (interrupted || batchLimitReached) {
                    if (!commitAndRestartIntermediateSubbatch(state, i, interrupted)) {
                        return false;
                    }
                    subbatchEventCount = 0;
                }
                if (state.statement.isClosed()) {
                    throw new IllegalStateException("Database connection closed during consumer processing");
                }
            }
            state.buffers.processing--;
        }
        return true;
    }

    private static boolean isSubbatchLimitReached(ConsumerWriteBatch writeBatch, int index, int consumerDataSize, int subbatchLimit, int subbatchEventCount) {
        boolean subbatchLimitReached = subbatchLimit > 0 && subbatchEventCount >= subbatchLimit && index + 1 < consumerDataSize;
        return writeBatch.shouldCommit() || subbatchLimitReached;
    }

    private static boolean executeConsumerRowAction(ConsumerAttemptState state, int index, Object[] rawData, PreparedConsumerRow row) {
        try {
            dispatchConsumerAction(state, index, rawData, row);
            return true;
        }
        catch (EventPreparationException e) {
            throw e;
        }
        catch (Exception e) {
            Throwable deferredFailure = state.writeBatch.getDeferredFlushFailure();
            if (deferredFailure != null) {
                handleDeferredFlushFailure(state, index + 1, deferredFailure);
                return false;
            }
            throw new EventPreparationException(preparationEntry(rawData), e);
        }
    }

    private static void handleDeferredFlushFailure(ConsumerAttemptState state, int attemptedThrough, Throwable deferredFailure) {
        CommitResult commitResult = failDeferredFlushSubbatch(state.processId, state.writeBatch, state.batchData, state.processedThrough, attemptedThrough, deferredFailure);
        state.entities.complete(commitResult.outcome);
        completeFailedSubbatch(state, attemptedThrough, commitResult);
    }

    private static void dispatchConsumerAction(ConsumerAttemptState state, int index, Object[] rawData, PreparedConsumerRow row) throws Exception {
        int action = row.event.action();
        if (!tryDispatchBlockOrWorldAction(state, index, row)
                && !tryDispatchContainerOrItemAction(state, index, rawData, row)
                && !tryDispatchPlayerAction(state, index, row)
                && !tryDispatchReferenceInsertAction(state, index, row)
                && !tryDispatchEntityAction(state, index, row)) {
            tryDispatchRollbackAction(state, row);
        }
        if (action != Process.ITEM_TRANSACTION) {
            state.hasNonDeferredWork = true;
        }
    }

    private static boolean tryDispatchBlockOrWorldAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        AuditEvent event = row.event;
        switch (event.action()) {
            case Process.BLOCK_BREAK:
                BlockBreakProcess.process(state.writeBatch, state.writeBatch, index, state.processId, row.id, event.type(), event.data(), event.replacedType(), event.value(), row.user, row.object, event.blockData());
                return true;
            case Process.BLOCK_PLACE:
                dispatchBlockPlaceAction(state, index, row);
                return true;
            case Process.SIGN_TEXT:
                PayloadWriter.sign(state.writeBatch, index, row.user, row.object, QueuePayload.detail(row.payload), event);
                return true;
            case Process.STRUCTURE_GROWTH:
                StructureGrowthProcess.process(state.statement, state.writeBatch, index, state.processId, row.id, row.user, row.object, event.value());
                return true;
            case Process.SIGN_UPDATE:
                SignUpdateProcess.process(state.connection, row.object, event.replacedData(), event.data(), event.value());
                return true;
            case Process.SKULL_UPDATE:
                SkullUpdateProcess.process(state.statement, row.object, event.value());
                return true;
            case Process.NATURAL_BLOCK_BREAK:
                dispatchNaturalBlockBreakAction(state, index, row);
                return true;
            default:
                return false;
        }
    }

    private static void dispatchBlockPlaceAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        AuditEvent event = row.event;
        Object placeDetail = QueuePayload.detail(row.payload);
        if (placeDetail instanceof String detailString) {
            BlockPlaceProcess.process(state.writeBatch, state.writeBatch, index, event.type(), event.data(), event.replacedType(), event.replacedData(), event.value(), row.user, row.object, event.blockData(), event.extra(), detailString);
        }
        else {
            BlockPlaceProcess.process(state.writeBatch, state.writeBatch, index, event.type(), event.data(), event.replacedType(), event.replacedData(), event.value(), row.user, row.object, event.blockData(), event.extra());
        }
    }

    private static void dispatchNaturalBlockBreakAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        AuditEvent event = row.event;
        String deferredArtName = event.extra();
        if (deferredArtName != null) {
            NaturalBlockBreakProcess.process(state.statement, state.writeBatch, index, state.processId, row.id, row.user, row.object, event.type(), event.data(), event.blockData(), deferredArtName);
        }
        else {
            NaturalBlockBreakProcess.process(state.statement, state.writeBatch, index, state.processId, row.id, row.user, row.object, event.type(), event.data(), event.blockData());
        }
    }

    private static boolean tryDispatchContainerOrItemAction(ConsumerAttemptState state, int index, Object[] rawData, PreparedConsumerRow row) throws Exception {
        AuditEvent event = row.event;
        switch (event.action()) {
            case Process.CONTAINER_BREAK:
                ContainerBreakProcess.process(state.writeBatch, index, state.processId, row.id, event.type(), row.user, row.object);
                return true;
            case Process.CONTAINER_TRANSACTION:
                ContainerTransactionProcess.process(state.writeBatch, state.writeBatch, index, state.processId, row.id, event.type(), event.value(), row.user, row.object);
                return true;
            case Process.ENTITY_CONTAINER_TRANSACTION:
                state.entities.container(state.writeBatch, index, row.user, (EntityContainerTransaction) row.object);
                return true;
            case Process.ITEM_TRANSACTION:
                processItemTransactionRow(state, index, rawData, row);
                return true;
            default:
                return false;
        }
    }

    private static void processItemTransactionRow(ConsumerAttemptState state, int index, Object[] rawData, PreparedConsumerRow row) throws Exception {
        long itemResult = ItemTransactionProcess.process(state.writeBatch, index, state.processId, rawData, row.user, row.object, state.lastRun);
        if (itemResult > 0L) {
            state.earliestDeferredReadyAtMillis = Math.min(state.earliestDeferredReadyAtMillis, itemResult);
        }
        else if (itemResult == 0L) {
            state.hasNonDeferredWork = true;
        }
    }

    private static boolean tryDispatchPlayerAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        AuditEvent event = row.event;
        switch (event.action()) {
            case Process.PLAYER_INTERACTION:
                PlayerInteractionProcess.process(state.writeBatch, index, row.user, row.object, event.type(), event.blockData());
                return true;
            case Process.PLAYER_CHAT:
                PayloadWriter.message(state.writeBatch, index, row.object, row.user, QueuePayload.detail(row.payload), false);
                return true;
            case Process.PLAYER_COMMAND:
                PayloadWriter.message(state.writeBatch, index, row.object, row.user, QueuePayload.detail(row.payload), true);
                return true;
            case Process.PLAYER_LOGIN:
                PlayerLoginProcess.process(state.writeBatch, index, state.processId, row.id, row.object, event.data(), event.replacedData(), event.value(), row.user);
                return true;
            case Process.PLAYER_LOGOUT:
                PlayerLogoutProcess.process(state.writeBatch, index, row.object, event.value(), row.user);
                return true;
            case Process.PLAYER_KILL:
                PayloadWriter.playerKill(state.writeBatch, index, row.user, row.object);
                return true;
            default:
                return false;
        }
    }

    private static boolean tryDispatchReferenceInsertAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        ReferenceKind kind = resolveReferenceInsertKind(row.event.action());
        if (kind == null) {
            return false;
        }
        ConfigHandler.insertQueuedIdentifier(state.writeBatch, state.statement, kind, index, row.object, row.event.value());
        return true;
    }

    private static ReferenceKind resolveReferenceInsertKind(int action) {
        switch (action) {
            case Process.WORLD_INSERT:
                return ReferenceKind.WORLD;
            case Process.MATERIAL_INSERT:
                return ReferenceKind.MATERIAL;
            case Process.ART_INSERT:
                return ReferenceKind.ART;
            case Process.ENTITY_INSERT:
                return ReferenceKind.ENTITY;
            case Process.BLOCKDATA_INSERT:
                return ReferenceKind.BLOCK_DATA;
            default:
                return null;
        }
    }

    private static boolean tryDispatchEntityAction(ConsumerAttemptState state, int index, PreparedConsumerRow row) throws Exception {
        switch (row.event.action()) {
            case Process.ENTITY_KILL:
                PayloadWriter.entityKill(state.writeBatch, index, row.user, row.object, QueuePayload.detail(row.payload));
                return true;
            case Process.ENTITY_SPAWN:
                PayloadWriter.spawn(state.statement, row.object, row.event.value());
                return true;
            case Process.ENTITY_INTERACTION:
                state.entities.interaction(state.writeBatch, row.user, (EntityInteraction) row.object);
                return true;
            case Process.ENTITY_SPAWN_LOG:
                state.entities.spawn(state.writeBatch, row.user, row.object);
                return true;
            case Process.ENTITY_SPAWN_UPDATE:
                state.entities.update(row.object);
                return true;
            default:
                return false;
        }
    }

    private static void tryDispatchRollbackAction(ConsumerAttemptState state, PreparedConsumerRow row) throws Exception {
        int action = row.event.action();
        int directTarget = resolveDirectRollbackTarget(action);
        if (directTarget >= 0) {
            RollbackUpdateProcess.process(state.writeBatch, state.processId, row.id, row.event.value(), directTarget);
            return;
        }
        if (action == Process.ENTITY_CONTAINER_ROLLBACK_UPDATE) {
            state.entities.rollback(state.writeBatch, row.user, row.object instanceof Location loc ? loc : null,
                    QueuePayload.detail(row.payload), row.event.value(), row.event.data() == 1);
        }
        else if (action == Process.ENTITY_CONTAINER_TRANSITION_UPDATE) {
            EntityContainerRollbackUpdate containerUpdate = (EntityContainerRollbackUpdate) row.object;
            ConsumerWriteBatch batch = state.writeBatch;
            state.entities.updates.applyCombined(containerUpdate, () -> RollbackUpdateProcess.processChecked(batch, containerUpdate.getRows(), containerUpdate.getRollbackType(), RollbackUpdateTargets.ENTITY_CONTAINER, containerUpdate.isInventoryRollback()));
        }
    }

    private static int resolveDirectRollbackTarget(int action) {
        switch (action) {
            case Process.ROLLBACK_UPDATE:
                return RollbackUpdateTargets.BLOCK;
            case Process.SIGN_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.SIGN;
            case Process.CONTAINER_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.CONTAINER;
            case Process.INVENTORY_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.INVENTORY_ITEM;
            case Process.INVENTORY_CONTAINER_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.INVENTORY_CONTAINER;
            case Process.BLOCK_INVENTORY_ROLLBACK_UPDATE:
                return RollbackUpdateTargets.BLOCK_INVENTORY;
            default:
                return -1;
        }
    }

    private static boolean commitAndRestartIntermediateSubbatch(ConsumerAttemptState state, int index, boolean interrupted) throws Exception {
        if (!commitRows(state, index + 1)) return false;
        if (!pauseForInterruptedSubbatch(state, interrupted)) {
            return false;
        }
        if (!beginConsumerTransaction(state.writeBatch)) {
            retryConsumerBatch(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, state.processedThrough);
            return false;
        }
        if (state.entities.updates != null) {
            state.preflight.prefetchRemaining(state.entities.updates, index);
        }
        return true;
    }

    private static boolean pauseForInterruptedSubbatch(ConsumerAttemptState state, boolean interrupted) {
        int continuationDelay = interrupted ? consumerDelay(true, true) : 0;
        if (continuationDelay <= 0) {
            return true;
        }
        try {
            Thread.sleep(continuationDelay);
            return true;
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            retryConsumerBatch(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, state.processedThrough);
            return false;
        }
    }

    private static boolean commitRows(ConsumerAttemptState state, int through) {
        CommitResult result = commitSubbatch(state.processId, state.writeBatch, state.batchData, state.processedThrough, through);
        boolean committed = result.outcome == TransactionOutcome.COMMITTED;
        if (committed) {
            state.lockUpdatePending = false;
            state.processedThrough = through;
        }
        state.entities.complete(result.outcome);
        if (!committed) completeFailedSubbatch(state, through, result);
        return committed;
    }

    private static boolean commitFinalSubbatch(ConsumerAttemptState state, int consumerDataSize) {
        if (!commitRows(state, consumerDataSize)) return false;
        state.consumerDataCleared = clearConsumerData(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, consumerDataSize);
        BatchCommitPolicy.finished(state.processId);
        return true;
    }

    private static void handleConsumerAttemptException(ConsumerAttemptState state, Exception e) {
        if (Database.isLockOwnershipFailure(e)) {
            Consumer.haltPersistence();
        }
        if (state.writeBatch != null && Database.isTransactionActive()) {
            state.writeBatch.rollback();
        }
        retainUncommittedAttemptData(state, e);
        discardPoisonRecordIfLimitReached(state, e);
        Database.reportDatabaseFailure(e);
    }

    private static void retainUncommittedAttemptData(ConsumerAttemptState state, Exception failure) {
        if (!state.processingStarted || state.consumerDataCleared || state.consumerData == null || state.users == null || state.consumerObject == null) {
            return;
        }
        try {
            state.entities.complete(TransactionOutcome.RETAINED);
            state.consumerDataCleared = discardProcessedConsumerData(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, state.processedThrough);
        }
        catch (Exception cleanupException) {
            failure.addSuppressed(cleanupException);
        }
    }

    private static void discardPoisonRecordIfLimitReached(ConsumerAttemptState state, Exception e) {
        EventPreparationException preparation = EventPreparationException.find(e);
        Object failedEntry = preparation != null ? preparation.entry() : null;
        Object[] failedEvent = extractFailedEventRow(failedEntry);
        UUID failedToken = extractFailedStorageToken(failedEntry, failedEvent);
        if (!shouldDiscardPoisonEvent(e, failedEvent, failedToken)) {
            return;
        }
        try {
            state.consumerDataCleared = discardFailedConsumerData(state.processId, state.consumerData, state.users, state.consumerObject, failedEvent, e, state.entities.session);
            ErrorReporter.report(new IllegalStateException("Dropped consumer record after " + MAX_EVENT_FAILURES + " failed attempts", e));
        }
        catch (Exception cleanupException) {
            e.addSuppressed(cleanupException);
        }
    }

    private static Object[] extractFailedEventRow(Object failedEntry) {
        if (failedEntry instanceof ConsumerRecord record) {
            return record.data();
        }
        return failedEntry instanceof Object[] row ? row : null;
    }

    private static UUID extractFailedStorageToken(Object failedEntry, Object[] failedEvent) {
        if (failedEntry instanceof BatchEntry batchEntry) {
            return batchEntry.storageToken();
        }
        return resolveStorageToken(failedEvent);
    }

    private static boolean shouldDiscardPoisonEvent(Exception e, Object[] failedEvent, UUID failedToken) {
        if (Consumer.isPersistenceHalted() || Database.isLockOwnershipFailure(e) || failedEvent == null || failedToken == null) {
            return false;
        }
        if (!EventPreparationException.shouldLimitRetries(e, ConfigHandler.databaseType)) {
            return false;
        }
        return ConsumerState.active().retries().preparationFailed(failedToken) >= MAX_EVENT_FAILURES;
    }

    private static void cleanupAttemptResources(ConsumerAttemptState state) {
        state.owner.exitWriteScope();
        if (state.lockUpdatePending) {
            state.owner.recordLockUpdate(state.previousLockUpdate);
        }
        closeReportingFailure(state.statement);
        closeReportingFailure(state.writeBatch);
        closeReportingFailure(state.connection);
        if (state.pauseClaimed) {
            state.owner.releasePause();
        }
    }

    private static void closeReportingFailure(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
    }

    private static long finalizeCompletedConsumerAttempt(ConsumerAttemptState state) {
        if (state.consumerDataCleared) {
            state.buffers.processing = 0;
            resetConsumerBufferState(state.processId, state.consumerData);
            if (state.earliestDeferredReadyAtMillis != Long.MAX_VALUE && !state.hasNonDeferredWork) {
                return state.earliestDeferredReadyAtMillis;
            }
        }
        else if (!Consumer.isPersistenceHalted()) {
            deferConsumerRetry();
        }
        return -1L;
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
        Consumer.buffers().processing = 0;
    }

    private static int resolveProcessId(ArrayList<Object[]> consumerData) {
        if (consumerData == null) {
            return -1;
        }
        for (int id = 0; id < 2; id++) {
            if (Consumer.buffers().rows.get(id) == consumerData) {
                return id;
            }
        }
        return -1;
    }

    private static void resetConsumerBufferState(int processId, ArrayList<Object[]> consumerData) {
        synchronized (Queue.class) {
            Consumer.buffers().resetIfDrained(processId, consumerData);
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
            forgetFailedStorageToken(failedEvent);
            failedIds = resolveFailedConsumerIdsLocked(consumerData, users, consumerObject, failedEvent);
            for (int id : failedIds) {
                primaryObjects.put(id, QueuePayload.primary(consumerObject.get(id)));
                failedUsers.put(id, users.get(id));
            }
            emptyAfterDiscard = consumerData.isEmpty();
        }
        for (int id : failedIds) {
            try {
                cleanupFailedObjectPayload(processId, failedIndex, action, failedEvent, primaryObjects.get(id), failedUsers.get(id), consumerObject, failedIds, trackingSession);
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

    private static void forgetFailedStorageToken(Object[] failedEvent) {
        UUID token = removeStorageToken(failedEvent);
        if (token != null) {
            BatchCommitPolicy.forget(token);
        }
    }

    private static Set<Integer> resolveFailedConsumerIdsLocked(ArrayList<Object[]> consumerData,
            Map<Integer, String[]> users, Map<Integer, Object> consumerObject, Object[] failedEvent) {
        if (failedEvent.length > 0 && failedEvent[0] instanceof Integer id) {
            return Collections.singleton(id);
        }
        Set<Integer> failedIds = new HashSet<>(users.keySet());
        failedIds.addAll(consumerObject.keySet());
        for (Object[] data : consumerData) {
            if (data != null && data.length > 0 && data[0] instanceof Integer activeId) {
                failedIds.remove(activeId);
            }
        }
        return failedIds;
    }

    private static void cleanupFailedObjectPayload(int processId, int failedIndex, int action, Object[] failedEvent,
            Object object, String[] userData, Map<Integer, Object> consumerObject, Set<Integer> failedIds, long trackingSession) {
        discardFailedLocationTransaction(processId, failedIndex, action, failedEvent, object, userData);
        EntityBatch.cancelPromotion(trackingSession, object);
        EntitySpawnData spawnData = BatchPreflight.getEntitySpawnUpdate(object);
        if (spawnData != null) {
            discardFailedEntitySpawnState(spawnData, consumerObject, failedIds, trackingSession);
        }
    }

    private static void discardFailedLocationTransaction(int processId, int failedIndex, int action,
            Object[] failedEvent, Object object, String[] userData) {
        if (!(object instanceof Location location) || userData == null || userData.length == 0 || userData[0] == null) {
            return;
        }
        if (failedEvent.length <= 6 || !(failedEvent[6] instanceof Integer generation)) {
            return;
        }
        if (action == CONTAINER_TRANSACTION) {
            Material type = failedEvent[2] instanceof Material material ? material : null;
            ContainerTransactionProcess.discard(processId, failedIndex, type, generation, userData[0], location);
        }
        else if (action == ITEM_TRANSACTION) {
            ItemTransactionProcess.discard(generation, userData[0], location);
        }
    }

    private static void discardFailedEntitySpawnState(EntitySpawnData spawnData, Map<Integer, Object> consumerObject,
            Set<Integer> failedIds, long trackingSession) {
        int trackingRowId = spawnData.getTrackingRowId();
        if (trackingRowId > 0) {
            EntitySpawnSession.applyCommit(trackingSession, () -> {
                synchronized (Queue.class) {
                    if (!hasRetainedTrackingRow(consumerObject, failedIds, trackingRowId)) {
                        EntitySpawnRollbackHandler.releaseTrackingRow(trackingRowId);
                    }
                }
            });
        }
        if (spawnData.getOperation() == null) {
            EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.reverifyDatabaseRow(spawnData.getUuid(), spawnData.getLocation()));
        }
        else if (spawnData.getOperation() == EntitySpawnData.Operation.VERIFY) {
            EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.abandonDatabaseIdentityVerification(spawnData.getUuid(), spawnData.getVerificationEpoch()));
        }
    }

    static Integer inventoryTransactionGeneration(int processId, Object[] data, int action, String loggingId) {
        if (!hasValidTransactionRowHeader(data, action)) {
            return null;
        }
        int id = (int) data[0];
        String user = extractPrimaryUser(Consumer.buffers().users.get(processId), id);
        Object object = QueuePayload.primary(Consumer.buffers().objects.get(processId).get(id));
        if (user == null || !(object instanceof Location location)) {
            return null;
        }
        if (action == CONTAINER_TRANSACTION && location.getWorld() == null) {
            return null;
        }
        Material type = data[2] instanceof Material material ? material : null;
        String candidate = action == CONTAINER_TRANSACTION
                ? HopperTransactionUtils.getLoggingId(user, type, location)
                : ItemTransactionProcess.getLoggingId(user, location);
        return loggingId.equals(candidate) ? (Integer) data[6] : null;
    }

    private static boolean hasValidTransactionRowHeader(Object[] data, int action) {
        if (data == null || data.length < 7 || !(data[6] instanceof Integer)) {
            return false;
        }
        return data[0] instanceof Integer && data[1] instanceof Integer && (int) data[1] == action;
    }

    private static String extractPrimaryUser(Map<Integer, String[]> processUsers, int id) {
        String[] userData = processUsers.get(id);
        return (userData != null && userData.length > 0) ? userData[0] : null;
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

    private static void completeFailedSubbatch(ConsumerAttemptState state, int through, CommitResult result) {
        if (result.isolatedPoisonEntry == null || result.outcome == TransactionOutcome.RETAINED) {
            completeFailedConsumerBatch(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject,
                    state.processedThrough, through, result.outcome == TransactionOutcome.RETAINED);
            return;
        }
        discardProcessedConsumerData(state.processId, state.consumerData, state.batchData, state.users, state.consumerObject, state.processedThrough);
        Exception failure = result.failure instanceof Exception e ? e : new IllegalStateException("Consumer transaction failed", result.failure);
        discardFailedConsumerData(state.processId, state.consumerData, state.users, state.consumerObject,
                result.isolatedPoisonEntry, failure, state.entities.session);
        BatchCommitPolicy.finished(state.processId);
        deferConsumerRetry();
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
}
