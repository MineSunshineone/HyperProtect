package top.minesunshineone.hyperprotect.database.postgres;

import static top.minesunshineone.hyperprotect.database.postgres.PostgresSchema.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.capability.PostgresVersionProfile;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Pure table, index, hypertable and columnstore DDL generation for PostgreSQL 17/18+ and TimescaleDB. */
final class PostgresDdl {
    private PostgresDdl() {}

    /**
     * Generates all core DDL statements (sequences, event tables, dimension tables, deduplication tables,
     * rollback override table, and standard indexes) for the specified effective PG mode, assuming LZ4 TOAST support.
     */
    static List<String> buildCoreDdlStatements(String prefix, DatabaseType effectiveMode, SchemaOptions options) {
        return buildCoreDdlStatements(prefix, effectiveMode, options, true);
    }

    static List<String> buildCoreDdlStatements(String prefix, DatabaseType effectiveMode, SchemaOptions options,
            PostgresVersionProfile profile) {
        boolean lz4Supported = profile == null || profile.lz4ToastSupported();
        return buildCoreDdlStatements(prefix, effectiveMode, options, lz4Supported);
    }

    /**
     * Generates all core DDL statements with version/build-gated {@code BYTEA} TOAST compression
     * ({@code BYTEA COMPRESSION lz4} when {@code lz4ToastSupported} is true, portable {@code BYTEA} otherwise).
     * Explicit {@code GENERATED ALWAYS AS (...) STORED} is preserved for PostgreSQL 18+ compatibility.
     */
    static List<String> buildCoreDdlStatements(String prefix, DatabaseType effectiveMode, SchemaOptions options,
            boolean lz4ToastSupported) {
        String p = validatePrefix(prefix);
        boolean nativePartitioned = effectiveMode == DatabaseType.POSTGRESQL;
        String partitionClause = nativePartitioned ? " PARTITION BY RANGE (time)" : "";
        String byteaType = PostgresVersionProfile.byteaColumnType(lz4ToastSupported);

        List<String> ddl = new ArrayList<>(64);

        // 1. Hi-Lo sequences (INCREMENT BY 1000) for client-side rowid allocation (COPY BINARY friendly)
        for (String table : ALL_EVENT_TABLES) {
            ddl.add("CREATE SEQUENCE IF NOT EXISTS " + p + table + "_rowid_seq AS BIGINT INCREMENT BY "
                    + PostgresHiLoSequence.DEFAULT_INCREMENT + " START WITH "
                    + PostgresHiLoSequence.DEFAULT_INCREMENT + " CACHE 1");
        }

        // 2. High-volume spatial event tables (100% Append-Only; 128x128 spatial grid columns;
        //    8B -> 4B -> 2B -> varlena tuple alignment packing with fixed-width columns before BYTEA/TEXT)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "block ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "block_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "state_id INTEGER NOT NULL DEFAULT 0, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "meta " + byteaType + ", "
                + "blockdata " + byteaType + ", "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata " + byteaType + ", "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata " + byteaType + ", "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "item ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "item_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "data " + byteaType + ", "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // 3. Medium/small append-only event tables (7d chunk / partition; alignment-packed)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_interaction ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_interaction_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "type INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata " + byteaType + ", "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "chat ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "chat_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "command ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "command_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "session ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "session_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // co_sign: 8 inefficient line_1..line_8 prefix indexes intentionally omitted
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "sign ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "sign_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "color INTEGER NOT NULL DEFAULT 0, "
                + "color_secondary INTEGER NOT NULL DEFAULT 0, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "data SMALLINT NOT NULL DEFAULT 0, "
                + "waxed SMALLINT NOT NULL DEFAULT 0, "
                + "face SMALLINT NOT NULL DEFAULT 0, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, "
                + "line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // 4. Plan B Rollback Override Table (keeps all event tables 100% Append-Only!)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "rollback_state ("
                + "table_id SMALLINT NOT NULL, "
                + "event_rowid BIGINT NOT NULL, "
                + "event_time BIGINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL CHECK (rolled_back IN (1, 2, 3)), "
                + "PRIMARY KEY (table_id, event_rowid)"
                + ")");

        // 5. Three lossless content-addressed deduplication tables
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "blockstate_map ("
                + "id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "state_hash BYTEA NOT NULL UNIQUE, "
                + "material_id INTEGER NOT NULL DEFAULT 0, "
                + "state_str TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "item_meta_map ("
                + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "meta_hash BYTEA NOT NULL UNIQUE, "
                + "data BYTEA NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "skull_profile_map ("
                + "id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "profile_hash BYTEA NOT NULL UNIQUE, "
                + "owner TEXT, "
                + "skin_raw BYTEA"
                + ")");

        // 6. Mutable live-entity tracking & OLTP dimension tables
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "data " + byteaType + ""
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_spawn ("
                + "time BIGINT NOT NULL, "
                + "block_rowid BIGINT, "
                + "origin_x DOUBLE PRECISION NOT NULL, "
                + "origin_y DOUBLE PRECISION NOT NULL, "
                + "origin_z DOUBLE PRECISION NOT NULL, "
                + "x DOUBLE PRECISION NOT NULL, "
                + "y DOUBLE PRECISION NOT NULL, "
                + "z DOUBLE PRECISION NOT NULL, "
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "kill_rowid INTEGER UNIQUE, "
                + "yaw REAL NOT NULL, "
                + "pitch REAL NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "current_wid SMALLINT NOT NULL, "
                + "removed SMALLINT NOT NULL DEFAULT 0, "
                + "uuid UUID NOT NULL UNIQUE, "
                + "data " + byteaType + ""
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "skull ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "owner TEXT, "
                + "skin TEXT, "
                + "profile_id INTEGER"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "user ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "\"user\" VARCHAR(100) NOT NULL, "
                + "uuid VARCHAR(64)"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "username_log ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "uuid VARCHAR(64) NOT NULL, "
                + "\"user\" VARCHAR(100) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "art_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "art TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "entity VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "material_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "material VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "blockdata_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "data_hash CHAR(64) NOT NULL UNIQUE, "
                + "data TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "world ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "world VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "schema_migrations (name TEXT PRIMARY KEY)");
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "version ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "version VARCHAR(64) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "database_lock ("
                + "rowid INTEGER PRIMARY KEY, "
                + "status SMALLINT NOT NULL DEFAULT 0, "
                + "time BIGINT NOT NULL DEFAULT 0"
                + ")");

        if (options.createIndexes()) {
            ddl.addAll(buildStandardIndexStatements(p));
        }

        return ddl;
    }

    /**
     * Generates unified spatial &amp; secondary indexes across all PG tables.
     * Spatial index column order is strictly {@code (wid, x, z, y, time DESC, rowid DESC)}.
     * Grid indexes include {@code (x, y, z)} for heap-free, sort-free radius scans.
     * Redundant per-event {@code _rowid_idx} and full-table {@code rolled_back} indexes are omitted.
     */
    static List<String> buildStandardIndexStatements(String prefix) {
        String p = validatePrefix(prefix);
        List<String> idx = new ArrayList<>(48);

        // co_block: spatial (wid, x, z, y, time DESC, rowid DESC) for point inspector, covering grid
        // (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z) for heap-free sort-free radius scans,
        // plus user, type, partial rare-action index (a:click=2, a:kill=3, a:spawn=13), and block_rowid_idx
        // for untimed entity_spawn.block_rowid orphan-purge & fallback lookups.
        // Redundant (time DESC) and the other 5 event _rowid_idx are omitted because PRIMARY KEY (time, rowid) covers them.
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_spatial_idx ON " + p + "block (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "block"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_user_idx ON " + p + "block (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_type_idx ON " + p + "block (type, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_rare_action_idx ON " + p + "block (action, time DESC, rowid DESC) WHERE action IN (2, 3, 13)");
        idx.add(buildBlockRowidIndexDdl(p));

        // co_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_spatial_idx ON " + p + "container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "container"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_user_idx ON " + p + "container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_type_idx ON " + p + "container (type, time DESC, rowid DESC)");

        // co_entity_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spatial_idx ON " + p + "entity_container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "entity_container"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spawn_idx ON " + p + "entity_container (entity_spawn_rowid, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_user_idx ON " + p + "entity_container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_type_idx ON " + p + "entity_container (type, time DESC, rowid DESC)");

        // co_item
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_spatial_idx ON " + p + "item (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "item"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_user_idx ON " + p + "item (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_type_idx ON " + p + "item (type, time DESC, rowid DESC)");

        // co_entity_interaction
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_spatial_idx ON " + p + "entity_interaction (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_spawn_idx ON " + p + "entity_interaction (entity_spawn_rowid, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_user_idx ON " + p + "entity_interaction (\"user\", time DESC, rowid DESC)");

        // co_chat & co_command (prefix index serves LOWER(LEFT(message, 64)) LIKE LOWER(...) queries without extensions)
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_user_idx ON " + p + "chat (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_spatial_idx ON " + p + "chat (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_msg_prefix_idx ON " + p + "chat (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_user_idx ON " + p + "command (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_spatial_idx ON " + p + "command (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_msg_prefix_idx ON " + p + "command (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)");

        // co_session
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_user_idx ON " + p + "session (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_spatial_idx ON " + p + "session (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_action_idx ON " + p + "session (action, time DESC, rowid DESC)");

        // co_sign (8 prefix indexes removed!)
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "sign_spatial_idx ON " + p + "sign (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "sign_user_idx ON " + p + "sign (\"user\", time DESC, rowid DESC)");

        // co_rollback_state: (table_id, event_time DESC, event_rowid DESC) supports sort-free /co restore reverse lookups
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "rollback_state_time_idx ON " + p + "rollback_state (table_id, event_time DESC, event_rowid DESC)");

        // co_entity_spawn: full spatial index serves /co near & radius lookups (which include removed=1 entities),
        // while partial indexes WHERE removed = 0 accelerate active-entity tracking and purge checks.
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_spatial_idx ON " + p + "entity_spawn (current_wid, x, z)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_spatial_idx ON " + p + "entity_spawn (current_wid, x, z) WHERE removed = 0");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_block_idx ON " + p + "entity_spawn (block_rowid) WHERE removed = 0 AND block_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_block_rowid_idx ON " + p + "entity_spawn (block_rowid) WHERE block_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_kill_idx ON " + p + "entity_spawn (kill_rowid) WHERE removed = 0 AND kill_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_time_idx ON " + p + "entity_spawn (time DESC)");

        // co_entity, co_skull, co_user & co_username_log
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_time_idx ON " + p + "entity (time DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "skull_time_idx ON " + p + "skull (time DESC)");
        idx.add(buildSkullProfileIndexDdl(p));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_lower_idx ON " + p + "user (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_uuid_idx ON " + p + "user (uuid) WHERE uuid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_user_idx ON " + p + "username_log (uuid, \"user\")");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_user_lower_idx ON " + p + "username_log (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_time_idx ON " + p + "username_log (uuid, time DESC, rowid DESC)");

        return idx;
    }

    static String buildGridCoveringIndexDdl(String prefix, String table) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + table + "_grid_idx ON " + p + table
                + " (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)";
    }

    static String buildBlockRowidIndexDdl(String prefix) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + "block_rowid_idx ON " + p + "block (rowid)";
    }

    static String buildSkullProfileIndexDdl(String prefix) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + "skull_profile_id_idx ON " + p + "skull (profile_id) WHERE profile_id IS NOT NULL";
    }

    static String buildTrgmMessageIndexDdl(String prefix, String table) {
        return buildTrgmMessageIndexDdl(prefix, table, "gin_trgm_ops");
    }

    static String buildTrgmMessageIndexDdl(String prefix, String table, String opClass) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + table + "_msg_trgm_idx ON " + p + table + " USING gin (message " + opClass + ")";
    }

    /**
     * Generates optional {@code pg_trgm} GIN indexes on {@code chat.message} and {@code command.message}
     * using {@code USING gin (message gin_trgm_ops)} so {@code message ILIKE '%kw%'} matches the GIN index directly
     * (applied automatically during initialization only when the {@code pg_trgm} extension is installed).
     */
    static List<String> buildOptionalTrgmIndexStatements(String prefix) {
        return buildOptionalTrgmIndexStatements(prefix, "gin_trgm_ops");
    }

    static List<String> buildOptionalTrgmIndexStatements(String prefix, String opClass) {
        return List.of(buildTrgmMessageIndexDdl(prefix, "chat", opClass), buildTrgmMessageIndexDdl(prefix, "command", opClass));
    }

    /**
     * Generates storage parameter tuning DDL (append-only {@code fillfactor = 100} and insert-driven autovacuum
     * on event tables, HOT-friendly {@code fillfactor = 85} on hot mutable OLTP tables) plus extended multivariate
     * statistics on {@code entity_spawn}.
     */
    static List<String> buildStorageParamsAndStatsStatements(String prefix) {
        return buildStorageParamsAndStatsStatements(prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, null);
    }

    static List<String> buildStorageParamsAndStatsStatements(String prefix, PostgresVersionProfile profile) {
        return buildStorageParamsAndStatsStatements(prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, profile);
    }

    /**
     * Generates storage parameter tuning DDL and extended multivariate statistics for the specified mode.
     *
     * <p>When {@code effectiveMode == DatabaseType.POSTGRESQL}, omits parent-table
     * {@code ALTER TABLE <event_table> SET (...)} statements because native PostgreSQL declarative
     * partitioned parent tables reject storage parameters ({@code SQLSTATE 42809}); callers apply
     * append-only storage parameters directly to child partitions instead.
     */
    static List<String> buildStorageParamsAndStatsStatements(
            String prefix,
            DatabaseType effectiveMode,
            PostgresVersionProfile profile) {
        String p = validatePrefix(prefix);
        String appendOnlyParams = profile != null ? profile.appendOnlyStorageParams(true) : APPEND_ONLY_STORAGE_PARAMS;
        String mutableOltpParams = profile != null ? profile.mutableOltpStorageParams(true) : MUTABLE_OLTP_STORAGE_PARAMS;
        boolean includeEventTableParents = effectiveMode != DatabaseType.POSTGRESQL;
        List<String> sql = new ArrayList<>((includeEventTableParents ? ALL_EVENT_TABLES.size() : 0) + 3);
        if (includeEventTableParents) {
            for (String table : ALL_EVENT_TABLES) {
                sql.add("ALTER TABLE " + p + table + " SET (" + appendOnlyParams + ")");
            }
        }
        sql.add("ALTER TABLE " + p + "rollback_state SET (" + mutableOltpParams + ")");
        sql.add("ALTER TABLE " + p + "entity_spawn SET (" + mutableOltpParams + ")");
        sql.add("CREATE STATISTICS IF NOT EXISTS " + p + "entity_spawn_spatial_stats "
                + "(dependencies, ndistinct, mcv) ON current_wid, x, z, removed FROM " + p + "entity_spawn");
        return sql;
    }

    /**
     * Returns the optimal chunk / partition time interval (in seconds) for each event table:
     * <ul>
     *   <li>{@code block}: {@code options.largeChunkSeconds()} (default 24h) to halve chunk &amp; lock-table pressure while keeping hot chunks compact.</li>
     *   <li>{@code container}, {@code item}: 3 days (clamped to {@code [largeChunkSeconds, smallChunkSeconds]}) to reduce chunk/lock count and improve Hypercore segment density.</li>
     *   <li>{@code entity_container} and all low-volume tables: {@code options.smallChunkSeconds()} (default 7d).</li>
     * </ul>
     */
    static long chunkIntervalSecondsForTable(String table, SchemaOptions options) {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(options, "options");
        if ("block".equals(table)) {
            return options.largeChunkSeconds();
        }
        if ("container".equals(table) || "item".equals(table)) {
            long target = Math.max(options.largeChunkSeconds(), DEFAULT_MEDIUM_CHUNK_SECONDS);
            return Math.min(options.smallChunkSeconds(), target);
        }
        return options.smallChunkSeconds();
    }

    /**
     * Generates TimescaleDB hypertable creation and Hypercore columnstore compression configuration statements.
     */
    static List<String> buildTimescaleHypertableStatements(String prefix, SchemaOptions options) {
        return buildTimescaleHypertableStatements(prefix, options, TimescaleVersionProfile.legacyDefault());
    }

    static List<String> buildTimescaleHypertableStatements(String prefix, SchemaOptions options, String extPrefix) {
        return buildTimescaleHypertableStatements(prefix, options, TimescaleVersionProfile.legacyDefault(extPrefix));
    }

    static List<String> buildTimescaleHypertableStatements(
            String prefix,
            SchemaOptions options,
            TimescaleVersionProfile profile) {
        String p = validatePrefix(prefix);
        TimescaleVersionProfile effectiveProfile = profile != null ? profile : TimescaleVersionProfile.legacyDefault();
        List<String> sql = new ArrayList<>(18);

        for (String table : LARGE_EVENT_TABLES) {
            String full = p + table;
            long chunkInterval = chunkIntervalSecondsForTable(table, options);
            sql.add(effectiveProfile.createHypertableSql(full, "time", chunkInterval));
            sql.add(effectiveProfile.enableColumnstoreSql(full, "wid, grid_x, grid_z", "time DESC, rowid DESC, x, z"));
        }

        for (String table : SMALL_EVENT_TABLES) {
            String full = p + table;
            long chunkInterval = chunkIntervalSecondsForTable(table, options);
            sql.add(effectiveProfile.createHypertableSql(full, "time", chunkInterval));
            sql.add(effectiveProfile.enableColumnstoreSql(full, "wid", "time DESC, rowid DESC"));
        }

        return sql;
    }

    /** Use the earliest supported sparse-index layout when no version is supplied. */
    static List<String> buildHypercoreSecondaryIndexStatements(String prefix) {
        return buildHypercoreSecondaryIndexStatements(prefix, SPARSE_INDEX_MIN_VERSION);
    }

    static List<String> buildHypercoreSecondaryIndexStatements(String prefix, TimescaleVersion version) {
        return buildHypercoreSecondaryIndexStatements(prefix, TimescaleVersionProfile.forVersion(version));
    }

    static List<String> buildHypercoreSecondaryIndexStatements(String prefix, TimescaleVersionProfile profile) {
        String p = validatePrefix(prefix);
        if (profile == null || !profile.supportsSparseIndex()) {
            return List.of();
        }
        return ALL_EVENT_TABLES.stream()
                .map(table -> buildHypercoreSparseIndexDdl(p, table, profile, profile.supportsCompositeBloom()))
                .toList();
    }

    static String buildHypercoreSparseIndexDdl(String prefix, String table, TimescaleVersionProfile profile, boolean composite) {
        boolean grid = LARGE_EVENT_TABLES.contains(table);
        boolean action = profile.supportsSmallintBloom() && !table.equals("chat") && !table.equals("command");
        List<String> indexes = new ArrayList<>();
        indexes.add("bloom(\"user\")");
        if (grid) indexes.add("bloom(type)");
        if (action) indexes.add("bloom(action)");
        if (composite && grid) indexes.add("bloom(\"user\", type)");
        if (composite && action) indexes.add("bloom(\"user\", action)");
        if (table.equals("entity_container") || table.equals("entity_interaction")) indexes.add("bloom(entity_spawn_rowid)");
        if (!grid) {
            indexes.add("minmax(x)");
            indexes.add("minmax(z)");
        }
        indexes.add("minmax(y)");
        return "ALTER TABLE " + prefix + table + " SET (timescaledb.sparse_index = '" + String.join(", ", indexes) + "')";
    }

    /**
     * Generates TimescaleDB 2.17.1+ chunk-skipping DDL on {@code wid}, {@code user}, {@code type},
     * {@code entity_spawn_rowid}, and {@code rowid} so whole compressed chunks outside a query's
     * world, player, material, entity, or ID range are pruned before scan.
     */
    static List<String> buildTimescaleChunkSkippingStatements(String prefix) {
        return buildTimescaleChunkSkippingStatements(prefix, CHUNK_SKIPPING_MIN_VERSION);
    }

    /**
     * Version-gated overload of {@link #buildTimescaleChunkSkippingStatements(String)}:
     * returns an empty list when {@code version} is known to be {@code < 2.17.1}.
     */
    static List<String> buildTimescaleChunkSkippingStatements(String prefix, TimescaleVersion version) {
        return buildTimescaleChunkSkippingStatements(prefix, version, "");
    }

    static List<String> buildTimescaleChunkSkippingStatements(String prefix, TimescaleVersion version, String extPrefix) {
        return buildTimescaleChunkSkippingStatements(prefix, TimescaleVersionProfile.forExtensionPrefix(version, extPrefix));
    }

    static List<String> buildTimescaleChunkSkippingStatements(String prefix, TimescaleVersionProfile profile) {
        String p = validatePrefix(prefix);
        if (profile == null || !profile.supportsChunkSkipping()) {
            return List.of();
        }
        List<String> sql = new ArrayList<>(32);
        for (String table : LARGE_EVENT_TABLES) {
            String full = p + table;
            sql.add(profile.enableChunkSkippingSql(full, "wid"));
            sql.add(profile.enableChunkSkippingSql(full, "user"));
            sql.add(profile.enableChunkSkippingSql(full, "type"));
            if ("entity_container".equals(table)) {
                sql.add(profile.enableChunkSkippingSql(full, "entity_spawn_rowid"));
            }
            sql.add(profile.enableChunkSkippingSql(full, "rowid"));
        }
        for (String table : SMALL_EVENT_TABLES) {
            String full = p + table;
            sql.add(profile.enableChunkSkippingSql(full, "wid"));
            sql.add(profile.enableChunkSkippingSql(full, "user"));
            if ("entity_interaction".equals(table)) {
                sql.add(profile.enableChunkSkippingSql(full, "entity_spawn_rowid"));
                sql.add(profile.enableChunkSkippingSql(full, "rowid"));
            }
            else if ("sign".equals(table)) {
                sql.add(profile.enableChunkSkippingSql(full, "rowid"));
            }
        }
        return sql;
    }
}
