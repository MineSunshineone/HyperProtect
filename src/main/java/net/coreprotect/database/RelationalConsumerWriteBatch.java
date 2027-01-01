package net.coreprotect.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.ConfigHandler.ActiveMappingTransaction;
import net.coreprotect.config.ConfigHandler.StagedMappingEntry;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.database.statement.UserStatement.Identity;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

public final class RelationalConsumerWriteBatch implements ConsumerWriteBatch {

    private static final int SIGN_BATCH = 0;
    private static final int BLOCK_BATCH = 1;
    private static final int CONTAINER_BATCH = 3;
    private static final int ENTITY_CONTAINER_BATCH = 4;
    private static final int ITEM_BATCH = 5;
    private static final int WORLD_BATCH = 6;
    private static final int CHAT_BATCH = 7;
    private static final int COMMAND_BATCH = 8;
    private static final int SESSION_BATCH = 9;
    private static final int ENTITY_INTERACTION_BATCH = 10;
    private static final int MATERIAL_BATCH = 11;
    private static final int ART_BATCH = 12;
    private static final int ENTITY_MAP_BATCH = 13;
    private static final int BLOCK_DATA_BATCH = 14;
    private static final int ENTITY_KILL_LINK_BATCH = 15;
    private static final int BATCH_SIZE = 1000;

    private final Connection connection;
    private final DatabaseType databaseType;
    private final TablePrefix tables;
    private final RelationalDatabaseLock relationalLock;
    private final DatabaseMappingCache mappingCache;
    private final boolean managesConfigHandlerCache;
    private final DatabaseMappingCache.TransactionStaging mappingStaging;
    private final List<StagedMappingEntry> stagedReferences = new ArrayList<>();
    private final EnumMap<ReferenceKind, Integer> stagedMaxima = new EnumMap<>(ReferenceKind.class);
    private final Statement transactionStatement;
    private final PreparedStatement[] batchStatements = new PreparedStatement[16];
    private final int[] pendingBatchCounts = new int[batchStatements.length];
    private final List<PreparedStatement> statements = new ArrayList<>();
    private final Map<String, Identity> pendingUsersByName = new HashMap<>();
    private final List<UserCacheUpdate> userCacheUpdates = new ArrayList<>();

    private PreparedStatement blockReturningStatement;
    private PreparedStatement skullStatement;
    private PreparedStatement entityStatement;
    private PreparedStatement entitySpawnStatement;
    private PreparedStatement entitySpawnBlockLinkStatement;
    private PreparedStatement entitySpawnCheckpointStatement;
    private PreparedStatement entitySpawnCheckpointStateStatement;
    private PreparedStatement usernameHistoryStatement;
    private PreparedStatement usernameHistoryInsertStatement;
    private PreparedStatement databaseLockStatement;
    private EntitySpawnStatement.Updates entitySpawnUpdates;
    private ActiveMappingTransaction activeMappingTransaction;
    private RelationalDatabaseLock.LeaseScope leaseScope;
    private SQLException batchFailure;
    private Throwable deferredFlushFailure;
    private boolean commitAttempted;
    private boolean commitDefinitelyRejected;
    private Throwable commitFailure;

    public RelationalConsumerWriteBatch(Connection connection, DatabaseType databaseType) throws SQLException {
        this(connection, databaseType, null, ConfigHandler.mappingCache());
    }

    RelationalConsumerWriteBatch(Connection connection, DatabaseType databaseType, RelationalDatabaseLock relationalLock) throws SQLException {
        this(connection, databaseType, relationalLock, ConfigHandler.mappingCache());
    }

    RelationalConsumerWriteBatch(Connection connection, DatabaseType databaseType, RelationalDatabaseLock relationalLock, DatabaseMappingCache mappingCache) throws SQLException {
        this(connection, databaseType, relationalLock, mappingCache, TablePrefix.current());
    }

    public RelationalConsumerWriteBatch(Connection connection, DatabaseType databaseType, TablePrefix tables) throws SQLException {
        this(connection, databaseType, null, activeNamespace(tables, databaseType) ? ConfigHandler.mappingCache() : new DatabaseMappingCache(), tables);
    }

    private RelationalConsumerWriteBatch(Connection connection, DatabaseType databaseType, RelationalDatabaseLock relationalLock,
            DatabaseMappingCache mappingCache, TablePrefix tables) throws SQLException {
        this.tables = Objects.requireNonNull(tables, "tables");
        this.connection = Objects.requireNonNull(connection, "connection");
        this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
        this.relationalLock = relationalLock;
        this.mappingCache = Objects.requireNonNull(mappingCache, "mappingCache");
        this.managesConfigHandlerCache = this.mappingCache == ConfigHandler.mappingCache() && activeNamespace(tables, databaseType);
        this.mappingStaging = this.mappingCache.beginTransaction();
        transactionStatement = connection.createStatement();
    }

    private static boolean activeNamespace(TablePrefix tables, DatabaseType databaseType) {
        return tables.raw().equals(ConfigHandler.prefix) && databaseType == ConfigHandler.databaseType;
    }

