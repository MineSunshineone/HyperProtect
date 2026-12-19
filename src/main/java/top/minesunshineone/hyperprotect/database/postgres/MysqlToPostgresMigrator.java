package top.minesunshineone.hyperprotect.database.postgres;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * Streaming, keyset-paginated, checkpoint-resumable migrator from legacy CoreProtect MySQL
 * databases into HyperProtect PostgreSQL 17 / TimescaleDB.
 */
public final class MysqlToPostgresMigrator {

    public enum FilterMode {
        CLEAN,
        NONE
    }

    public record Options(
            String sourcePrefix,
            long minEpochSeconds,
            FilterMode filterMode,
            int batchSize,
            File checkpointFile) {
        public Options {
            sourcePrefix = TablePrefix.of(sourcePrefix).raw();
            batchSize = Math.max(500, Math.min(20_000, batchSize));
            filterMode = filterMode == null ? FilterMode.CLEAN : filterMode;
        }
    }

    public record ProgressSnapshot(
            boolean running,
            boolean completed,
            boolean cancelled,
            String currentTable,
            long migratedRows,
            long skippedRows,
            long elapsedMillis,
            String lastError) {
        public long rowsPerSecond() {
            long sec = Math.max(1L, elapsedMillis / 1000L);
            return (migratedRows + skippedRows) / sec;
        }
    }

    private static final Set<String> CLEAN_SKIP_ACTORS = Set.of(
            "#hopper", "#leaf_decay", "#water", "#tree", "#vine", "#mushroom", "#sculk"
    );

    private static final List<String> SEQUENCE_EVENT_TABLES = List.of(
            "block", "container", "entity_container", "item",
            "entity_interaction", "chat", "command", "session", "sign"
    );

    private static final List<String> IDENTITY_TABLES = List.of(
            "user", "username_log", "art_map", "entity_map", "material_map",
            "blockdata_map", "world", "entity", "entity_spawn", "skull", "version"
    );

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean(false);
    private static final AtomicLong MIGRATED_ROWS = new AtomicLong(0L);
    private static final AtomicLong SKIPPED_ROWS = new AtomicLong(0L);
    private static volatile String currentTable = "";
    private static volatile long startedAtMillis = 0L;
    private static volatile long finishedAtMillis = 0L;
    private static volatile boolean completed = false;
    private static volatile String lastError = null;

    private MysqlToPostgresMigrator() {
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }

    public static void requestStop() {
        CANCEL_REQUESTED.set(true);
    }

    public static ProgressSnapshot snapshot() {
        long now = RUNNING.get() ? System.currentTimeMillis() : (finishedAtMillis > 0L ? finishedAtMillis : System.currentTimeMillis());
        long elapsed = startedAtMillis > 0L ? Math.max(0L, now - startedAtMillis) : 0L;
        return new ProgressSnapshot(
                RUNNING.get(),
                completed,
                CANCEL_REQUESTED.get(),
                currentTable,
                MIGRATED_ROWS.get(),
                SKIPPED_ROWS.get(),
                elapsed,
                lastError
        );
    }

    public static boolean startAsync(Options options, Consumer<String> progressLogger) {
        return startAsync(options, progressLogger, false, null);
    }

    /** CLI time filters are relative; the absolute cutoff is pinned in the checkpoint. */
    public static boolean startRelativeWindowAsync(Options options, Consumer<String> progressLogger) {
        return startRelativeWindowAsync(options, progressLogger, null);
    }

    public static boolean startRelativeWindowAsync(Options options, Consumer<String> progressLogger, Runnable onFinished) {
        return startAsync(options, progressLogger, true, onFinished);
    }

    private static boolean startAsync(Options options, Consumer<String> progressLogger, boolean relativeWindow, Runnable onFinished) {
        if (!RUNNING.compareAndSet(false, true)) {
            return false;
        }
        CANCEL_REQUESTED.set(false);
        MIGRATED_ROWS.set(0L);
        SKIPPED_ROWS.set(0L);
        currentTable = "connecting";
        startedAtMillis = System.currentTimeMillis();
        finishedAtMillis = 0L;
        completed = false;
        lastError = null;

        try {
            Thread worker = new Thread(() -> {
                try {
                    runMigration(options, progressLogger, relativeWindow);
                }
                finally {
                    if (onFinished != null) onFinished.run();
                }
            }, "HyperProtect-Migrate");
            worker.setDaemon(true);
            worker.start();
            return true;
        }
        catch (RuntimeException | Error failure) {
            RUNNING.set(false);
            throw failure;
        }
    }

