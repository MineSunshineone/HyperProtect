package top.minesunshineone.hyperprotect.database.postgres;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;
import org.postgresql.util.ByteStreamWriter;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerEntitySpawnUpdates;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseResources;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * High-throughput PostgreSQL 17+ / TimescaleDB {@link ConsumerWriteBatch} implementation.
 *
 * <ul>
 *   <li>High-volume tables ({@code block}, {@code container}, {@code entity_container}, {@code item}) buffer typed
 *       rows with client-allocated Hi-Lo {@code rowid}s ({@link PostgresHiLoSequence}) and flush via
 *       pgjdbc {@code COPY ... FROM STDIN (FORMAT BINARY)} ({@link PostgresBinaryCopyEncoder}) for large batches
 *       (&ge; {@link #COPY_BINARY_MIN_ROWS}), or single-RTT {@code INSERT INTO ... SELECT * FROM UNNEST(...)} for
 *       small/medium batches.</li>
 *   <li>Failed batches automatically isolate poison rows via {@code SAVEPOINT} binary-split bisection so one bad row
 *       never aborts an entire 1,000-row batch.</li>
 *   <li>Rollback status updates are routed exclusively to {@link PostgresRollbackState} ({@code co_rollback_state}),
 *       keeping all event tables 100% Append-Only.</li>
 *   <li>Lower-volume tables and mapping-cache staging share the same transaction via {@link RelationalConsumerWriteBatch}.</li>
 * </ul>
 */
public final class PostgresCopyWriteBatch implements ConsumerWriteBatch {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    public static final int DEFAULT_FLUSH_THRESHOLD = 1000;
    public static final int COPY_BINARY_MIN_ROWS = 64;


    public record BlockRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, int data, byte[] meta, byte[] blockData, short action, short rolledBack) {
    }

    public record ContainerRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, int data, int amount, byte[] metadata, short action, short rolledBack) {
    }

    public record EntityContainerRow(
            long rowId, long time, int userId, int entitySpawnRowId, short worldId, int x, int y, int z,
            int type, int data, int amount, byte[] metadata, short action, short rolledBack) {
    }

    public record ItemRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, byte[] data, int amount, short action, short rolledBack) {
    }

    private final Connection connection;
    private final DatabaseType databaseType;
    private final String prefix;
    private final PostgresHiLoSequence hiLo;
    private final RelationalConsumerWriteBatch delegate;
    private SQLException deferredFlushFailure;
    private final int flushThreshold;
    private final int copyMinRows;

    private final List<BlockRow> blockBuffer = new ArrayList<>(256);
    private final List<ContainerRow> containerBuffer = new ArrayList<>(256);
    private final List<EntityContainerRow> entityContainerBuffer = new ArrayList<>(128);
    private final List<ItemRow> itemBuffer = new ArrayList<>(128);

    private final DeduplicationStore.WriteDictionary dictionary;
    private record SkullRow(int rowId, long time, DeduplicationStore.SkullProfile profile) {}
    private final java.util.ArrayDeque<Integer> skullIds = new java.util.ArrayDeque<>();
    private final List<SkullRow> skullBuffer = new ArrayList<>();
    private final String blockSequenceName;
    private final String containerSequenceName;
    private final String entityContainerSequenceName;
    private final String itemSequenceName;
    private boolean inTransaction = false;
    private int savepointCounter = 0;

    public PostgresCopyWriteBatch(Connection connection, DatabaseType databaseType) throws SQLException {
        this(connection, databaseType, ConfigHandler.prefix, sharedHiLo(), DEFAULT_FLUSH_THRESHOLD, COPY_BINARY_MIN_ROWS);
    }

    public PostgresCopyWriteBatch(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            PostgresHiLoSequence hiLo,
            int flushThreshold,
            int copyMinRows) throws SQLException {
        this.connection = Objects.requireNonNull(connection, "connection");
        TablePrefix tables = TablePrefix.of(prefix);
        this.prefix = tables.raw();
        this.blockSequenceName = PostgresHiLoSequence.sequenceName(this.prefix, "block");
        this.containerSequenceName = PostgresHiLoSequence.sequenceName(this.prefix, "container");
        this.entityContainerSequenceName = PostgresHiLoSequence.sequenceName(this.prefix, "entity_container");
        this.itemSequenceName = PostgresHiLoSequence.sequenceName(this.prefix, "item");
        this.dictionary = Database.deduplicationStore().new WriteDictionary(connection, this.prefix);
        this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
        this.hiLo = Objects.requireNonNull(hiLo, "hiLo");
        this.flushThreshold = Math.max(1, flushThreshold);
        this.copyMinRows = Math.max(1, copyMinRows);
        this.delegate = new RelationalConsumerWriteBatch(connection, databaseType, tables);
    }

    public static PostgresHiLoSequence sharedHiLo() {
        return DatabaseResources.active().hiLo();
    }

    @Override
    public void begin() throws Exception {
        clearBuffers();
        deferredFlushFailure = null;
        delegate.begin();
        inTransaction = true;
    }

    @Override
    public boolean commit() throws Exception {
        try {
            flushAllHighVolumeBuffers();
        }
        catch (SQLException exception) {
            clearBuffers();
            inTransaction = false;
            delegate.rollback();
            throw exception;
        }
        boolean committed = delegate.commit();
        inTransaction = false;
        dictionary.finished(committed && delegate.writesCommitted());
        return committed;
    }

    @Override
    public boolean wasCommitAttempted() {
        return delegate.wasCommitAttempted();
    }

    @Override
    public boolean wasCommitDefinitelyRejected() {
        return delegate.wasCommitDefinitelyRejected();
    }

    @Override
    public Throwable getCommitFailure() {
        return delegate.getCommitFailure();
    }

    @Override
    public Throwable getDeferredFlushFailure() {
        return deferredFlushFailure != null ? deferredFlushFailure : delegate.getDeferredFlushFailure();
    }

    @Override
    public void rollback() {
        clearBuffers();
        inTransaction = false;
        delegate.rollback();
    }

    @Override
    public void executeAtomically(String name, Database.SavepointOperation operation) throws Exception {
        flushDeferred(this::flushAllHighVolumeBuffers);
        try {
            delegate.executeAtomically(name, () -> {
                operation.execute();
                flushAllHighVolumeBuffers();
            });
        }
        catch (Exception exception) {
            clearBuffers();
            throw exception;
        }
    }

    @Override
    public int resolveUserId(String user, String uuid) throws Exception {
        return delegate.resolveUserId(BinaryCodecSupport.sanitizePostgresText(user), BinaryCodecSupport.sanitizePostgresText(uuid));
    }

    @Override
    public void recordUsername(String user, String uuid, int retainHistory, int time) throws Exception {
        delegate.recordUsername(BinaryCodecSupport.sanitizePostgresText(user), BinaryCodecSupport.sanitizePostgresText(uuid), retainHistory, time);
    }

    @Override
    public void updateDatabaseLock(int status, int time) throws Exception {
        // PostgreSQL uses session-level PostgresAdvisoryLock; keep no-op or delegate only if table lock requested.
    }

    @Override
    public void addReference(ReferenceKind kind, int batchCount, int id, String value) throws Exception {
        delegate.addReference(kind, batchCount, id, BinaryCodecSupport.sanitizePostgresText(value));
    }

    static short smallint(int value) throws SQLException {
        if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
            throw new SQLException("Audit value outside the PostgreSQL SMALLINT range: " + value, "22003");
        }
        return (short) value;
    }

    public static long toPostgresEpochSeconds(int rawTime) {
        if (rawTime >= 0) {
            return rawTime;
        }
        // Small negative values (e.g. -1 sentinels) clamp to 0 rather than wrapping to year 2106;
        // post-2038 wrapped unsigned 32-bit epoch values (< -86400) widen cleanly via unsigned conversion.
        return rawTime < -86_400 ? Integer.toUnsignedLong(rawTime) : 0L;
    }

    @Override
    public void addBlock(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, blockSequenceName);
        blockBuffer.add(new BlockRow(
                rowId, toPostgresEpochSeconds(time), userId, smallint(worldId), x, y, z,
                type, data, meta, blockData, smallint(action), smallint(rolledBack)));
        if (blockBuffer.size() >= flushThreshold) {
            flushDeferred(this::flushBlocks);
        }
    }

    @Override
    public long addBlockReturningId(int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        long rowId = allocateBlockRowId();
        addBlockWithAllocatedId(rowId, time, userId, worldId, x, y, z, type, data, meta, blockData, action, rolledBack);
        return rowId;
    }

    @Override
    public boolean supportsPreallocatedBlockId() {
        return true;
    }

    @Override
    public long allocateBlockRowId() throws Exception {
        return hiLo.nextId(connection, blockSequenceName);
    }

    @Override
    public void addBlockWithAllocatedId(long rowId, int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        if (rowId <= 0L) {
            throw new IllegalArgumentException("Pre-allocated block rowId must be positive: " + rowId);
        }
        blockBuffer.add(new BlockRow(
                rowId, toPostgresEpochSeconds(time), userId, smallint(worldId), x, y, z,
                type, data, meta, blockData, smallint(action), smallint(rolledBack)));
        // rowId is allocated client-side via Hi-Lo and no FK or same-tx SELECT requires premature
        // visibility before commit; preserve full binary COPY batches and per-flush savepoints.
        if (blockBuffer.size() >= flushThreshold) {
            flushDeferred(this::flushBlocks);
        }
    }

    @Override
    public int addSkull(int time, String owner, String skin) throws Exception {
        String cleanSkin = BinaryCodecSupport.sanitizePostgresText(skin);
        if (skullIds.isEmpty()) {
            try (var reserve = connection.prepareStatement("SELECT nextval(pg_get_serial_sequence(?, 'rowid')) FROM generate_series(1,32)")) {
                reserve.setString(1, prefix + "skull");
                try (var rs = reserve.executeQuery()) {
                    while (rs.next()) {
                        long nextId = rs.getLong(1);
                        if (rs.wasNull() || nextId <= 0L) {
                            throw new SQLException("Unable to allocate skull rowid from pg_get_serial_sequence for " + prefix + "skull");
                        }
                        skullIds.add(Math.toIntExact(nextId));
                    }
                }
            }
            if (skullIds.isEmpty()) {
                throw new SQLException("Skull sequence reservation returned no IDs for " + prefix + "skull");
            }
        }
        int id = skullIds.removeFirst();
        skullBuffer.add(new SkullRow(id, toPostgresEpochSeconds(time), new DeduplicationStore.SkullProfile(
                BinaryCodecSupport.sanitizePostgresText(owner), cleanSkin == null ? null : cleanSkin.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        if (skullBuffer.size() >= flushThreshold) flushDeferred(this::flushSkulls);
        return id;
    }

    @Override
    public void addContainer(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, containerSequenceName);
        containerBuffer.add(new ContainerRow(
                rowId, toPostgresEpochSeconds(time), userId, smallint(worldId), x, y, z,
                type, data, amount, metadata, smallint(action), smallint(rolledBack)));
        if (containerBuffer.size() >= flushThreshold) {
            flushDeferred(this::flushContainers);
        }
    }

    @Override
    public void addEntityContainer(int batchCount, int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, entityContainerSequenceName);
        entityContainerBuffer.add(new EntityContainerRow(
                rowId, toPostgresEpochSeconds(time), userId, entitySpawnRowId, smallint(worldId), x, y, z,
                type, data, amount, metadata, smallint(action), smallint(rolledBack)));
        if (entityContainerBuffer.size() >= flushThreshold) {
            flushDeferred(this::flushEntityContainers);
        }
    }

    @Override
    public void addItem(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, byte[] data, int amount, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, itemSequenceName);
        itemBuffer.add(new ItemRow(
                rowId, toPostgresEpochSeconds(time), userId, smallint(worldId), x, y, z,
                type, data, amount, smallint(action), smallint(rolledBack)));
        if (itemBuffer.size() >= flushThreshold) {
            flushDeferred(this::flushItems);
        }
    }

    @Override
    public void addChat(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        delegate.addChat(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "chat", y), z, BinaryCodecSupport.sanitizePostgresText(message));
    }

    @Override
    public void addCommand(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        delegate.addCommand(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "command", y), z, BinaryCodecSupport.sanitizePostgresText(message));
    }

    @Override
    public void addSession(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action) throws Exception {
        delegate.addSession(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "session", y), z, action);
    }

    @Override
    public void addSign(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action, int color, int colorSecondary, int data, int waxed, int face, String[] lines) throws Exception {
        String[] clean = new String[lines.length];
        for (int i = 0; i < lines.length; i++) {
            clean[i] = BinaryCodecSupport.sanitizePostgresText(lines[i]);
        }
        delegate.addSign(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "sign", y), z, action, color, colorSecondary, data, waxed, face, clean);
    }

    @Override
    public int addEntity(int time, byte[] data) throws Exception {
        return delegate.addEntity(time, data);
    }

    @Override
    public int addEntitySpawn(int time, Long blockRowId, Integer killRowId, UUID uuid, int originWorldId, int currentWorldId, double originX, double originY, double originZ, double currentX, double currentY, double currentZ, float yaw, float pitch, byte[] data, int removed) throws Exception {
        return delegate.addEntitySpawn(time, blockRowId, killRowId, uuid, originWorldId, currentWorldId, originX, originY, originZ, currentX, currentY, currentZ, yaw, pitch, data, removed);
    }

    @Override
    public void linkEntitySpawnBlock(int trackingRowId, long blockRowId) throws Exception {
        delegate.linkEntitySpawnBlock(trackingRowId, blockRowId);
    }

    @Override
    public void linkEntitySpawnKill(UUID uuid, int killRowId) throws Exception {
        delegate.linkEntitySpawnKill(uuid, killRowId);
    }

    @Override
    public boolean checkpointEntitySpawn(int trackingRowId, int worldId, double x, double y, double z, float yaw, float pitch) throws Exception {
        return delegate.checkpointEntitySpawn(trackingRowId, worldId, x, y, z, yaw, pitch);
    }

    @Override
    public void addEntityInteraction(int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int action, byte[] metadata, int rolledBack) throws Exception {
        delegate.addEntityInteraction(time, userId, entitySpawnRowId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "entity_interaction", y), z, type, action, metadata, rolledBack);
    }

    @Override
    public void updateRolledBack(int target, int rolledBack, List<Long> rowIds) throws Exception {
        short tableId = PostgresRollbackState.tableIdForTarget(target);
        PostgresRollbackState.applyByRowIds(connection, prefix, tableId, rolledBack, rowIds, System.currentTimeMillis() / 1000L);
    }

    @Override
    public void updateRolledBackRows(int target, int rolledBack, List<Object[]> rows) throws Exception {
        short tableId = PostgresRollbackState.tableIdForTarget(target);
        PostgresRollbackState.applyForRows(connection, prefix, tableId, rolledBack, rows, System.currentTimeMillis() / 1000L);
    }

    @Override
    public ConsumerEntitySpawnUpdates entitySpawnUpdates() throws Exception {
        return delegate.entitySpawnUpdates();
    }

    @Override
    public void close() throws Exception {
        clearBuffers();
        if (inTransaction) {
            inTransaction = false;
            try {
                delegate.rollback();
            }
            catch (RuntimeException ignored) {
            }
        }
        delegate.close();
    }

    @FunctionalInterface
    private interface Flush { void run() throws SQLException; }

    private void flushDeferred(Flush flush) throws SQLException {
        try {
            flush.run();
        }
        catch (SQLException failure) {
            deferredFlushFailure = failure;
            throw failure;
        }
    }

    public void flushAllHighVolumeBuffers() throws SQLException {
        flushSkulls();
        flushBlocks();
        flushContainers();
        flushEntityContainers();
        flushItems();
    }

    private void clearBuffers() {
        dictionary.finished(false);
        skullBuffer.clear();
        blockBuffer.clear();
        containerBuffer.clear();
        entityContainerBuffer.clear();
        itemBuffer.clear();
    }

    private void flushSkulls() throws SQLException {
        if (skullBuffer.isEmpty()) return;
        Integer[] profiles = dictionary.profileIds(skullBuffer.stream().map(SkullRow::profile).toArray(DeduplicationStore.SkullProfile[]::new));
        List<Array> arrays = new ArrayList<>(3);
        try (var insert = connection.prepareStatement("INSERT INTO " + prefix + "skull(rowid,time,profile_id) SELECT * FROM unnest(?::int[],?::bigint[],?::int[])")) {
            bindArray(insert, 1, "int4", skullBuffer.stream().map(SkullRow::rowId).toArray(Integer[]::new), arrays);
            bindArray(insert, 2, "bigint", skullBuffer.stream().map(SkullRow::time).toArray(Long[]::new), arrays);
            bindArray(insert, 3, "int4", profiles, arrays);
            insert.executeUpdate();
        }
        finally {
            freeArrays(arrays);
        }
        skullBuffer.clear();
    }

    private void flushBlocks() throws SQLException {
        if (blockBuffer.isEmpty()) {
            return;
        }
        List<BlockRow> rows = new ArrayList<>(blockBuffer);
        blockBuffer.clear();
        flushWithBisect("block", rows, this::writeBlocksChunk);
    }

    private void flushContainers() throws SQLException {
        if (containerBuffer.isEmpty()) {
            return;
        }
        List<ContainerRow> rows = new ArrayList<>(containerBuffer);
        containerBuffer.clear();
        flushWithBisect("container", rows, this::writeContainersChunk);
    }

    private void flushEntityContainers() throws SQLException {
        if (entityContainerBuffer.isEmpty()) {
            return;
        }
        List<EntityContainerRow> rows = new ArrayList<>(entityContainerBuffer);
        entityContainerBuffer.clear();
        flushWithBisect("entity_container", rows, this::writeEntityContainersChunk);
    }

    private void flushItems() throws SQLException {
        if (itemBuffer.isEmpty()) {
            return;
        }
        List<ItemRow> rows = new ArrayList<>(itemBuffer);
        itemBuffer.clear();
        flushWithBisect("item", rows, this::writeItemsChunk);
    }

    @FunctionalInterface
    interface ChunkWriter<T> {
        void write(List<T> rows) throws SQLException;
    }

    <T> void flushWithBisect(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        // begin() sends SQL BEGIN, so pgjdbc's autoCommit flag alone is not sufficient.
        // A savepoint must not span two flushes: writes on this connection between them
        // (identities, skulls, rollback state, etc.) cannot be replayed by the COPY writer.
        if (inTransaction || !connection.getAutoCommit()) {
            bisectWithSavepoint(tableName, rows, writer);
        }
        else {
            flushDirectWithAutoCommitBisect(tableName, rows, writer);
        }
    }

    private <T> void flushDirectWithAutoCommitBisect(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        try {
            writer.write(rows);
            return;
        }
        catch (SQLException failure) {
            dictionary.finished(false);
            String state = failure.getSQLState();
            if (state == null || !state.startsWith("22")) {
                throw failure;
            }
            if (rows.size() == 1) {
                LOGGER.warning("Isolated and skipped poison row in " + prefix + tableName + ": " + net.coreprotect.utility.ErrorReporter.normalizeMessage(failure.getMessage()));
                return;
            }
        }
        int mid = rows.size() / 2;
        flushDirectWithAutoCommitBisect(tableName, rows.subList(0, mid), writer);
        flushDirectWithAutoCommitBisect(tableName, rows.subList(mid, rows.size()), writer);
    }

    private <T> void bisectWithSavepoint(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        String spName = "hp_batch_" + (++savepointCounter);
        try (Statement sp = connection.createStatement()) {
            sp.execute("SAVEPOINT " + spName);
            try {
                writer.write(rows);
                sp.execute("RELEASE SAVEPOINT " + spName);
                return;
            }
            catch (SQLException failure) {
                try {
                    sp.execute("ROLLBACK TO SAVEPOINT " + spName);
                    dictionary.finished(false);
                    sp.execute("RELEASE SAVEPOINT " + spName);
                }
                catch (SQLException rollbackError) {
                    failure.addSuppressed(rollbackError);
                    throw failure;
                }
                String state = failure.getSQLState();
                if (state == null || !state.startsWith("22")) {
                    throw failure;
                }
                if (rows.size() == 1) {
                    LOGGER.warning("Isolated and skipped poison row in " + prefix + tableName + ": " + net.coreprotect.utility.ErrorReporter.normalizeMessage(failure.getMessage()));
                    return;
                }
            }
        }
        int mid = rows.size() / 2;
        bisectWithSavepoint(tableName, rows.subList(0, mid), writer);
        bisectWithSavepoint(tableName, rows.subList(mid, rows.size()), writer);
    }

    private void writeBlocksChunk(List<BlockRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(BlockRow::meta).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "block");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            PostgresBinaryCopyEncoder payload = encodeBlocksBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "block (rowid, time, \"user\", wid, x, y, z, type, data, meta_id, blockdata, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertBlocksUnnest(rows, ids, legacySmallIntY);
    }

    private void writeContainersChunk(List<ContainerRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(ContainerRow::metadata).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "container");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            PostgresBinaryCopyEncoder payload = encodeContainersBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "container (rowid, time, \"user\", wid, x, y, z, type, data, amount, meta_id, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertContainersUnnest(rows, ids, legacySmallIntY);
    }

    private void writeEntityContainersChunk(List<EntityContainerRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(EntityContainerRow::metadata).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "entity_container");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            PostgresBinaryCopyEncoder payload = encodeEntityContainersBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "entity_container (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, data, amount, meta_id, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertEntityContainersUnnest(rows, ids, legacySmallIntY);
    }

    private void writeItemsChunk(List<ItemRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(ItemRow::data).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "item");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            PostgresBinaryCopyEncoder payload = encodeItemsBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "item (rowid, time, \"user\", wid, x, y, z, type, meta_id, amount, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertItemsUnnest(rows, ids, legacySmallIntY);
    }

    public static byte[] encodeBlocksBinaryCopy(List<BlockRow> rows) {
        return encodeBlocksBinaryCopy(rows, null, false).finish();
    }

    public static byte[] encodeBlocksBinaryCopy(List<BlockRow> rows, boolean legacySmallIntY) {
        return encodeBlocksBinaryCopy(rows, null, legacySmallIntY).finish();
    }

    private static PostgresBinaryCopyEncoder encodeBlocksBinaryCopy(List<BlockRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        // Header/trailer + fixed fields, plus actual variable data. A 96-byte estimate used to
        // grow even for plain 100-byte block rows. Include metadata IDs only on the live path.
        long bytes = 21L + rows.size() * (legacySmallIntY ? 98L : 100L);
        for (BlockRow r : rows) {
            if (r.blockData() != null) bytes += r.blockData().length;
            if (ids == null && r.meta() != null) bytes += r.meta().length;
        }
        if (ids != null) {
            for (Long id : ids) if (id != null) bytes += Long.BYTES;
        }
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(Math.toIntExact(bytes));
        for (BlockRow r : rows) {
            enc.startRow(13);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            if (ids == null) enc.writeBytea(r.meta());
            else enc.writeNullableLong(ids[i++]);
            enc.writeBytea(r.blockData());
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc;
    }

    public static byte[] encodeContainersBinaryCopy(List<ContainerRow> rows) {
        return encodeContainersBinaryCopy(rows, null, false).finish();
    }

    public static byte[] encodeContainersBinaryCopy(List<ContainerRow> rows, boolean legacySmallIntY) {
        return encodeContainersBinaryCopy(rows, null, legacySmallIntY).finish();
    }

    private static PostgresBinaryCopyEncoder encodeContainersBinaryCopy(List<ContainerRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(21 + rows.size() * 112);
        for (ContainerRow r : rows) {
            enc.startRow(13);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            enc.writeInt(r.amount());
            if (ids == null) enc.writeBytea(r.metadata());
            else enc.writeNullableLong(ids[i++]);
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc;
    }

    public static byte[] encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows) {
        return encodeEntityContainersBinaryCopy(rows, null, false).finish();
    }

    public static byte[] encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows, boolean legacySmallIntY) {
        return encodeEntityContainersBinaryCopy(rows, null, legacySmallIntY).finish();
    }

    private static PostgresBinaryCopyEncoder encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(21 + rows.size() * 120);
        for (EntityContainerRow r : rows) {
            enc.startRow(14);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeInt(r.entitySpawnRowId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            enc.writeInt(r.amount());
            if (ids == null) enc.writeBytea(r.metadata());
            else enc.writeNullableLong(ids[i++]);
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc;
    }

    public static byte[] encodeItemsBinaryCopy(List<ItemRow> rows) {
        return encodeItemsBinaryCopy(rows, null, false).finish();
    }

    public static byte[] encodeItemsBinaryCopy(List<ItemRow> rows, boolean legacySmallIntY) {
        return encodeItemsBinaryCopy(rows, null, legacySmallIntY).finish();
    }

    private static PostgresBinaryCopyEncoder encodeItemsBinaryCopy(List<ItemRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(21 + rows.size() * 104);
        for (ItemRow r : rows) {
            enc.startRow(12);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            if (ids == null) enc.writeBytea(r.data());
            else enc.writeNullableLong(ids[i++]);
            enc.writeInt(r.amount());
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc;
    }

    private static void writeYBinary(PostgresBinaryCopyEncoder enc, int y, boolean legacySmallIntY) {
        if (legacySmallIntY) {
            enc.writeSmallInt(PostgresSchema.clampSmallInt(y));
        }
        else {
            enc.writeInt(y);
        }
    }

    private void bindYArray(PreparedStatement ps, int index, Integer[] ys, boolean legacySmallIntY, List<Array> allocated) throws SQLException {
        if (legacySmallIntY) {
            Short[] clamped = new Short[ys.length];
            for (int i = 0; i < ys.length; i++) {
                clamped[i] = PostgresSchema.clampSmallInt(ys[i]);
            }
            bindArray(ps, index, "int2", clamped, allocated);
        }
        else {
            bindArray(ps, index, "int4", ys, allocated);
        }
    }

    private void insertBlocksUnnest(List<BlockRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        byte[][] blockDatas = new byte[n][];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            BlockRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            blockDatas[i] = r.blockData();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "block (rowid, time, \"user\", wid, x, y, z, type, data, meta_id, blockdata, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::bytea[], ?::smallint[], ?::smallint[])";
        List<Array> arrays = new ArrayList<>(13);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds, arrays);
            bindArray(ps, 2, "bigint", times, arrays);
            bindArray(ps, 3, "int4", users, arrays);
            bindArray(ps, 4, "int2", wids, arrays);
            bindArray(ps, 5, "int4", xs, arrays);
            bindYArray(ps, 6, ys, legacySmallIntY, arrays);
            bindArray(ps, 7, "int4", zs, arrays);
            bindArray(ps, 8, "int4", types, arrays);
            bindArray(ps, 9, "int4", datas, arrays);
            bindArray(ps, 10, "bigint", ids, arrays);
            bindArray(ps, 11, "bytea", blockDatas, arrays);
            bindArray(ps, 12, "int2", actions, arrays);
            bindArray(ps, 13, "int2", rolledBacks, arrays);
            ps.executeUpdate();
        }
        finally {
            freeArrays(arrays);
        }
    }

    private void insertContainersUnnest(List<ContainerRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            ContainerRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "container (rowid, time, \"user\", wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[], ?::smallint[])";
        List<Array> arrays = new ArrayList<>(13);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds, arrays);
            bindArray(ps, 2, "bigint", times, arrays);
            bindArray(ps, 3, "int4", users, arrays);
            bindArray(ps, 4, "int2", wids, arrays);
            bindArray(ps, 5, "int4", xs, arrays);
            bindYArray(ps, 6, ys, legacySmallIntY, arrays);
            bindArray(ps, 7, "int4", zs, arrays);
            bindArray(ps, 8, "int4", types, arrays);
            bindArray(ps, 9, "int4", datas, arrays);
            bindArray(ps, 10, "int4", amounts, arrays);
            bindArray(ps, 11, "bigint", ids, arrays);
            bindArray(ps, 12, "int2", actions, arrays);
            bindArray(ps, 13, "int2", rolledBacks, arrays);
            ps.executeUpdate();
        }
        finally {
            freeArrays(arrays);
        }
    }

    private void insertEntityContainersUnnest(List<EntityContainerRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Integer[] spawnIds = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            EntityContainerRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            spawnIds[i] = r.entitySpawnRowId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "entity_container (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[], ?::smallint[])";
        List<Array> arrays = new ArrayList<>(14);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds, arrays);
            bindArray(ps, 2, "bigint", times, arrays);
            bindArray(ps, 3, "int4", users, arrays);
            bindArray(ps, 4, "int4", spawnIds, arrays);
            bindArray(ps, 5, "int2", wids, arrays);
            bindArray(ps, 6, "int4", xs, arrays);
            bindYArray(ps, 7, ys, legacySmallIntY, arrays);
            bindArray(ps, 8, "int4", zs, arrays);
            bindArray(ps, 9, "int4", types, arrays);
            bindArray(ps, 10, "int4", datas, arrays);
            bindArray(ps, 11, "int4", amounts, arrays);
            bindArray(ps, 12, "bigint", ids, arrays);
            bindArray(ps, 13, "int2", actions, arrays);
            bindArray(ps, 14, "int2", rolledBacks, arrays);
            ps.executeUpdate();
        }
        finally {
            freeArrays(arrays);
        }
    }

    private void insertItemsUnnest(List<ItemRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            ItemRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "item (rowid, time, \"user\", wid, x, y, z, type, meta_id, amount, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::bigint[], ?::int[], ?::smallint[], ?::smallint[])";
        List<Array> arrays = new ArrayList<>(12);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds, arrays);
            bindArray(ps, 2, "bigint", times, arrays);
            bindArray(ps, 3, "int4", users, arrays);
            bindArray(ps, 4, "int2", wids, arrays);
            bindArray(ps, 5, "int4", xs, arrays);
            bindYArray(ps, 6, ys, legacySmallIntY, arrays);
            bindArray(ps, 7, "int4", zs, arrays);
            bindArray(ps, 8, "int4", types, arrays);
            bindArray(ps, 9, "bigint", ids, arrays);
            bindArray(ps, 10, "int4", amounts, arrays);
            bindArray(ps, 11, "int2", actions, arrays);
            bindArray(ps, 12, "int2", rolledBacks, arrays);
            ps.executeUpdate();
        }
        finally {
            freeArrays(arrays);
        }
    }

    private void bindArray(PreparedStatement ps, int index, String sqlType, Object[] values, List<Array> allocated) throws SQLException {
        Array array = connection.createArrayOf(sqlType, values);
        allocated.add(array);
        ps.setArray(index, array);
    }

    private static void freeArrays(List<Array> arrays) {
        for (Array array : arrays) {
            if (array != null) {
                try {
                    array.free();
                }
                catch (SQLException ignored) {
                }
            }
        }
        arrays.clear();
    }

    private boolean canUseBinaryCopy() {
        try {
            return connection.isWrapperFor(BaseConnection.class);
        }
        catch (SQLException exception) {
            return false;
        }
    }

    private void executeCopyIn(String copySql, PostgresBinaryCopyEncoder encoder) throws SQLException {
        try {
            BaseConnection pgConn = connection.unwrap(BaseConnection.class);
            CopyManager copyManager = new CopyManager(pgConn);
            ByteBuffer payload = encoder.payload();
            // A single CopyData frame avoids pgJDBC's temporary stream buffer. Bound the
            // server-side frame size for unusually large metadata and preserve streaming there.
            if (payload.remaining() <= 1024 * 1024) {
                copyManager.copyIn(copySql, ByteStreamWriter.of(payload));
            }
            else {
                copyManager.copyIn(copySql, new ByteArrayInputStream(payload.array(), 0, payload.remaining()));
            }
        }
        catch (IOException exception) {
            throw new SQLException("PostgreSQL COPY BINARY stream failed", exception);
        }
    }
}