    @Override
    public void begin() throws Exception {
        clearMappingTransactionState(false);
        clearProcessedEntityRemovals();
        commitAttempted = false;
        commitDefinitelyRejected = false;
        commitFailure = null;
        deferredFlushFailure = null;
        if (relationalLock != null && relationalLock.isPooledConnection()) {
            leaseScope = relationalLock.tryBeginInProcessWork();
        }
        boolean transactionStarted = false;
        try {
            Database.beginTransaction(transactionStatement, databaseType);
            inTransaction = true;
            if (managesConfigHandlerCache) {
                activeMappingTransaction = ConfigHandler.pushMappingTransaction(
                        this, mappingStaging, connection, databaseType, stagedReferences, stagedMaxima);
            }
            transactionStarted = true;
        }
        finally {
            if (!transactionStarted) {
                inTransaction = false;
                closeLeaseScope(null);
            }
        }
    }

    private boolean inTransaction;
    private boolean writesCommitted;

    /** False for an acknowledged rollback even if commit() reports handled successfully. */
    public boolean writesCommitted() {
        return writesCommitted;
    }

    @Override
    public boolean commit() throws Exception {
        resetCommitState();
        boolean transactionEnded = false;
        try {
            if (batchFailure != null) {
                throw batchFailure;
            }
            if (Database.isTransactionRollbackOnly()) {
                boolean acknowledged = Database.isRollbackOnlyTransactionAcknowledged();
                transactionEnded = Database.rollbackTransaction(transactionStatement, databaseType);
                if (acknowledged && transactionEnded) return true;
                commitDefinitelyRejected = true;
                commitFailure = new SQLException(transactionEnded
                        ? "Database transaction marked rollback-only" : "Database rollback failed");
                return false;
            }
            for (int index = 0; index < batchStatements.length; index++) flushPendingBatch(index);
            long committedLeaseTime = prepareLeaseForCommit();
            AtomicReference<Exception> failure = new AtomicReference<>();
            if (!Database.commitTransactionChecked(transactionStatement, databaseType, () -> commitAttempted = true, failure)) {
                commitFailure = failure.get() != null ? failure.get() : new SQLException("Database transaction commit failed");
                commitDefinitelyRejected = !commitAttempted;
                transactionEnded = Database.rollbackTransaction(transactionStatement, databaseType);
                return false;
            }
            transactionEnded = true;
            publishCommittedState(committedLeaseTime);
            return true;
        }
        catch (Exception exception) {
            transactionEnded = handleCommitException(exception);
            return false;
        }
        finally {
            finalizeCommitAttempt(transactionEnded);
        }
    }

    private void resetCommitState() {
        clearProcessedEntityRemovals();
        commitAttempted = false;
        commitDefinitelyRejected = false;
        commitFailure = null;
        deferredFlushFailure = null;
        writesCommitted = false;
    }

    private long prepareLeaseForCommit() throws SQLException {
        if (relationalLock == null) {
            return 0L;
        }
        if (relationalLock.isPooledConnection()) {
            return relationalLock.prepareCommitRenewal(connection);
        }
        relationalLock.requireCurrent();
        return 0L;
    }

    private void publishCommittedState(long committedLeaseTime) {
        writesCommitted = true;
        if (committedLeaseTime > 0L) {
            relationalLock.completeCommitRenewal(committedLeaseTime);
        }
        if (managesConfigHandlerCache) {
            ConfigHandler.publishStagedReferences(stagedReferences, stagedMaxima);
        }
        mappingStaging.commit();
        if (activeNamespace(tables, databaseType)) {
            publishUserCacheUpdates();
        }
    }