    private static void runMigration(Options options, Consumer<String> logger, boolean relativeWindow) {
        try {
            HikariConfig mysqlCfg = ConfigHandler.createMysqlReadOnlyHikariConfig();
            mysqlCfg.setPoolName("HyperProtect-Migrate-MySQL");
            mysqlCfg.setMaximumPoolSize(2);
            mysqlCfg.setMinimumIdle(1);
            try (HikariDataSource mysqlPool = new HikariDataSource(mysqlCfg);
                    Connection mysql = mysqlPool.getConnection();
                    Connection pg = Database.openMaintenanceConnection(true)) {
                if (pg == null) throw new SQLException("Unable to open PostgreSQL maintenance connection");
                mysql.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                mysql.setAutoCommit(false);
                Properties checkpoint = loadCheckpoint(options.checkpointFile());
                String identity = (relativeWindow ? "window:" : "since:") + ConfigHandler.mysqlJdbcUrl() + "|" + options.sourcePrefix() + "|" + options.filterMode() + "|" + options.minEpochSeconds();
                for (String required : List.of("world", "user", "material_map", "block")) {
                    if (!mysqlTableExists(mysql, options.sourcePrefix() + required)) throw new SQLException("Missing required source table: " + required);
                }
                long cutoff = relativeWindow && options.minEpochSeconds() > 0 ? Math.max(0, System.currentTimeMillis() / 1000L - options.minEpochSeconds()) : options.minEpochSeconds();
                String dst = stagingPrefix(pg, options.checkpointFile(), checkpoint, identity, cutoff);
                if (logger != null) logger.accept("Import staging prefix: " + dst + " (live tables remain unchanged)");
                var mode = PostgresSchema.initialize(pg, dst, ConfigHandler.databaseType, PostgresSchema.SchemaOptions.defaults(true)).effectiveMode();
                // The command supplies a relative time window. Freeze the cutoff across resumes.
                Options frozen = new Options(options.sourcePrefix(), Long.parseLong(checkpoint.getProperty("cutoff")), options.filterMode(), options.batchSize(), options.checkpointFile());
                execute(mysql, pg, dst, mode.isTimescaleDB(), frozen, logger);
                if (!CANCEL_REQUESTED.get()) {
                    try (Statement st = pg.createStatement()) { st.executeUpdate("UPDATE " + dst + "import_guard SET finished=true"); }
                    completed = true;
                }
            }
        }
        catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + net.coreprotect.utility.ErrorReporter.normalizeMessage(t.getMessage());
            if (logger != null) {
                logger.accept("Migration failed: " + lastError);
            }
        }
        finally {
            finishedAtMillis = System.currentTimeMillis();
            RUNNING.set(false);
        }
    }

    /**
     * Package-accessible entry point usable by unit/integration tests directly with JDBC connections.
     */
    static void execute(
            Connection mysql,
            Connection pg,
            String targetPrefixRaw,
            boolean isTimescale,
            Options options,
            Consumer<String> logger) throws Exception {
        String src = TablePrefix.of(options.sourcePrefix()).raw();
        String dst = TablePrefix.of(targetPrefixRaw).raw();
        Properties checkpoint = loadCheckpoint(options.checkpointFile());
        DeduplicationStore dedup = new DeduplicationStore();
        boolean prevAutoCommit = pg.getAutoCommit();
        pg.setAutoCommit(true);
        long lastReportAt = System.currentTimeMillis();
        Set<String> ensuredPartitions = new HashSet<>();

        try {
            // Refresh live target y-column types (INTEGER vs legacy compressed SMALLINT) from pg_attribute
            PostgresSchema.refreshLegacySmallIntYTables(pg, dst);

            // 1. Dimension / small lookup tables
            migrateSimpleIdTable(mysql, pg, src, dst, "world", "id", "world", options.batchSize(), checkpoint, options.checkpointFile());
            migrateSimpleIdTable(mysql, pg, src, dst, "art_map", "id", "art", options.batchSize(), checkpoint, options.checkpointFile());
            migrateSimpleIdTable(mysql, pg, src, dst, "entity_map", "id", "entity", options.batchSize(), checkpoint, options.checkpointFile());
            migrateSimpleIdTable(mysql, pg, src, dst, "material_map", "id", "material", options.batchSize(), checkpoint, options.checkpointFile());
            migrateBlockdataMap(mysql, pg, src, dst, options.batchSize(), checkpoint, options.checkpointFile());
            Set<Integer> skipUserIds = migrateUsers(mysql, pg, src, dst, options.filterMode(), options.batchSize(), checkpoint, options.checkpointFile());
            migrateUsernameLog(mysql, pg, src, dst, options.batchSize(), checkpoint, options.checkpointFile());
            migrateEntityBlobTable(mysql, pg, src, dst, options.batchSize(), checkpoint, options.checkpointFile());
            migrateEntitySpawnTable(mysql, pg, src, dst, options.batchSize(), checkpoint, options.checkpointFile());
            migrateSkullTable(mysql, pg, src, dst, dedup, options.batchSize(), checkpoint, options.checkpointFile());

            if (logger != null) {
                logger.accept("Lookup and entity tracking tables migrated; streaming event tables...");
            }

            // 2. High-volume append-only event tables
            lastReportAt = migrateBlockTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, dedup, skipUserIds, options, checkpoint, logger, lastReportAt);
            lastReportAt = migrateContainerTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, dedup, skipUserIds, options, checkpoint, logger, lastReportAt);
            lastReportAt = migrateEntityContainerTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, dedup, skipUserIds, options, checkpoint, logger, lastReportAt);
            lastReportAt = migrateItemTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, dedup, skipUserIds, options, checkpoint, logger, lastReportAt);
            lastReportAt = migrateEntityInteractionTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, options, checkpoint, logger, lastReportAt);
            lastReportAt = migrateSignTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, options, checkpoint, logger, lastReportAt);

            if (options.filterMode() == FilterMode.NONE) {
                lastReportAt = migrateMessageTable(mysql, pg, src, dst, "chat", isTimescale, ensuredPartitions, options, checkpoint, logger, lastReportAt);
                lastReportAt = migrateMessageTable(mysql, pg, src, dst, "command", isTimescale, ensuredPartitions, options, checkpoint, logger, lastReportAt);
                migrateSessionTable(mysql, pg, src, dst, isTimescale, ensuredPartitions, options, checkpoint, logger, lastReportAt);
            }

            // 3. Synchronize PostgreSQL sequences so new live writes never collide with migrated rowids
            if (!CANCEL_REQUESTED.get()) {
                currentTable = "sync-sequences";
                syncSequences(pg, dst);
                if (logger != null) {
                    ProgressSnapshot snap = snapshot();
                    logger.accept(String.format(Locale.ROOT,
                            "Migration completed! Migrated %,d rows, skipped %,d filtered rows in %.1fs (avg %,d rows/s). Validate staging prefix %s before switching table-prefix on a stopped server.",
                            snap.migratedRows(), snap.skippedRows(), snap.elapsedMillis() / 1000.0, snap.rowsPerSecond(), dst));
                }
            }
            else if (logger != null) {
                ProgressSnapshot snap = snapshot();
                logger.accept(String.format(Locale.ROOT,
                        "Migration paused with checkpoint saved (current table: %s, migrated: %,d rows). Run /hp migrate start later to resume.",
                        snap.currentTable(), snap.migratedRows()));
            }
        }
        finally {
            try {
                pg.setAutoCommit(prevAutoCommit);
            }
            catch (SQLException ignored) {
            }
        }
    }

    private static void migrateSimpleIdTable(
            Connection mysql, Connection pg, String src, String dst,
            String table, String idCol, String valCol,
            int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + table)) {
            return;
        }
        currentTable = table;
        long lastId = getCheckpoint(cp, table);
        String sql = "SELECT rowid, " + idCol + ", " + valCol + " FROM " + src + table
                + " WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + table + " (rowid, " + idCol + ", " + valCol + ") VALUES (?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sql);
                PreparedStatement ps = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        int rowId = rs.getInt(1);
                        lastId = rowId;
                        ps.setInt(1, rowId);
                        ps.setInt(2, rs.getInt(2));
                        String v = BinaryCodecSupport.sanitizePostgresText(rs.getString(3));
                        ps.setString(3, v == null ? "" : v);
                        ps.addBatch();
                        fetched++;
                    }
                }
                if (fetched == 0) break;
                ps.executeBatch();
                MIGRATED_ROWS.addAndGet(fetched);
                saveCheckpoint(cp, cpFile, table, lastId);
                if (fetched < batchSize) break;
            }
        }
    }

    private static void migrateBlockdataMap(
            Connection mysql, Connection pg, String src, String dst,
            int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "blockdata_map")) {
            return;
        }
        currentTable = "blockdata_map";
        long lastId = getCheckpoint(cp, "blockdata_map");
        boolean hasHash = mysqlColumnExists(mysql, src + "blockdata_map", "data_hash");
        String sql = hasHash
                ? "SELECT rowid, id, data_hash, data FROM " + src + "blockdata_map WHERE rowid > ? ORDER BY rowid ASC LIMIT ?"
                : "SELECT rowid, id, NULL, data FROM " + src + "blockdata_map WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "blockdata_map (rowid, id, data_hash, data) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sql);
                PreparedStatement ps = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        int rowId = rs.getInt(1);
                        lastId = rowId;
                        String data = BinaryCodecSupport.sanitizePostgresText(rs.getString(4));
                        if (data == null) data = "";
                        String hash = rs.getString(3);
                        if (hash == null || hash.length() != 64) {
                            hash = sha256Hex(data);
                        }
                        ps.setInt(1, rowId);
                        ps.setInt(2, rs.getInt(2));
                        ps.setString(3, hash);
                        ps.setString(4, data);
                        ps.addBatch();
                        fetched++;
                    }
                }
                if (fetched == 0) break;
                ps.executeBatch();
                MIGRATED_ROWS.addAndGet(fetched);
                saveCheckpoint(cp, cpFile, "blockdata_map", lastId);
                if (fetched < batchSize) break;
            }
        }
    }

    private static Set<Integer> migrateUsers(
            Connection mysql, Connection pg, String src, String dst,
            FilterMode filterMode, int batchSize, Properties cp, File cpFile) throws Exception {
        Set<Integer> skipIds = new HashSet<>();
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "user")) {
            return skipIds;
        }
        currentTable = "user";
        long lastId = getCheckpoint(cp, "user");
        if (lastId > 0L && filterMode == FilterMode.CLEAN) {
            String replaySql = "SELECT rowid, user FROM " + src + "user WHERE rowid > ? AND rowid <= ? ORDER BY rowid ASC LIMIT ?";
            try (PreparedStatement replay = mysql.prepareStatement(replaySql)) {
                long cursor = 0L;
                while (!CANCEL_REQUESTED.get() && cursor < lastId) {
                    replay.setLong(1, cursor);
                    replay.setLong(2, lastId);
                    replay.setInt(3, batchSize);
                    int seen = 0;
                    try (ResultSet rs = replay.executeQuery()) {
                        while (rs.next()) {
                            int rowId = rs.getInt(1);
                            cursor = rowId;
                            String name = BinaryCodecSupport.sanitizePostgresText(rs.getString(2));
                            if (name != null && CLEAN_SKIP_ACTORS.contains(name.toLowerCase(Locale.ROOT))) {
                                skipIds.add(rowId);
                            }
                            seen++;
                        }
                    }
                    if (seen < batchSize) break;
                }
            }
        }
        String sql = "SELECT rowid, time, user, uuid FROM " + src + "user WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "user (rowid, time, \"user\", uuid) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sql);
                PreparedStatement ps = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        int rowId = rs.getInt(1);
                        lastId = rowId;
                        String name = BinaryCodecSupport.sanitizePostgresText(rs.getString(3));
                        if (name == null) name = "";
                        if (filterMode == FilterMode.CLEAN && CLEAN_SKIP_ACTORS.contains(name.toLowerCase(Locale.ROOT))) {
                            skipIds.add(rowId);
                        }
                        ps.setInt(1, rowId);
                        ps.setLong(2, rs.getLong(2));
                        ps.setString(3, name);
                        String uuid = BinaryCodecSupport.sanitizePostgresText(rs.getString(4));
                        if (uuid == null || uuid.isBlank()) {
                            ps.setNull(4, Types.VARCHAR);
                        }
                        else {
                            ps.setString(4, uuid);
                        }
                        ps.addBatch();
                        fetched++;
                    }
                }
                if (fetched == 0) break;
                ps.executeBatch();
                MIGRATED_ROWS.addAndGet(fetched);
                saveCheckpoint(cp, cpFile, "user", lastId);
                if (fetched < batchSize) break;
            }
        }
        return skipIds;
    }

    private static void migrateUsernameLog(
            Connection mysql, Connection pg, String src, String dst,
            int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "username_log")) {
            return;
        }
        currentTable = "username_log";
        long lastId = getCheckpoint(cp, "username_log");
        String sql = "SELECT rowid, time, uuid, user FROM " + src + "username_log WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "username_log (rowid, time, uuid, \"user\") VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sql);
                PreparedStatement ps = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        int rowId = rs.getInt(1);
                        lastId = rowId;
                        ps.setInt(1, rowId);
                        ps.setLong(2, rs.getLong(2));
                        String uuid = BinaryCodecSupport.sanitizePostgresText(rs.getString(3));
                        String name = BinaryCodecSupport.sanitizePostgresText(rs.getString(4));
                        ps.setString(3, uuid == null ? "" : uuid);
                        ps.setString(4, name == null ? "" : name);
                        ps.addBatch();
                        fetched++;
                    }
                }
                if (fetched == 0) break;
                ps.executeBatch();
                MIGRATED_ROWS.addAndGet(fetched);
                saveCheckpoint(cp, cpFile, "username_log", lastId);
                if (fetched < batchSize) break;
            }
        }
    }

    private static void migrateEntityBlobTable(
            Connection mysql, Connection pg, String src, String dst,
            int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "entity")) {
            return;
        }
        currentTable = "entity";
        long lastId = getCheckpoint(cp, "entity");
        String sel = "SELECT rowid, time, data FROM " + src + "entity WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "entity (rowid, time, data) VALUES (?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                int validCount = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        int id = rs.getInt(1);
                        lastId = id;
                        byte[] data = sanitizeEntityData(rs.getBytes(3));
                        write.setInt(1, id);
                        write.setLong(2, rs.getLong(2));
                        if (data == null) write.setNull(3, Types.BINARY);
                        else write.setBytes(3, data);
                        write.addBatch();
                        validCount++;
                    }
                }
                if (fetched == 0) break;
                if (validCount > 0) {
                    write.executeBatch();
                    MIGRATED_ROWS.addAndGet(validCount);
                }
                saveCheckpoint(cp, cpFile, "entity", lastId);
                if (fetched < batchSize) break;
            }
        }
    }

    private static void migrateEntitySpawnTable(
            Connection mysql, Connection pg, String src, String dst,
            int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "entity_spawn")) {
            return;
        }
        currentTable = "entity_spawn";
        long lastId = getCheckpoint(cp, "entity_spawn");
        String sel = "SELECT rowid, time, block_rowid, kill_rowid, uuid, wid, current_wid, "
                + "origin_x, origin_y, origin_z, x, y, z, yaw, pitch, data, removed "
                + "FROM " + src + "entity_spawn WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "entity_spawn "
                + "(rowid, time, block_rowid, kill_rowid, uuid, wid, current_wid, origin_x, origin_y, origin_z, x, y, z, yaw, pitch, data, removed) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int fetched = 0;
                int validCount = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        int id = rs.getInt(1);
                        lastId = id;
                        UUID uuid = parseUuidQuietly(rs.getString(5));
                        if (uuid == null) {
                            SKIPPED_ROWS.incrementAndGet();
                            continue;
                        }
                        write.setInt(1, id);
                        write.setLong(2, rs.getLong(2));
                        Object br = rs.getObject(3);
                        if (br == null) write.setNull(3, Types.BIGINT); else write.setLong(3, ((Number) br).longValue());
                        Object kr = rs.getObject(4);
                        if (kr == null) write.setNull(4, Types.INTEGER); else write.setInt(4, ((Number) kr).intValue());
                        write.setObject(5, uuid);
                        write.setShort(6, rs.getShort(6));
                        write.setShort(7, rs.getShort(7));
                        write.setDouble(8, rs.getDouble(8));
                        write.setDouble(9, rs.getDouble(9));
                        write.setDouble(10, rs.getDouble(10));
                        write.setDouble(11, rs.getDouble(11));
                        write.setDouble(12, rs.getDouble(12));
                        write.setDouble(13, rs.getDouble(13));
                        write.setFloat(14, rs.getFloat(14));
                        write.setFloat(15, rs.getFloat(15));
                        byte[] data = sanitizeEntityData(rs.getBytes(16));
                        if (data == null) write.setNull(16, Types.BINARY); else write.setBytes(16, data);
                        write.setShort(17, rs.getShort(17));
                        write.addBatch();
                        validCount++;
                    }
                }
                if (fetched == 0) break;
                if (validCount > 0) {
                    write.executeBatch();
                    MIGRATED_ROWS.addAndGet(validCount);
                }
                saveCheckpoint(cp, cpFile, "entity_spawn", lastId);
                if (fetched < batchSize) break;
            }
        }
    }

    private static void migrateSkullTable(
            Connection mysql, Connection pg, String src, String dst,
            DeduplicationStore dedup, int batchSize, Properties cp, File cpFile) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "skull")) {
            return;
        }
        currentTable = "skull";
        long lastId = getCheckpoint(cp, "skull");
        boolean hasSkin = mysqlColumnExists(mysql, src + "skull", "skin");
        String sel = hasSkin
                ? "SELECT rowid, time, owner, skin FROM " + src + "skull WHERE rowid > ? ORDER BY rowid ASC LIMIT ?"
                : "SELECT rowid, time, owner, NULL FROM " + src + "skull WHERE rowid > ? ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "skull (rowid, time, profile_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING";
        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                read.setLong(1, lastId);
                read.setInt(2, batchSize);
                int count = 0;
                List<Integer> skullRowIds = new ArrayList<>(batchSize);
                List<Long> skullTimes = new ArrayList<>(batchSize);
                List<DeduplicationStore.SkullProfile> skullProfiles = new ArrayList<>(batchSize);
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        int id = rs.getInt(1);
                        lastId = id;
                        String owner = BinaryCodecSupport.sanitizePostgresText(rs.getString(3));
                        String skinStr = BinaryCodecSupport.sanitizePostgresText(rs.getString(4));
                        byte[] skinRaw = skinStr == null || skinStr.isEmpty() ? null : skinStr.getBytes(StandardCharsets.UTF_8);
                        skullRowIds.add(id);
                        skullTimes.add(rs.getLong(2));
                        skullProfiles.add(new DeduplicationStore.SkullProfile(owner, skinRaw));
                        count++;
                    }
                }
                if (count == 0) break;
                DeduplicationStore.WriteDictionary dict = dedup.new WriteDictionary(pg, dst);
                Integer[] profileIds = dict.profileIds(skullProfiles.toArray(DeduplicationStore.SkullProfile[]::new));
                dict.finished(true);
                for (int i = 0; i < count; i++) {
                    write.setInt(1, skullRowIds.get(i));
                    write.setLong(2, skullTimes.get(i));
                    write.setInt(3, profileIds[i]);
                    write.addBatch();
                }
                write.executeBatch();
                MIGRATED_ROWS.addAndGet(count);
                saveCheckpoint(cp, cpFile, "skull", lastId);
                if (count < batchSize) break;
            }
        }
    }

    private static long migrateBlockTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, DeduplicationStore dedup, Set<Integer> skipUsers, Options options,
            Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "block")) {
            return lastReportAt;
        }
        currentTable = "block";
        long lastId = getCheckpoint(cp, "block");
        boolean hasBlockData = mysqlColumnExists(mysql, src + "block", "blockdata");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, wid, x, y, z, type, data, meta, "
                + (hasBlockData ? "blockdata" : "NULL")
                + ", action, rolled_back FROM " + src + "block WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "block (rowid, time, \"user\", wid, x, y, z, type, data, meta_id, blockdata, action, rolled_back) "
                + "SELECT u.*, 0::smallint FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "block") + "[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::bytea[], ?::smallint[]) AS u "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>(options.batchSize());
                List<Long> times = new ArrayList<>(options.batchSize());
                List<Integer> users = new ArrayList<>(options.batchSize());
                List<Short> wids = new ArrayList<>(options.batchSize());
                List<Integer> xs = new ArrayList<>(options.batchSize());
                List<Integer> ys = new ArrayList<>(options.batchSize());
                List<Integer> zs = new ArrayList<>(options.batchSize());
                List<Integer> types = new ArrayList<>(options.batchSize());
                List<Integer> datas = new ArrayList<>(options.batchSize());
                List<byte[]> rawMetas = new ArrayList<>(options.batchSize());
                List<byte[]> blockDatas = new ArrayList<>(options.batchSize());
                List<Short> actions = new ArrayList<>(options.batchSize());
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        int user = rs.getInt(3);
                        if (!skipUsers.isEmpty() && skipUsers.contains(user)) {
                            SKIPPED_ROWS.incrementAndGet();
                            continue;
                        }
                        long time = rs.getLong(2);
                        byte[] meta = rs.getBytes(10);

                        rowIds.add(rowId);
                        times.add(time);
                        users.add(user);
                        wids.add(rs.getShort(4));
                        xs.add(rs.getInt(5));
                        ys.add(rs.getInt(6));
                        zs.add(rs.getInt(7));
                        types.add(rs.getInt(8));
                        datas.add(rs.getInt(9));
                        rawMetas.add((meta == null || meta.length == 0) ? null : meta);
                        blockDatas.add(rs.getBytes(11));
                        actions.add(rs.getShort(12));
                        collectRollbackState(rowId, time, rs.getShort(13), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                if (!rowIds.isEmpty()) {
                    Long[] metaIds = resolveItemMetaIdsBatch(pg, dst, dedup, rawMetas);
                    ensureNativePartitionsForTimes(pg, dst, "block", isTimescale, times, ensuredPartitions);
                    List<Array> bound = new ArrayList<>(12);
                    try {
                        bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 4, "int2", wids.toArray(Short[]::new));
                        bindUnnest(pg, write, bound, 5, "int4", xs.toArray(Integer[]::new));
                        bindYUnnest(pg, write, bound, 6, dst, "block", ys);
                        bindUnnest(pg, write, bound, 7, "int4", zs.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 8, "int4", types.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 9, "int4", datas.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 10, "bigint", metaIds);
                        bindUnnest(pg, write, bound, 11, "bytea", blockDatas.toArray(byte[][]::new));
                        bindUnnest(pg, write, bound, 12, "int2", actions.toArray(Short[]::new));
                        write.executeUpdate();
                    }
                    finally {
                        freeBoundArrays(write, bound);
                    }
                    insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_BLOCK, rbRowIds, rbTimes, rbStates);
                    MIGRATED_ROWS.addAndGet(rowIds.size());
                }
                saveCheckpoint(cp, options.checkpointFile(), "block", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateContainerTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, DeduplicationStore dedup, Set<Integer> skipUsers, Options options,
            Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "container")) {
            return lastReportAt;
        }
        currentTable = "container";
        long lastId = getCheckpoint(cp, "container");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, wid, x, y, z, type, data, amount, metadata, action, rolled_back "
                + "FROM " + src + "container WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "container (rowid, time, \"user\", wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT u.*, 0::smallint FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "container") + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[]) AS u "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>(options.batchSize());
                List<Long> times = new ArrayList<>(options.batchSize());
                List<Integer> users = new ArrayList<>(options.batchSize());
                List<Short> wids = new ArrayList<>(options.batchSize());
                List<Integer> xs = new ArrayList<>(options.batchSize());
                List<Integer> ys = new ArrayList<>(options.batchSize());
                List<Integer> zs = new ArrayList<>(options.batchSize());
                List<Integer> types = new ArrayList<>(options.batchSize());
                List<Integer> datas = new ArrayList<>(options.batchSize());
                List<Integer> amounts = new ArrayList<>(options.batchSize());
                List<byte[]> rawMetas = new ArrayList<>(options.batchSize());
                List<Short> actions = new ArrayList<>(options.batchSize());
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        int user = rs.getInt(3);
                        if (!skipUsers.isEmpty() && skipUsers.contains(user)) {
                            SKIPPED_ROWS.incrementAndGet();
                            continue;
                        }
                        long time = rs.getLong(2);
                        byte[] meta = rs.getBytes(11);

                        rowIds.add(rowId);
                        times.add(time);
                        users.add(user);
                        wids.add(rs.getShort(4));
                        xs.add(rs.getInt(5));
                        ys.add(rs.getInt(6));
                        zs.add(rs.getInt(7));
                        types.add(rs.getInt(8));
                        datas.add(rs.getInt(9));
                        amounts.add(rs.getInt(10));
                        rawMetas.add((meta == null || meta.length == 0) ? null : meta);
                        actions.add(rs.getShort(12));
                        collectRollbackState(rowId, time, rs.getShort(13), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                if (!rowIds.isEmpty()) {
                    Long[] metaIds = resolveItemMetaIdsBatch(pg, dst, dedup, rawMetas);
                    ensureNativePartitionsForTimes(pg, dst, "container", isTimescale, times, ensuredPartitions);
                    List<Array> bound = new ArrayList<>(12);
                    try {
                        bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 4, "int2", wids.toArray(Short[]::new));
                        bindUnnest(pg, write, bound, 5, "int4", xs.toArray(Integer[]::new));
                        bindYUnnest(pg, write, bound, 6, dst, "container", ys);
                        bindUnnest(pg, write, bound, 7, "int4", zs.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 8, "int4", types.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 9, "int4", datas.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 10, "int4", amounts.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 11, "bigint", metaIds);
                        bindUnnest(pg, write, bound, 12, "int2", actions.toArray(Short[]::new));
                        write.executeUpdate();
                    }
                    finally {
                        freeBoundArrays(write, bound);
                    }
                    insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_CONTAINER, rbRowIds, rbTimes, rbStates);
                    MIGRATED_ROWS.addAndGet(rowIds.size());
                }
                saveCheckpoint(cp, options.checkpointFile(), "container", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateEntityContainerTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, DeduplicationStore dedup, Set<Integer> skipUsers, Options options,
            Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "entity_container")) {
            return lastReportAt;
        }
        currentTable = "entity_container";
        long lastId = getCheckpoint(cp, "entity_container");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, entity_spawn_rowid, wid, x, y, z, type, data, amount, metadata, action, rolled_back "
                + "FROM " + src + "entity_container WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "entity_container (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT u.*, 0::smallint FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "entity_container") + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[]) AS u "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>(options.batchSize());
                List<Long> times = new ArrayList<>(options.batchSize());
                List<Integer> users = new ArrayList<>(options.batchSize());
                List<Integer> spawnIds = new ArrayList<>(options.batchSize());
                List<Short> wids = new ArrayList<>(options.batchSize());
                List<Integer> xs = new ArrayList<>(options.batchSize());
                List<Integer> ys = new ArrayList<>(options.batchSize());
                List<Integer> zs = new ArrayList<>(options.batchSize());
                List<Integer> types = new ArrayList<>(options.batchSize());
                List<Integer> datas = new ArrayList<>(options.batchSize());
                List<Integer> amounts = new ArrayList<>(options.batchSize());
                List<byte[]> rawMetas = new ArrayList<>(options.batchSize());
                List<Short> actions = new ArrayList<>(options.batchSize());
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        int user = rs.getInt(3);
                        if (!skipUsers.isEmpty() && skipUsers.contains(user)) {
                            SKIPPED_ROWS.incrementAndGet();
                            continue;
                        }
                        long time = rs.getLong(2);
                        byte[] meta = rs.getBytes(12);

                        rowIds.add(rowId);
                        times.add(time);
                        users.add(user);
                        spawnIds.add(rs.getInt(4));
                        wids.add(rs.getShort(5));
                        xs.add(rs.getInt(6));
                        ys.add(rs.getInt(7));
                        zs.add(rs.getInt(8));
                        types.add(rs.getInt(9));
                        datas.add(rs.getInt(10));
                        amounts.add(rs.getInt(11));
                        rawMetas.add((meta == null || meta.length == 0) ? null : meta);
                        actions.add(rs.getShort(13));
                        collectRollbackState(rowId, time, rs.getShort(14), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                if (!rowIds.isEmpty()) {
                    Long[] metaIds = resolveItemMetaIdsBatch(pg, dst, dedup, rawMetas);
                    ensureNativePartitionsForTimes(pg, dst, "entity_container", isTimescale, times, ensuredPartitions);
                    List<Array> bound = new ArrayList<>(13);
                    try {
                        bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 4, "int4", spawnIds.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 5, "int2", wids.toArray(Short[]::new));
                        bindUnnest(pg, write, bound, 6, "int4", xs.toArray(Integer[]::new));
                        bindYUnnest(pg, write, bound, 7, dst, "entity_container", ys);
                        bindUnnest(pg, write, bound, 8, "int4", zs.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 9, "int4", types.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 10, "int4", datas.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 11, "int4", amounts.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 12, "bigint", metaIds);
                        bindUnnest(pg, write, bound, 13, "int2", actions.toArray(Short[]::new));
                        write.executeUpdate();
                    }
                    finally {
                        freeBoundArrays(write, bound);
                    }
                    insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_ENTITY_CONTAINER, rbRowIds, rbTimes, rbStates);
                    MIGRATED_ROWS.addAndGet(rowIds.size());
                }
                saveCheckpoint(cp, options.checkpointFile(), "entity_container", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateItemTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, DeduplicationStore dedup, Set<Integer> skipUsers, Options options,
            Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "item")) {
            return lastReportAt;
        }
        currentTable = "item";
        long lastId = getCheckpoint(cp, "item");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, wid, x, y, z, type, data, amount, action, rolled_back "
                + "FROM " + src + "item WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "item (rowid, time, \"user\", wid, x, y, z, type, meta_id, amount, action, rolled_back) "
                + "SELECT u.*, 0::smallint FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "item") + "[], ?::int[], ?::int[], ?::bigint[], ?::int[], ?::smallint[]) AS u "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>(options.batchSize());
                List<Long> times = new ArrayList<>(options.batchSize());
                List<Integer> users = new ArrayList<>(options.batchSize());
                List<Short> wids = new ArrayList<>(options.batchSize());
                List<Integer> xs = new ArrayList<>(options.batchSize());
                List<Integer> ys = new ArrayList<>(options.batchSize());
                List<Integer> zs = new ArrayList<>(options.batchSize());
                List<Integer> types = new ArrayList<>(options.batchSize());
                List<byte[]> rawMetas = new ArrayList<>(options.batchSize());
                List<Integer> amounts = new ArrayList<>(options.batchSize());
                List<Short> actions = new ArrayList<>(options.batchSize());
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        int user = rs.getInt(3);
                        if (!skipUsers.isEmpty() && skipUsers.contains(user)) {
                            SKIPPED_ROWS.incrementAndGet();
                            continue;
                        }
                        long time = rs.getLong(2);
                        byte[] meta = rs.getBytes(9);

                        rowIds.add(rowId);
                        times.add(time);
                        users.add(user);
                        wids.add(rs.getShort(4));
                        xs.add(rs.getInt(5));
                        ys.add(rs.getInt(6));
                        zs.add(rs.getInt(7));
                        types.add(rs.getInt(8));
                        rawMetas.add((meta == null || meta.length == 0) ? null : meta);
                        amounts.add(rs.getInt(10));
                        actions.add(rs.getShort(11));
                        collectRollbackState(rowId, time, rs.getShort(12), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                if (!rowIds.isEmpty()) {
                    Long[] metaIds = resolveItemMetaIdsBatch(pg, dst, dedup, rawMetas);
                    ensureNativePartitionsForTimes(pg, dst, "item", isTimescale, times, ensuredPartitions);
                    List<Array> bound = new ArrayList<>(11);
                    try {
                        bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                        bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 4, "int2", wids.toArray(Short[]::new));
                        bindUnnest(pg, write, bound, 5, "int4", xs.toArray(Integer[]::new));
                        bindYUnnest(pg, write, bound, 6, dst, "item", ys);
                        bindUnnest(pg, write, bound, 7, "int4", zs.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 8, "int4", types.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 9, "bigint", metaIds);
                        bindUnnest(pg, write, bound, 10, "int4", amounts.toArray(Integer[]::new));
                        bindUnnest(pg, write, bound, 11, "int2", actions.toArray(Short[]::new));
                        write.executeUpdate();
                    }
                    finally {
                        freeBoundArrays(write, bound);
                    }
                    insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_ITEM, rbRowIds, rbTimes, rbStates);
                    MIGRATED_ROWS.addAndGet(rowIds.size());
                }
                saveCheckpoint(cp, options.checkpointFile(), "item", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateEntityInteractionTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, Options options, Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "entity_interaction")) {
            return lastReportAt;
        }
        currentTable = "entity_interaction";
        long lastId = getCheckpoint(cp, "entity_interaction");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, entity_spawn_rowid, wid, x, y, z, type, action, metadata, rolled_back "
                + "FROM " + src + "entity_interaction WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "entity_interaction (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, action, metadata, rolled_back) "
                + "SELECT u.*, 0::smallint FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "entity_interaction") + "[], ?::int[], ?::int[], ?::smallint[], ?::bytea[]) AS u "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>(options.batchSize());
                List<Long> times = new ArrayList<>(options.batchSize());
                List<Integer> users = new ArrayList<>(options.batchSize());
                List<Integer> spawnIds = new ArrayList<>(options.batchSize());
                List<Short> wids = new ArrayList<>(options.batchSize());
                List<Integer> xs = new ArrayList<>(options.batchSize());
                List<Integer> ys = new ArrayList<>(options.batchSize());
                List<Integer> zs = new ArrayList<>(options.batchSize());
                List<Integer> types = new ArrayList<>(options.batchSize());
                List<Short> actions = new ArrayList<>(options.batchSize());
                List<byte[]> metas = new ArrayList<>(options.batchSize());
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        long time = rs.getLong(2);
                        rowIds.add(rowId);
                        times.add(time);
                        users.add(rs.getInt(3));
                        spawnIds.add(rs.getInt(4));
                        wids.add(rs.getShort(5));
                        xs.add(rs.getInt(6));
                        ys.add(rs.getInt(7));
                        zs.add(rs.getInt(8));
                        types.add(rs.getInt(9));
                        actions.add(rs.getShort(10));
                        metas.add(sanitizeInteractionMetadata(rs.getBytes(11)));
                        collectRollbackState(rowId, time, rs.getShort(12), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                ensureNativePartitionsForTimes(pg, dst, "entity_interaction", isTimescale, times, ensuredPartitions);
                List<Array> bound = new ArrayList<>(11);
                try {
                    bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 4, "int4", spawnIds.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 5, "int2", wids.toArray(Short[]::new));
                    bindUnnest(pg, write, bound, 6, "int4", xs.toArray(Integer[]::new));
                    bindYUnnest(pg, write, bound, 7, dst, "entity_interaction", ys);
                    bindUnnest(pg, write, bound, 8, "int4", zs.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 9, "int4", types.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 10, "int2", actions.toArray(Short[]::new));
                    bindUnnest(pg, write, bound, 11, "bytea", metas.toArray(byte[][]::new));
                    write.executeUpdate();
                }
                finally {
                    freeBoundArrays(write, bound);
                }
                insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_ENTITY_INTERACTION, rbRowIds, rbTimes, rbStates);
                MIGRATED_ROWS.addAndGet(rowIds.size());
                saveCheckpoint(cp, options.checkpointFile(), "entity_interaction", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateSignTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, Options options, Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "sign")) {
            return lastReportAt;
        }
        currentTable = "sign";
        long lastId = getCheckpoint(cp, "sign");
        boolean hasModernSign = mysqlColumnExists(mysql, src + "sign", "waxed");
        boolean hasRolledBack = mysqlColumnExists(mysql, src + "sign", "rolled_back");
        String rbSelect = hasRolledBack ? ", rolled_back " : ", 0 ";
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = hasModernSign
                ? "SELECT rowid, time, user, wid, x, y, z, action, color, color_secondary, data, waxed, face, "
                        + "line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8" + rbSelect
                        + "FROM " + src + "sign WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?"
                : "SELECT rowid, time, user, wid, x, y, z, action, color, 0, data, 0, 0, "
                        + "line_1, line_2, line_3, line_4, NULL, NULL, NULL, NULL" + rbSelect
                        + "FROM " + src + "sign WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "sign "
                + "(rowid, time, \"user\", wid, x, y, z, action, color, color_secondary, data, waxed, face, "
                + "line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8, rolled_back) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0) ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                int fetched = 0;
                List<Object[]> rows = new ArrayList<>();
                List<Long> signTimes = new ArrayList<>();
                List<Long> rbRowIds = new ArrayList<>();
                List<Long> rbTimes = new ArrayList<>();
                List<Short> rbStates = new ArrayList<>();
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        long time = rs.getLong(2);
                        signTimes.add(time);
                        Object[] row = new Object[21];
                        row[0] = rowId;
                        row[1] = time;
                        row[2] = rs.getInt(3);
                        row[3] = rs.getShort(4);
                        row[4] = rs.getInt(5);
                        row[5] = rs.getInt(6);
                        row[6] = rs.getInt(7);
                        row[7] = rs.getShort(8);
                        row[8] = rs.getInt(9);
                        row[9] = rs.getInt(10);
                        row[10] = rs.getShort(11);
                        row[11] = rs.getShort(12);
                        row[12] = rs.getShort(13);
                        for (int i = 0; i < 8; i++) {
                            row[13 + i] = BinaryCodecSupport.sanitizePostgresText(rs.getString(14 + i));
                        }
                        rows.add(row);
                        collectRollbackState(rowId, time, rs.getShort(22), rbRowIds, rbTimes, rbStates);
                    }
                }
                if (fetched == 0) break;
                ensureNativePartitionsForTimes(pg, dst, "sign", isTimescale, signTimes, ensuredPartitions);
                for (Object[] r : rows) {
                    write.setLong(1, (Long) r[0]);
                    write.setLong(2, (Long) r[1]);
                    write.setInt(3, (Integer) r[2]);
                    write.setShort(4, (Short) r[3]);
                    write.setInt(5, (Integer) r[4]);
                    int signY = (Integer) r[5];
                    if (PostgresSchema.usesLegacySmallIntY(dst, "sign")) {
                        write.setShort(6, PostgresSchema.clampSmallInt(signY));
                    }
                    else {
                        write.setInt(6, signY);
                    }
                    write.setInt(7, (Integer) r[6]);
                    write.setShort(8, (Short) r[7]);
                    write.setInt(9, (Integer) r[8]);
                    write.setInt(10, (Integer) r[9]);
                    write.setShort(11, (Short) r[10]);
                    write.setShort(12, (Short) r[11]);
                    write.setShort(13, (Short) r[12]);
                    for (int i = 0; i < 8; i++) {
                        String line = (String) r[13 + i];
                        if (line == null) write.setNull(14 + i, Types.VARCHAR);
                        else write.setString(14 + i, line);
                    }
                    write.addBatch();
                }
                write.executeBatch();
                insertRollbackStates(pg, dst, PostgresRollbackState.TABLE_SIGN, rbRowIds, rbTimes, rbStates);
                MIGRATED_ROWS.addAndGet(rows.size());
                saveCheckpoint(cp, options.checkpointFile(), "sign", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateMessageTable(
            Connection mysql, Connection pg, String src, String dst, String table, boolean isTimescale,
            Set<String> ensuredPartitions, Options options, Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + table)) {
            return lastReportAt;
        }
        currentTable = table;
        long lastId = getCheckpoint(cp, table);
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, wid, x, y, z, message FROM " + src + table
                + " WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + table + " (rowid, time, \"user\", wid, x, y, z, message) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, table) + "[], ?::int[], ?::text[]) "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>();
                List<Long> times = new ArrayList<>();
                List<Integer> users = new ArrayList<>();
                List<Short> wids = new ArrayList<>();
                List<Integer> xs = new ArrayList<>();
                List<Integer> ys = new ArrayList<>();
                List<Integer> zs = new ArrayList<>();
                List<String> msgs = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        long time = rs.getLong(2);
                        String m = BinaryCodecSupport.sanitizePostgresText(rs.getString(8));
                        rowIds.add(rowId);
                        times.add(time);
                        users.add(rs.getInt(3));
                        wids.add(rs.getShort(4));
                        xs.add(rs.getInt(5));
                        ys.add(rs.getInt(6));
                        zs.add(rs.getInt(7));
                        if ("command".equals(table)) m = net.coreprotect.listener.player.PlayerCommandListener.sanitizeAndRedactCommand(m);
                        msgs.add(m == null ? "" : m);
                    }
                }
                if (fetched == 0) break;
                ensureNativePartitionsForTimes(pg, dst, table, isTimescale, times, ensuredPartitions);
                List<Array> bound = new ArrayList<>(8);
                try {
                    bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 4, "int2", wids.toArray(Short[]::new));
                    bindUnnest(pg, write, bound, 5, "int4", xs.toArray(Integer[]::new));
                    bindYUnnest(pg, write, bound, 6, dst, table, ys);
                    bindUnnest(pg, write, bound, 7, "int4", zs.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 8, "text", msgs.toArray(String[]::new));
                    write.executeUpdate();
                }
                finally {
                    freeBoundArrays(write, bound);
                }
                MIGRATED_ROWS.addAndGet(rowIds.size());
                saveCheckpoint(cp, options.checkpointFile(), table, lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static long migrateSessionTable(
            Connection mysql, Connection pg, String src, String dst, boolean isTimescale,
            Set<String> ensuredPartitions, Options options, Properties cp, Consumer<String> logger, long lastReportAt) throws Exception {
        if (CANCEL_REQUESTED.get() || !mysqlTableExists(mysql, src + "session")) {
            return lastReportAt;
        }
        currentTable = "session";
        long lastId = getCheckpoint(cp, "session");
        String timeFilter = options.minEpochSeconds() > 0L ? " AND time >= ?" : "";
        String sel = "SELECT rowid, time, user, wid, x, y, z, action FROM " + src + "session "
                + "WHERE rowid > ?" + timeFilter + " ORDER BY rowid ASC LIMIT ?";
        String ins = "INSERT INTO " + dst + "session (rowid, time, \"user\", wid, x, y, z, action) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yArrayType(dst, "session") + "[], ?::int[], ?::smallint[]) "
                + "ON CONFLICT DO NOTHING";

        try (PreparedStatement read = mysql.prepareStatement(sel);
                PreparedStatement write = pg.prepareStatement(ins)) {
            while (!CANCEL_REQUESTED.get()) {
                int p = 1;
                read.setLong(p++, lastId);
                if (options.minEpochSeconds() > 0L) read.setLong(p++, options.minEpochSeconds());
                read.setInt(p, options.batchSize());

                List<Long> rowIds = new ArrayList<>();
                List<Long> times = new ArrayList<>();
                List<Integer> users = new ArrayList<>();
                List<Short> wids = new ArrayList<>();
                List<Integer> xs = new ArrayList<>();
                List<Integer> ys = new ArrayList<>();
                List<Integer> zs = new ArrayList<>();
                List<Short> actions = new ArrayList<>();

                int fetched = 0;
                try (ResultSet rs = read.executeQuery()) {
                    while (rs.next()) {
                        fetched++;
                        long rowId = rs.getLong(1);
                        lastId = rowId;
                        long time = rs.getLong(2);
                        rowIds.add(rowId);
                        times.add(time);
                        users.add(rs.getInt(3));
                        wids.add(rs.getShort(4));
                        xs.add(rs.getInt(5));
                        ys.add(rs.getInt(6));
                        zs.add(rs.getInt(7));
                        actions.add(rs.getShort(8));
                    }
                }
                if (fetched == 0) break;
                ensureNativePartitionsForTimes(pg, dst, "session", isTimescale, times, ensuredPartitions);
                List<Array> bound = new ArrayList<>(8);
                try {
                    bindUnnest(pg, write, bound, 1, "bigint", rowIds.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 2, "bigint", times.toArray(Long[]::new));
                    bindUnnest(pg, write, bound, 3, "int4", users.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 4, "int2", wids.toArray(Short[]::new));
                    bindUnnest(pg, write, bound, 5, "int4", xs.toArray(Integer[]::new));
                    bindYUnnest(pg, write, bound, 6, dst, "session", ys);
                    bindUnnest(pg, write, bound, 7, "int4", zs.toArray(Integer[]::new));
                    bindUnnest(pg, write, bound, 8, "int2", actions.toArray(Short[]::new));
                    write.executeUpdate();
                }
                finally {
                    freeBoundArrays(write, bound);
                }
                MIGRATED_ROWS.addAndGet(rowIds.size());
                saveCheckpoint(cp, options.checkpointFile(), "session", lastId);
                lastReportAt = maybeReportProgress(logger, lastReportAt);
                if (fetched < options.batchSize()) break;
            }
        }
        return lastReportAt;
    }

    private static void collectRollbackState(
            long rowId, long time, short rolledBack,
            List<Long> rbRowIds, List<Long> rbTimes, List<Short> rbStates) {
        if (rolledBack >= 1 && rolledBack <= 3) {
            rbRowIds.add(rowId);
            rbTimes.add(time);
            rbStates.add(rolledBack);
        }
    }

    private static void insertRollbackStates(
            Connection pg, String dst, short tableId,
            List<Long> rowIds, List<Long> times, List<Short> states) throws SQLException {
        if (rowIds.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO " + dst + "rollback_state (table_id, event_rowid, event_time, rolled_back) "
                + "SELECT ?, u.event_rowid, u.event_time, u.rolled_back "
                + "FROM UNNEST(?::bigint[], ?::bigint[], ?::smallint[]) AS u(event_rowid, event_time, rolled_back) "
                + "ON CONFLICT (table_id, event_rowid) DO UPDATE "
                + "SET event_time = EXCLUDED.event_time, rolled_back = EXCLUDED.rolled_back";
        try (PreparedStatement ps = pg.prepareStatement(sql)) {
            ps.setShort(1, tableId);
            Array idArr = pg.createArrayOf("bigint", rowIds.toArray(Long[]::new));
            Array timeArr = pg.createArrayOf("bigint", times.toArray(Long[]::new));
            Array stateArr = pg.createArrayOf("int2", states.toArray(Short[]::new));
            try {
                ps.setArray(2, idArr);
                ps.setArray(3, timeArr);
                ps.setArray(4, stateArr);
                ps.executeUpdate();
            }
            finally {
                idArr.free();
                timeArr.free();
                stateArr.free();
            }
        }
    }

    static void syncSequences(Connection pg, String dst) throws SQLException {
        try (Statement st = pg.createStatement()) {
            for (String table : SEQUENCE_EVENT_TABLES) {
                st.execute("SELECT setval('" + dst + table + "_rowid_seq', GREATEST(COALESCE((SELECT MAX(rowid) FROM " + dst + table + "), 0), 1), true)");
            }
            for (String table : IDENTITY_TABLES) {
                st.execute("SELECT setval(pg_get_serial_sequence('" + dst + table + "', 'rowid'), GREATEST(COALESCE((SELECT MAX(rowid) FROM " + dst + table + "), 0), 1), true)");
            }
        }
        // Imports use dedicated staging sequences; do not reset the active writer's allocator.
    }

    private static Long[] resolveItemMetaIdsBatch(
            Connection pg, String dst, DeduplicationStore dedup, List<byte[]> rawMetas) throws SQLException {
        boolean anyMeta = false;
        for (byte[] meta : rawMetas) {
            if (meta != null) {
                if (!net.coreprotect.utility.serialize.ItemMetaCodec.isEncoded(meta)
                        && !net.coreprotect.utility.serialize.BlockMetaCodec.isEncoded(meta)) {
                    throw new SQLException("Unsupported legacy metadata in " + currentTable
                            + "; staging is incomplete. Convert the source format before cutover.");
                }
                anyMeta = true;
            }
        }
        if (!anyMeta) {
            return new Long[rawMetas.size()];
        }
        DeduplicationStore.WriteDictionary dict = dedup.new WriteDictionary(pg, dst);
        Long[] resolved = dict.itemIds(rawMetas.toArray(byte[][]::new));
        dict.finished(true);
        return resolved;
    }

    private static final long MIN_REASONABLE_PARTITION_EPOCH = 946_684_800L; // 2000-01-01T00:00:00Z

    static void ensureNativePartitionsForTimes(
            Connection pg, String dst, String table, boolean isTimescale,
            java.util.Collection<Long> epochTimes, Set<String> ensuredCache) throws SQLException {
        if (isTimescale || epochTimes == null || epochTimes.isEmpty()) {
            return;
        }
        PostgresSchema.SchemaOptions schemaOptions = PostgresSchema.SchemaOptions.defaults(true);
        long stepSeconds = PostgresSchema.chunkIntervalSecondsForTable(table, schemaOptions);
        long maxReasonableEpoch = System.currentTimeMillis() / 1000L + 366L * 86_400L;
        String safePrefix = PostgresSchema.validatePrefix(dst);
        String fullTable = safePrefix + table;
        java.util.TreeSet<Long> distinctBuckets = new java.util.TreeSet<>();
        for (Long raw : epochTimes) {
            if (raw == null) {
                continue;
            }
            long t = raw.longValue();
            // Out-of-range dirty timestamps (e.g. 0, negative, or millisecond garbage) route safely to _default.
            if (t < MIN_REASONABLE_PARTITION_EPOCH || t > maxReasonableEpoch) {
                continue;
            }
            distinctBuckets.add(Math.floorDiv(t, stepSeconds) * stepSeconds);
        }
        if (distinctBuckets.isEmpty()) {
            return;
        }
        List<String> statements = new ArrayList<>();
        List<String> pendingNames = new ArrayList<>();
        for (long from : distinctBuckets) {
            String partName = NativePartitions.partitionName(fullTable, from);
            if (ensuredCache != null && ensuredCache.contains(partName)) {
                continue;
            }
            statements.addAll(PostgresSchema.buildNativePartitionStatementsForRange(
                    safePrefix, table, from, from, schemaOptions));
            pendingNames.add(partName);
        }
        if (statements.isEmpty()) {
            return;
        }
        try (Statement st = pg.createStatement()) {
            NativePartitions.executeNativePartitionStatements(pg, st, statements);
        }
        if (ensuredCache != null) {
            ensuredCache.addAll(pendingNames);
        }
    }

    static void ensureNativePartitions(Connection pg, String dst, String table, boolean isTimescale, long minEpoch, long maxEpoch) throws SQLException {
        if (isTimescale || minEpoch == Long.MAX_VALUE || maxEpoch < minEpoch) {
            return;
        }
        long maxReasonableEpoch = System.currentTimeMillis() / 1000L + 366L * 86_400L;
        long clampedMin = Math.max(MIN_REASONABLE_PARTITION_EPOCH, minEpoch);
        long clampedMax = Math.min(maxReasonableEpoch, maxEpoch);
        if (clampedMax < clampedMin) {
            return;
        }
        List<String> statements = PostgresSchema.buildNativePartitionStatementsForRange(
                dst, table, clampedMin, clampedMax, PostgresSchema.SchemaOptions.defaults(true));
        try (Statement st = pg.createStatement()) {
            NativePartitions.executeNativePartitionStatements(pg, st, statements);
        }
    }

    private static byte[] sanitizeEntityData(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        return net.coreprotect.utility.serialize.EntityDataCodec.isEncoded(raw) ? raw : null;
    }

    private static byte[] sanitizeInteractionMetadata(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        if (net.coreprotect.utility.serialize.EntityDataCodec.isEncoded(raw)
                || net.coreprotect.utility.serialize.ItemMetaCodec.isEncoded(raw)
                || net.coreprotect.utility.serialize.BlockMetaCodec.isEncoded(raw)) {
            return raw;
        }
        return null;
    }

    private static String yArrayType(String dst, String table) {
        return PostgresSchema.usesLegacySmallIntY(dst, table) ? "smallint" : "int";
    }

    private static void bindYUnnest(Connection pg, PreparedStatement ps, List<Array> bound, int index, String dst, String table, List<Integer> ys) throws SQLException {
        if (PostgresSchema.usesLegacySmallIntY(dst, table)) {
            Short[] clamped = new Short[ys.size()];
            for (int i = 0; i < ys.size(); i++) {
                clamped[i] = PostgresSchema.clampSmallInt(ys.get(i));
            }
            bindUnnest(pg, ps, bound, index, "int2", clamped);
        }
        else {
            bindUnnest(pg, ps, bound, index, "int4", ys.toArray(Integer[]::new));
        }
    }

    private static void bindUnnest(Connection pg, PreparedStatement ps, List<Array> bound, int index, String pgType, Object[] values) throws SQLException {
        Array arr = pg.createArrayOf(pgType, values);
        bound.add(arr);
        ps.setArray(index, arr);
    }

    private static void freeBoundArrays(PreparedStatement ps, List<Array> bound) {
        for (Array arr : bound) {
            try {
                arr.free();
            }
            catch (SQLException ignored) {
            }
        }
        try {
            ps.clearParameters();
        }
        catch (SQLException ignored) {
        }
    }

    private static boolean mysqlTableExists(Connection mysql, String tableName) throws SQLException {
        String sql = "SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ? LIMIT 1";
        try (PreparedStatement ps = mysql.prepareStatement(sql)) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean mysqlColumnExists(Connection mysql, String tableName, String columnName) throws SQLException {
        String sql = "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ? LIMIT 1";
        try (PreparedStatement ps = mysql.prepareStatement(sql)) {
            ps.setString(1, tableName);
            ps.setString(2, columnName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static UUID parseUuidQuietly(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long maybeReportProgress(Consumer<String> logger, long lastReportAt) {
        long now = System.currentTimeMillis();
        if (logger != null && now - lastReportAt >= 5_000L) {
            ProgressSnapshot snap = snapshot();
            logger.accept(String.format(Locale.ROOT,
                    "Migration progress [%s]: migrated %,d rows, filtered %,d rows (%,d rows/s)",
                    snap.currentTable(), snap.migratedRows(), snap.skippedRows(), snap.rowsPerSecond()));
            return now;
        }
        return lastReportAt;
    }

    public static void ensureImportComplete(Connection pg, String configuredPrefix) throws SQLException {
        String dst = TablePrefix.of(configuredPrefix).raw();
        if (!dst.matches("hpi_[0-9a-f]{14}_")) return;
        try (Statement st = pg.createStatement(); ResultSet rows = st.executeQuery("SELECT finished FROM " + dst + "import_guard")) {
            if (!rows.next() || !rows.getBoolean(1)) throw new SQLException("Refusing to activate an incomplete staging import");
        }
    }

    static String stagingPrefix(Connection pg, File file, Properties cp, String source, long cutoff) throws Exception {
        if (file == null) throw new IOException("Migration requires a durable checkpoint");
        String token = cp.getProperty("import.id");
        boolean fresh = token == null;
        if (fresh && (file.exists() || !cp.isEmpty())) throw new IOException("Unbound legacy checkpoint; reset it before starting an isolated import");
        if (fresh) token = java.util.UUID.randomUUID().toString();
        String dst = "hpi_" + java.util.UUID.fromString(token).toString().replace("-", "").substring(0, 14) + "_";
        if (dst.equals(ConfigHandler.prefix)) throw new SQLException("Cannot import into the active table prefix");
        if (fresh) {
            try (PreparedStatement query = pg.prepareStatement("SELECT 1 FROM pg_class WHERE relnamespace=current_schema()::regnamespace AND starts_with(relname::text, ?) LIMIT 1")) {
                query.setString(1, dst);
                try (ResultSet rows = query.executeQuery()) { if (rows.next()) throw new SQLException("Staging prefix already in use"); }
            }
            try (Statement st = pg.createStatement()) { st.execute("CREATE TABLE " + dst + "import_guard (token uuid PRIMARY KEY, finished boolean NOT NULL DEFAULT false)"); }
            try (PreparedStatement insert = pg.prepareStatement("INSERT INTO " + dst + "import_guard(token) VALUES (?::uuid)")) {
                insert.setString(1, token);
                insert.executeUpdate();
            }
            cp.setProperty("import.id", token);
            cp.setProperty("source", source);
            cp.setProperty("cutoff", Long.toString(cutoff));
            persistCheckpoint(cp, file);
        }
        else {
            if (!source.equals(cp.getProperty("source"))) throw new IOException("Checkpoint source or filters changed; start a separate import");
            try (PreparedStatement check = pg.prepareStatement("SELECT 1 FROM " + dst + "import_guard WHERE token=?::uuid AND NOT finished")) {
                check.setString(1, token);
                try (ResultSet rows = check.executeQuery()) { if (!rows.next()) throw new SQLException("Unknown or already completed import"); }
            }
        }
        return dst;
    }

    private static Properties loadCheckpoint(File file) throws IOException {
        Properties props = new Properties();
        if (file != null && file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) { props.load(in); }
        }
        return props;
    }

    private static long getCheckpoint(Properties cp, String table) {
        String val = cp.getProperty("last_rowid." + table);
        if (val == null || val.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(val.trim());
        }
        catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static void saveCheckpoint(Properties cp, File file, String table, long lastId) {
        cp.setProperty("last_rowid." + table, Long.toString(lastId));
        if (file == null) {
            return;
        }
        persistCheckpoint(cp, file);
    }

    private static void persistCheckpoint(Properties cp, File file) {
        java.nio.file.Path path = file.toPath().toAbsolutePath();
        try {
            java.nio.file.Files.createDirectories(path.getParent());
            var tmp = java.nio.file.Files.createTempFile(path.getParent(), "import-", ".tmp");
            try {
                try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                    cp.store(out, "HyperProtect isolated import");
                    out.getFD().sync();
                }
                java.nio.file.Files.move(tmp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            finally { java.nio.file.Files.deleteIfExists(tmp); }
        }
        catch (IOException failure) { throw new java.io.UncheckedIOException("Cannot persist import checkpoint", failure); }
    }
}