    private boolean handleCommitException(Exception exception) {
        if (exception instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        commitFailure = exception;
        if (!commitAttempted) {
            commitDefinitelyRejected = true;
        }
        Database.reportDatabaseFailure(exception);
        return Database.rollbackTransaction(transactionStatement, databaseType);
    }

    private void finalizeCommitAttempt(boolean transactionEnded) {
        inTransaction = false;
        deferredFlushFailure = null;
        clearMappingTransactionState(writesCommitted);
        clearUserCacheUpdates();
        if (!writesCommitted) {
            clearPendingBatches();
        }
        closeLeaseScope(transactionEnded ? connection : null);
    }

    @Override
    public boolean wasCommitAttempted() {
        return commitAttempted;
    }

    @Override
    public boolean wasCommitDefinitelyRejected() {
        return commitDefinitelyRejected;
    }

    @Override
    public Throwable getCommitFailure() {
        return commitFailure;
    }

    @Override
    public Throwable getDeferredFlushFailure() {
        return deferredFlushFailure;
    }

    @Override
    public void rollback() {
        clearProcessedEntityRemovals();
        boolean rolledBack = false;
        try {
            rolledBack = Database.rollbackTransaction(transactionStatement, databaseType);
        }
        finally {
            inTransaction = false;
            deferredFlushFailure = null;
            clearMappingTransactionState(false);
            clearUserCacheUpdates();
            clearPendingBatches();
            closeLeaseScope(rolledBack ? connection : null);
        }
    }

    private void closeLeaseScope(Connection idleConnection) {
        RelationalDatabaseLock.LeaseScope scope = leaseScope;
        leaseScope = null;
        if (scope != null) {
            scope.close(idleConnection);
        }
    }

    @Override
    public void executeAtomically(String name, Database.SavepointOperation operation) throws Exception {
        if (!Database.isTransactionRollbackOnly()) {
            if (batchFailure != null) {
                throw batchFailure;
            }
            try {
                for (int index = 0; index < batchStatements.length; index++) {
                    flushPendingBatch(index);
                }
            }
            catch (SQLException exception) {
                batchFailure = exception;
                throw exception;
            }
        }
        int previousUpdateCount = userCacheUpdates.size();
        int previousMappingMark = mappingStaging.mark();
        int previousStagedReferenceCount = stagedReferences.size();
        EnumMap<ReferenceKind, Integer> previousStagedMaxima = new EnumMap<>(stagedMaxima);
        try {
            Database.executeSavepoint(transactionStatement, name, () -> {
                operation.execute();
                if (!Database.isTransactionRollbackOnly()) {
                    if (batchFailure != null) {
                        throw batchFailure;
                    }
                    for (int index = 0; index < batchStatements.length; index++) {
                        flushPendingBatch(index);
                    }
                }
            });
        }
        catch (Exception exception) {
            if (!Database.isTransactionRollbackOnly()) {
                clearPendingBatches();
            }
            mappingStaging.rollbackTo(previousMappingMark);
            if (previousStagedReferenceCount < stagedReferences.size()) {
                stagedReferences.subList(previousStagedReferenceCount, stagedReferences.size()).clear();
            }
            if (activeMappingTransaction != null) {
                ConfigHandler.rollbackMappingSavepoint(activeMappingTransaction, previousStagedMaxima, stagedMaxima);
            }
            else {
                stagedMaxima.clear();
                stagedMaxima.putAll(previousStagedMaxima);
            }
            if (previousUpdateCount != userCacheUpdates.size()) {
                userCacheUpdates.subList(previousUpdateCount, userCacheUpdates.size()).clear();
                pendingUsersByName.clear();
                userCacheUpdates.forEach(this::applyUserCacheUpdate);
            }
            throw exception;
        }
    }

    @Override
    public int resolveUserId(String user, String uuid) throws Exception {
        user = StringUtils.normalizeUsername(user);
        uuid = UserStatement.normalizeUuid(uuid);
        if (uuid == null) {
            String cacheKey = user.toLowerCase(Locale.ROOT);
            Identity pending = pendingUsersByName.get(cacheKey);
            if (pending != null) {
                return pending.getId();
            }
            if (activeNamespace(tables, databaseType) && !pendingUsersByName.containsKey(cacheKey)) {
                Integer cachedId = ConfigHandler.playerIdCache.get(cacheKey);
                if (cachedId != null && cachedId > 0) {
                    return cachedId;
                }
            }
        }

        Identity identity = UserStatement.findIdentity(connection, user, uuid, tables, databaseType);
        if (identity == null || (uuid != null && identity.getUuid() == null)) {
            identity = UserStatement.storeIdentity(connection, identity, user, uuid, (int) (System.currentTimeMillis() / 1000L), tables, databaseType);
            stageUserCacheUpdate(null, identity);
        }
        else if (uuid == null) {
            stageUserCacheUpdate(null, identity);
        }
        return identity.getId();
    }

    @Override
    public void recordUsername(String suppliedUser, String suppliedUuid, int retainHistory, int time) throws Exception {
        String user = StringUtils.normalizeUsername(suppliedUser);
        String uuid = UserStatement.normalizeUuid(suppliedUuid);
        if (user == null || user.isEmpty() || uuid == null || ConfigHandler.isBlacklisted(user)) {
            return;
        }

        executeAtomically("username_history", () -> {
            Identity previous = UserStatement.findIdentity(connection, user, uuid, tables, databaseType);
            boolean changed = previous == null || previous.getUuid() == null || !user.equalsIgnoreCase(previous.getName());
            Identity identity = changed ? UserStatement.storeIdentity(connection, previous, user, uuid, time, tables, databaseType) : previous;
            if (retainHistory == 1 && (changed || !hasUsernameHistory(user, uuid))) {
                PreparedStatement statement = usernameHistoryInsertStatement();
                bindTime(statement, 1, time);
                statement.setString(2, uuid);
                statement.setString(3, user);
                statement.executeUpdate();
            }
            stageUserCacheUpdate(previous, identity);
        });
    }

    private boolean hasUsernameHistory(String user, String uuid) throws SQLException {
        PreparedStatement statement = usernameHistoryStatement();
        statement.setString(1, uuid);
        statement.setString(2, user);
        try (ResultSet rows = statement.executeQuery()) {
            return rows.next();
        }
    }

    private void stageUserCacheUpdate(Identity previous, Identity current) {
        UserCacheUpdate update = new UserCacheUpdate(previous, current);
        userCacheUpdates.add(update);
        applyUserCacheUpdate(update);
    }

    private void applyUserCacheUpdate(UserCacheUpdate update) {
        String key = update.current.getName().toLowerCase(Locale.ROOT);
        if (update.previous != null) {
            String previousKey = update.previous.getName().toLowerCase(Locale.ROOT);
            Identity pending = pendingUsersByName.get(previousKey);
            if (!key.equals(previousKey) && (pending == null || pending.getId() == update.previous.getId())) {
                pendingUsersByName.put(previousKey, null);
            }
        }
        pendingUsersByName.put(key, update.current);
    }

    private void publishUserCacheUpdates() {
        for (UserCacheUpdate update : userCacheUpdates) {
            UserStatement.evictPreviousName(update.previous, update.current);
        }
        for (Identity identity : pendingUsersByName.values()) {
            if (identity != null) {
                UserStatement.publishIdentity(identity);
            }
        }
    }

    private void clearUserCacheUpdates() {
        userCacheUpdates.clear();
        pendingUsersByName.clear();
    }

    private static final class UserCacheUpdate {

        private final Identity previous;
        private final Identity current;

        private UserCacheUpdate(Identity previous, Identity current) {
            this.previous = previous;
            this.current = current;
        }
    }

    @Override
    public void updateDatabaseLock(int status, int time) throws Exception {
        PreparedStatement statement = databaseLockStatement();
        statement.setInt(1, status);
        statement.setInt(2, time);
        statement.setInt(3, Database.DATABASE_LOCK_MIGRATION_INCOMPLETE);
        statement.executeUpdate();
    }

    @Override
    public void addReference(ReferenceKind kind, int batchCount, int id, String value) throws Exception {
        if (batchFailure != null) {
            throw batchFailure;
        }
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(value, "value");
        switch (kind) {
            case ART:
                addReference(Database.ART, ART_BATCH, id, value);
                stageMappingEntry(kind, id, value);
                break;
            case BLOCK_DATA:
                String dataHash = DatabaseMappingCache.sha256Hex(value);
                int resolvedId = Database.resolveOrInsertBlockDataId(
                        connection, databaseType, tables.raw(), value, true, () -> id);
                mappingStaging.putData(tables.raw(), "blockdata_map", dataHash, resolvedId, value);
                recordStagedReference(ReferenceKind.BLOCK_DATA, resolvedId, value, resolvedId != id);
                break;
            case ENTITY:
                addReference(Database.ENTITY_MAP, ENTITY_MAP_BATCH, id, value);
                stageMappingEntry(kind, id, value);
                break;
            case MATERIAL:
                addReference(Database.MATERIAL, MATERIAL_BATCH, id, value);
                stageMappingEntry(kind, id, value);
                break;
            case WORLD:
                addReference(Database.WORLD, WORLD_BATCH, id, value);
                stageMappingEntry(kind, id, value);
                break;
            default:
                throw new IllegalArgumentException("Unsupported reference kind " + kind);
        }
    }

    private void stageMappingEntry(ReferenceKind kind, int id, String value) {
        mappingStaging.put(tables.raw(), referenceTable(kind), value, id);
        recordStagedReference(kind, id, value);
    }

    private void recordStagedReference(ReferenceKind kind, int id, String value) {
        recordStagedReference(kind, id, value, false);
    }

    private void recordStagedReference(ReferenceKind kind, int id, String value, boolean reconciled) {
        stagedReferences.add(new StagedMappingEntry(kind, id, value, reconciled));
        if (id > 0) {
            stagedMaxima.merge(kind, id, Math::max);
        }
    }

    private void clearMappingTransactionState(boolean committed) {
        ActiveMappingTransaction currentTx = activeMappingTransaction;
        activeMappingTransaction = null;
        if (currentTx != null) {
            ConfigHandler.popMappingTransaction(currentTx, committed);
        }
        if (!committed) {
            mappingStaging.rollback();
        }
        stagedReferences.clear();
        stagedMaxima.clear();
    }

    private static String referenceTable(ReferenceKind kind) {
        switch (kind) {
            case ART:
                return "art_map";
            case BLOCK_DATA:
                return "blockdata_map";
            case ENTITY:
                return "entity_map";
            case MATERIAL:
                return "material_map";
            case WORLD:
                return "world";
            default:
                throw new IllegalArgumentException("Unsupported reference kind " + kind);
        }
    }

    private void addReference(int type, int index, int id, String value) throws SQLException {
        PreparedStatement statement = batchStatement(type, index);
        statement.setInt(1, id);
        statement.setString(2, sanitizeText(value));
        addBatch(index);
    }

    @Override
    public void addBlock(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        PreparedStatement statement = batchStatement(Database.BLOCK, BLOCK_BATCH);
        setBlock(statement, time, userId, worldId, x, y, z, type, data, meta, blockData, action, rolledBack);
        addBatch(BLOCK_BATCH);
    }

    @Override
    public long addBlockReturningId(int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        if (blockReturningStatement == null) {
            blockReturningStatement = own(Database.prepareStatement(connection, Database.BLOCK, true, tables, databaseType));
        }
        setBlock(blockReturningStatement, time, userId, worldId, x, y, z, type, data, meta, blockData, action, rolledBack);
        return executeReturningId(blockReturningStatement, "block insert");
    }

    @Override
    public int addSkull(int time, String owner, String skin) throws Exception {
        if (skullStatement == null) {
            skullStatement = own(Database.prepareStatement(connection, Database.SKULL, true, tables, databaseType));
        }
        bindTime(skullStatement, 1, time);
        skullStatement.setString(2, sanitizeText(owner));
        skullStatement.setString(3, sanitizeText(skin));
        return Math.toIntExact(executeReturningId(skullStatement, "skull insert"));
    }

    @Override
    public void addContainer(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        PreparedStatement statement = batchStatement(Database.CONTAINER, CONTAINER_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, adaptY("container", y));
        statement.setInt(6, z);
        statement.setInt(7, type);
        statement.setInt(8, data);
        statement.setInt(9, amount);
        setNullableBytes(statement, 10, metadata);
        statement.setInt(11, action);
        statement.setInt(12, rolledBack);
        addBatch(CONTAINER_BATCH);
    }

    @Override
    public void addEntityContainer(int batchCount, int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        PreparedStatement statement = batchStatement(Database.ENTITY_CONTAINER, ENTITY_CONTAINER_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, entitySpawnRowId);
        statement.setInt(4, worldId);
        statement.setInt(5, x);
        statement.setInt(6, adaptY("entity_container", y));
        statement.setInt(7, z);
        statement.setInt(8, type);
        statement.setInt(9, data);
        statement.setInt(10, amount);
        setNullableBytes(statement, 11, metadata);
        statement.setInt(12, action);
        statement.setInt(13, rolledBack);
        addBatch(ENTITY_CONTAINER_BATCH);
    }

    @Override
    public void addItem(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, byte[] data, int amount, int action, int rolledBack) throws Exception {
        PreparedStatement statement = batchStatement(Database.ITEM, ITEM_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, adaptY("item", y));
        statement.setInt(6, z);
        statement.setInt(7, type);
        setNullableBytes(statement, 8, data);
        statement.setInt(9, amount);
        statement.setInt(10, action);
        statement.setInt(11, rolledBack);
        addBatch(ITEM_BATCH);
    }

    @Override
    public void addChat(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        PreparedStatement statement = batchStatement(Database.CHAT, CHAT_BATCH);
        setMessage(statement, time, userId, worldId, x, adaptY("chat", y), z, message);
        addBatch(CHAT_BATCH);
    }

    @Override
    public void addCommand(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        PreparedStatement statement = batchStatement(Database.COMMAND, COMMAND_BATCH);
        setMessage(statement, time, userId, worldId, x, adaptY("command", y), z, message);
        addBatch(COMMAND_BATCH);
    }

    @Override
    public void addSession(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action) throws Exception {
        PreparedStatement statement = batchStatement(Database.SESSION, SESSION_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, adaptY("session", y));
        statement.setInt(6, z);
        statement.setInt(7, action);
        addBatch(SESSION_BATCH);
    }

    @Override
    public void addSign(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action, int color, int colorSecondary, int data, int waxed, int face, String[] lines) throws Exception {
        if (lines.length != 8) {
            throw new IllegalArgumentException("Sign data must contain eight lines");
        }
        PreparedStatement statement = batchStatement(Database.SIGN, SIGN_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, adaptY("sign", y));
        statement.setInt(6, z);
        statement.setInt(7, action);
        statement.setInt(8, color);
        statement.setInt(9, colorSecondary);
        statement.setInt(10, data);
        statement.setInt(11, waxed);
        statement.setInt(12, face);
        for (int index = 0; index < lines.length; index++) {
            statement.setString(13 + index, sanitizeText(lines[index]));
        }
        addBatch(SIGN_BATCH);
    }

    @Override
    public int addEntity(int time, byte[] data) throws Exception {
        if (entityStatement == null) {
            entityStatement = own(Database.prepareStatement(connection, Database.ENTITY, true, tables, databaseType));
        }
        bindTime(entityStatement, 1, time);
        setNullableBytes(entityStatement, 2, data);
        return Math.toIntExact(executeReturningId(entityStatement, "entity insert"));
    }

    @Override
    public int addEntitySpawn(int time, Long blockRowId, Integer killRowId, UUID uuid, int originWorldId, int currentWorldId, double originX, double originY, double originZ, double currentX, double currentY, double currentZ, float yaw, float pitch, byte[] data, int removed) throws Exception {
        EntitySpawnStatement.requireFiniteCoordinates(originX, originY, originZ);
        EntitySpawnStatement.requireFiniteCoordinates(currentX, currentY, currentZ);
        PreparedStatement statement = entitySpawnStatement();
        bindTime(statement, 1, time);
        setNullableLong(statement, 2, blockRowId);
        setNullableInt(statement, 3, killRowId);
        setUuidParameter(statement, 4, uuid);
        statement.setInt(5, originWorldId);
        statement.setInt(6, currentWorldId);
        statement.setDouble(7, originX);
        statement.setDouble(8, originY);
        statement.setDouble(9, originZ);
        statement.setDouble(10, currentX);
        statement.setDouble(11, currentY);
        statement.setDouble(12, currentZ);
        statement.setFloat(13, EntitySpawnStatement.finiteRotation(yaw));
        statement.setFloat(14, EntitySpawnStatement.finiteRotation(pitch));
        setNullableBytes(statement, 15, data);
        statement.setInt(16, removed);
        return Math.toIntExact(executeReturningId(statement, "entity spawn insert"));
    }

    @Override
    public void linkEntitySpawnBlock(int trackingRowId, long blockRowId) throws Exception {
        if (entitySpawnBlockLinkStatement == null) {
            entitySpawnBlockLinkStatement = own(connection.prepareStatement("UPDATE " + tables.raw() + "entity_spawn SET block_rowid=? WHERE rowid=? AND block_rowid IS NULL"));
        }
        entitySpawnBlockLinkStatement.setLong(1, blockRowId);
        entitySpawnBlockLinkStatement.setInt(2, trackingRowId);
        if (entitySpawnBlockLinkStatement.executeUpdate() != 1) {
            throw new SQLException("Entity spawn tracking row did not link to its block row");
        }
    }

    @Override
    public void linkEntitySpawnKill(UUID uuid, int killRowId) throws Exception {
        PreparedStatement statement = batchStatements[ENTITY_KILL_LINK_BATCH];
        if (statement == null) {
            statement = own(connection.prepareStatement("UPDATE " + tables.raw() + "entity_spawn SET kill_rowid=? WHERE uuid=?"));
            batchStatements[ENTITY_KILL_LINK_BATCH] = statement;
        }
        statement.setInt(1, killRowId);
        setUuidParameter(statement, 2, uuid);
        addBatch(ENTITY_KILL_LINK_BATCH);
    }

    @Override
    public boolean checkpointEntitySpawn(int trackingRowId, int worldId, double x, double y, double z, float yaw, float pitch) throws Exception {
        EntitySpawnStatement.requireFiniteCoordinates(x, y, z);
        if (entitySpawnCheckpointStatement == null) {
            entitySpawnCheckpointStatement = own(connection.prepareStatement("UPDATE " + tables.raw() + "entity_spawn SET current_wid=?,x=?,y=?,z=?,yaw=?,pitch=? WHERE rowid=? AND removed=0"));
        }
        entitySpawnCheckpointStatement.setInt(1, worldId);
        entitySpawnCheckpointStatement.setDouble(2, x);
        entitySpawnCheckpointStatement.setDouble(3, y);
        entitySpawnCheckpointStatement.setDouble(4, z);
        entitySpawnCheckpointStatement.setFloat(5, EntitySpawnStatement.finiteRotation(yaw));
        entitySpawnCheckpointStatement.setFloat(6, EntitySpawnStatement.finiteRotation(pitch));
        entitySpawnCheckpointStatement.setInt(7, trackingRowId);
        int updated = entitySpawnCheckpointStatement.executeUpdate();
        if (updated == 1) {
            return true;
        }
        if (updated > 1) {
            throw new SQLException("Entity interaction tracking row is ambiguous: " + trackingRowId);
        }

        if (entitySpawnCheckpointStateStatement == null) {
            entitySpawnCheckpointStateStatement = own(connection.prepareStatement("SELECT removed FROM " + tables.raw() + "entity_spawn WHERE rowid=?"));
        }
        entitySpawnCheckpointStateStatement.setInt(1, trackingRowId);
        try (ResultSet resultSet = entitySpawnCheckpointStateStatement.executeQuery()) {
            if (!resultSet.next()) {
                throw new SQLException("Entity interaction tracking row is missing: " + trackingRowId);
            }
            int removed = resultSet.getInt("removed");
            if (resultSet.wasNull() || (removed != 0 && removed != 1)) {
                throw new SQLException("Entity interaction tracking row has invalid lifecycle state: " + trackingRowId);
            }
            if (resultSet.next()) {
                throw new SQLException("Entity interaction tracking row is ambiguous: " + trackingRowId);
            }
            return removed == 0;
        }
    }

    @Override
    public void addEntityInteraction(int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int action, byte[] metadata, int rolledBack) throws Exception {
        PreparedStatement statement = batchStatement(Database.ENTITY_INTERACTION, ENTITY_INTERACTION_BATCH);
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, entitySpawnRowId);
        statement.setInt(4, worldId);
        statement.setInt(5, x);
        statement.setInt(6, adaptY("entity_interaction", y));
        statement.setInt(7, z);
        statement.setInt(8, type);
        statement.setInt(9, action);
        setNullableBytes(statement, 10, metadata);
        statement.setInt(11, rolledBack);
        addBatch(ENTITY_INTERACTION_BATCH);
    }

    @Override
    public void updateRolledBack(int target, int rolledBack, List<Long> rowIds) throws Exception {
        if (databaseType.isPostgreSQL()) {
            short tableId = PostgresRollbackState.tableIdForTarget(target);
            PostgresRollbackState.applyByRowIds(connection, tables.raw(), tableId, rolledBack, rowIds, System.currentTimeMillis() / 1000L);
            return;
        }
        Database.performRolledBackUpdateChecked(transactionStatement, rolledBack, rowIds, target, tables, databaseType);
    }

    @Override
    public void updateRolledBackRows(int target, int rolledBack, List<Object[]> rows) throws Exception {
        if (databaseType.isPostgreSQL()) {
            short tableId = PostgresRollbackState.tableIdForTarget(target);
            PostgresRollbackState.applyForRows(connection, tables.raw(), tableId, rolledBack, rows, System.currentTimeMillis() / 1000L);
            return;
        }
        ConsumerWriteBatch.super.updateRolledBackRows(target, rolledBack, rows);
    }

    @Override
    public ConsumerEntitySpawnUpdates entitySpawnUpdates() throws Exception {
        if (entitySpawnUpdates == null) {
            entitySpawnUpdates = new EntitySpawnStatement.Updates(connection, this, databaseType, tables);
        }
        return entitySpawnUpdates;
    }

    private void clearProcessedEntityRemovals() {
        if (entitySpawnUpdates != null) {
            entitySpawnUpdates.clearProcessedRemovals();
        }
    }

    @Override
    public void close() throws Exception {
        if (inTransaction) {
            try {
                rollback();
            }
            catch (RuntimeException ignored) {
            }
        }
        clearMappingTransactionState(false);
        Exception failure = null;
        try {
            closeLeaseScope(null);
        }
        catch (Exception exception) {
            failure = exception;
        }
        if (entitySpawnUpdates != null) {
            try {
                entitySpawnUpdates.close();
            }
            catch (Exception exception) {
                failure = addFailure(failure, exception);
            }
        }
        for (PreparedStatement statement : statements) {
            try {
                statement.close();
            }
            catch (Exception exception) {
                failure = addFailure(failure, exception);
            }
        }
        try {
            transactionStatement.close();
        }
        catch (Exception exception) {
            failure = addFailure(failure, exception);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private PreparedStatement batchStatement(int type, int index) throws SQLException {
        PreparedStatement statement = batchStatements[index];
        if (statement == null) {
            statement = own(Database.prepareStatement(connection, type, false, tables, databaseType));
            batchStatements[index] = statement;
        }
        return statement;
    }

    private PreparedStatement entitySpawnStatement() throws SQLException {
        if (entitySpawnStatement == null) {
            String sql = "INSERT INTO " + tables.raw() + "entity_spawn (time,block_rowid,kill_rowid,uuid,wid,current_wid,origin_x,origin_y,origin_z,x,y,z,yaw,pitch,data,removed) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
            entitySpawnStatement = own(prepare(sql, true));
        }
        return entitySpawnStatement;
    }

    private PreparedStatement usernameHistoryStatement() throws SQLException {
        if (usernameHistoryStatement == null) {
            usernameHistoryStatement = own(connection.prepareStatement("SELECT rowid FROM " + tables.raw() + "username_log WHERE uuid=? AND " + databaseType.getUserColumn() + "=? LIMIT 1 OFFSET 0"));
        }
        return usernameHistoryStatement;
    }

    private PreparedStatement usernameHistoryInsertStatement() throws SQLException {
        if (usernameHistoryInsertStatement == null) {
            usernameHistoryInsertStatement = own(connection.prepareStatement("INSERT INTO " + tables.raw() + "username_log (time,uuid," + databaseType.getUserColumn() + ") VALUES (?,?,?)"));
        }
        return usernameHistoryInsertStatement;
    }

    private PreparedStatement databaseLockStatement() throws SQLException {
        if (databaseLockStatement == null) {
            databaseLockStatement = own(connection.prepareStatement("UPDATE " + tables.raw() + "database_lock SET status=?,time=? WHERE rowid=1 AND status<>?"));
        }
        return databaseLockStatement;
    }

    private PreparedStatement prepare(String sql, boolean keys) throws SQLException {
        if (!keys) {
            return connection.prepareStatement(sql);
        }
        if (Database.hasReturningKeys(databaseType)) {
            return connection.prepareStatement(sql + " RETURNING rowid");
        }
        return connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
    }

    private PreparedStatement own(PreparedStatement statement) {
        statements.add(statement);
        return statement;
    }

    private void addBatch(int index) throws SQLException {
        if (batchFailure != null) {
            throw batchFailure;
        }
        try {
            batchStatements[index].addBatch();
            if (++pendingBatchCounts[index] == BATCH_SIZE) {
                flushPendingBatch(index);
            }
        }
        catch (SQLException exception) {
            batchFailure = exception;
            throw exception;
        }
    }

    private void flushPendingBatch(int index) throws SQLException {
        if (pendingBatchCounts[index] > 0) {
            String savepointName = "hp_rel_batch_" + index;
            boolean usedSavepoint = false;
            try {
                if (inTransaction || Database.isTransactionActive()) {
                    transactionStatement.execute("SAVEPOINT " + savepointName);
                    usedSavepoint = true;
                }
                batchStatements[index].executeBatch();
                if (usedSavepoint) {
                    transactionStatement.execute("RELEASE SAVEPOINT " + savepointName);
                }
                pendingBatchCounts[index] = 0;
            }
            catch (SQLException exception) {
                if (usedSavepoint) {
                    try {
                        transactionStatement.execute("ROLLBACK TO SAVEPOINT " + savepointName);
                        transactionStatement.execute("RELEASE SAVEPOINT " + savepointName);
                    }
                    catch (SQLException rollbackException) {
                        exception.addSuppressed(rollbackException);
                    }
                }
                deferredFlushFailure = exception;
                throw exception;
            }
        }
    }

    private void clearPendingBatches() {
        batchFailure = null;
        for (int index = 0; index < batchStatements.length; index++) {
            pendingBatchCounts[index] = 0;
            PreparedStatement statement = batchStatements[index];
            if (statement == null) {
                continue;
            }
            try {
                statement.clearBatch();
            }
            catch (SQLException exception) {
                batchStatements[index] = null;
                try {
                    statement.close();
                    statements.remove(statement);
                }
                catch (SQLException closeException) {
                    exception.addSuppressed(closeException);
                }
                Database.reportDatabaseFailure(exception);
            }
        }
    }

    private long executeReturningId(PreparedStatement statement, String operation) throws Exception {
        if (Database.hasReturningKeys(databaseType)) {
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException(operation + " did not return a row id");
                }
                return resultSet.getLong(1);
            }
        }
        int updated = statement.executeUpdate();
        if (updated != 1) {
            throw new SQLException("Expected one row for " + operation + ", updated " + updated);
        }
        try (ResultSet resultSet = statement.getGeneratedKeys()) {
            if (!resultSet.next()) {
                throw new SQLException(operation + " did not generate a row id");
            }
            return resultSet.getLong(1);
        }
    }

    private void bindTime(PreparedStatement statement, int index, int time) throws SQLException {
        if (databaseType.isPostgreSQL()) {
            statement.setLong(index, top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch.toPostgresEpochSeconds(time));
        }
        else {
            statement.setInt(index, time);
        }
    }

    private void setBlock(PreparedStatement statement, int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws SQLException {
        bindTime(statement, 1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, adaptY("block", y));
        statement.setInt(6, z);
        statement.setInt(7, type);
        statement.setInt(8, data);
        setNullableBytes(statement, 9, meta);
        setNullableBytes(statement, 10, blockData);
        statement.setInt(11, action);
        statement.setInt(12, rolledBack);
    }

    private int adaptY(String table, int y) {
        return databaseType.isPostgreSQL() ? PostgresSchema.adaptYCoordinate(tables.raw(), table, y) : y;
    }

    private void setMessage(PreparedStatement statement, long time, int userId, int worldId, int x, int y, int z, String message) throws SQLException {
        statement.setLong(1, time);
        statement.setInt(2, userId);
        statement.setInt(3, worldId);
        statement.setInt(4, x);
        statement.setInt(5, y);
        statement.setInt(6, z);
        statement.setString(7, sanitizeText(message));
    }

    private String sanitizeText(String value) {
        return databaseType.isPostgreSQL() ? BinaryCodecSupport.sanitizePostgresText(value) : value;
    }

    private void setUuidParameter(PreparedStatement statement, int index, UUID uuid) throws SQLException {
        if (uuid == null) {
            statement.setNull(index, databaseType.isPostgreSQL() ? Types.OTHER : Types.VARCHAR);
        }
        else if (databaseType.isPostgreSQL()) {
            statement.setObject(index, uuid);
        }
        else {
            statement.setString(index, uuid.toString());
        }
    }

    private static void setNullableBytes(PreparedStatement statement, int index, byte[] value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BINARY);
        }
        else {
            statement.setBytes(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement statement, int index, Long value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        }
        else {
            statement.setLong(index, value);
        }
    }

    private static void setNullableInt(PreparedStatement statement, int index, Integer value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.INTEGER);
        }
        else {
            statement.setInt(index, value);
        }
    }

    private static Exception addFailure(Exception failure, Exception exception) {
        if (failure == null) {
            return exception;
        }
        failure.addSuppressed(exception);
        return failure;
    }

}
