-- ============================================================================
-- HyperProtect: Native PostgreSQL 17 -> TimescaleDB Migration (Step 1: Prepare)
-- ============================================================================
-- Purpose:
--   Safely moves your 9 existing native PostgreSQL 17 declaratively partitioned
--   event tables (and their child partitions) into a backup schema so that
--   HyperProtect can create fresh TimescaleDB hypertables in your active schema.
--   All 17 non-event tables (hp_user, hp_world, hp_material_map, hp_entity_spawn,
--   hp_rollback_state, dedup maps, etc.) and all rowid sequences stay in place.
--   Runs atomically inside a single DO block: if any check fails, nothing changes.
--
-- Prerequisites:
--   1. STOP your Minecraft server first and take a full pg_dump backup!
--   2. Install TimescaleDB on your PostgreSQL server and add 'timescaledb' to
--      shared_preload_libraries in postgresql.conf, then restart PostgreSQL.
--      - Windows: https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/
--      - Linux:   https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/
--   3. Edit target_schema / table_prefix / backup_schema below if you customized
--      postgresql-schema or table-prefix in config.yml.
--
-- After Step 1 succeeds:
--   1. Set `database-type: timescaledb` in plugins/HyperProtect/config.yml.
--   2. Start the server once (maintenance / whitelist mode) until HyperProtect
--      finishes creating the 9 empty TimescaleDB hypertables, then STOP the server.
--   3. Run `scripts/migrate-pg17-to-timescaledb-step2-copy.sql` to copy all
--      historical rows from the backup schema into the new hypertables.
-- ============================================================================

DO $migrate$
DECLARE
    -- Customize these three settings if your config.yml uses non-default values:
    target_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_schema', true), ''), 'public');
    table_prefix  TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_prefix', true), ''), 'hp_');
    backup_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_backup', true), ''), 'hp_pg17_backup');

    event_tables CONSTANT TEXT[] := ARRAY[
        'block', 'container', 'item', 'entity_container',
        'entity_interaction', 'chat', 'command', 'session', 'sign'
    ];
    read_views CONSTANT TEXT[] := ARRAY[
        'block_read', 'container_read', 'item_read', 'entity_container_read', 'sign_read', 'skull_read'
    ];
    t              TEXT;
    v              TEXT;
    full_name      TEXT;
    seq_name       TEXT;
    parent_oid     OID;
    child_rec      RECORD;
    backfilled     BOOLEAN;
    moved_tables   INTEGER := 0;
    moved_children INTEGER := 0;
BEGIN
    -- Same transaction as the preflight and moves (run as the migration/admin role).
    CREATE EXTENSION IF NOT EXISTS timescaledb;
    CREATE EXTENSION IF NOT EXISTS pg_trgm;

    -- Never mix this run with another backup. No IF NOT EXISTS: a name collision is fatal.
    EXECUTE format('CREATE SCHEMA %I', backup_schema);
    EXECUTE format('CREATE TABLE %I.migration_sources (
        target_schema text NOT NULL, table_prefix text NOT NULL, table_name text PRIMARY KEY,
        source_oid oid NOT NULL, children oid[] NOT NULL, verified_target oid)', backup_schema);
    EXECUTE format('CREATE TABLE %I.migration_jobs (
        job_id integer PRIMARY KEY, table_name text NOT NULL, scheduled boolean NOT NULL)', backup_schema);

    -- Startup runs the legacy backfill only once. Never let it claim the marker on empty targets.
    IF to_regclass(format('%I.%I', target_schema, table_prefix || 'schema_migrations')) IS NOT NULL
       AND to_regclass(format('%I.%I', target_schema, table_prefix || 'rollback_state')) IS NOT NULL THEN
        EXECUTE format('SELECT EXISTS (SELECT FROM %I.%I WHERE name = $1)',
            target_schema, table_prefix || 'schema_migrations') INTO backfilled USING 'legacy_event_rollback_v1';
    END IF;
    IF backfilled IS NOT TRUE THEN
        RAISE EXCEPTION 'Legacy rollback backfill not confirmed. Upgrade/start HyperProtect in native postgresql mode on the original tables first, then stop it and retry. Do not insert the marker manually.';
    END IF;

    FOREACH t IN ARRAY event_tables LOOP
        full_name := table_prefix || t;
        SELECT c.oid INTO parent_oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = target_schema AND c.relname = full_name AND c.relkind = 'p';
        IF parent_oid IS NULL THEN
            RAISE EXCEPTION 'Expected native partitioned source %.% (all nine are required)', target_schema, full_name;
        END IF;
        IF EXISTS (SELECT FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                   WHERE i.inhparent = parent_oid AND c.relkind <> 'r') THEN
            RAISE EXCEPTION 'Unsupported non-leaf or foreign partition on %', full_name;
        END IF;
        EXECUTE format('INSERT INTO %I.migration_sources VALUES ($1,$2,$3,$4,
            ARRAY(SELECT inhrelid FROM pg_inherits WHERE inhparent = $4 ORDER BY inhrelid),NULL)', backup_schema)
            USING target_schema, table_prefix, full_name, parent_oid;
    END LOOP;

    -- Drop dependent *_read views in target_schema (HyperProtect recreates them automatically on startup)
    FOREACH v IN ARRAY read_views LOOP
        EXECUTE format('DROP VIEW IF EXISTS %I.%I', target_schema, table_prefix || v);
    END LOOP;

    -- Move child partitions and parent event tables to backup_schema (preserving sequences in target_schema)
    FOREACH t IN ARRAY event_tables LOOP
        full_name := table_prefix || t;
        seq_name  := full_name || '_rowid_seq';

        -- Detach sequence ownership defensively so sequences stay in target_schema with current last_value
        IF EXISTS (
            SELECT 1 FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = target_schema AND c.relname = seq_name AND c.relkind = 'S'
        ) THEN
            EXECUTE format('ALTER SEQUENCE %I.%I OWNED BY NONE', target_schema, seq_name);
        END IF;

        SELECT c.oid INTO parent_oid
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = target_schema AND c.relname = full_name AND c.relkind IN ('p', 'r');

        FOR child_rec IN
            SELECT cn.nspname AS child_schema, cc.relname AS child_name
            FROM pg_inherits i
            JOIN pg_class cc ON cc.oid = i.inhrelid
            JOIN pg_namespace cn ON cn.oid = cc.relnamespace
            WHERE i.inhparent = parent_oid
            ORDER BY cc.relname
        LOOP
            EXECUTE format('ALTER TABLE %I.%I SET SCHEMA %I',
                child_rec.child_schema, child_rec.child_name, backup_schema);
            moved_children := moved_children + 1;
        END LOOP;

        EXECUTE format('ALTER TABLE %I.%I SET SCHEMA %I', target_schema, full_name, backup_schema);
        moved_tables := moved_tables + 1;
    END LOOP;

    -- Reset event-table schema migration markers so HyperProtect applies TimescaleDB tuning cleanly
    -- (intentionally preserves 'legacy_event_rollback_v1' because hp_rollback_state stays untouched)
    IF EXISTS (
        SELECT 1 FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = target_schema AND c.relname = table_prefix || 'schema_migrations'
    ) THEN
        EXECUTE format(
            'DELETE FROM %I.%I WHERE name IN ('
            || '''pg_opt_v1_block_chunk_24h'', ''pg_opt_v1_drop_rowid_idx'', '
            || '''pg_opt_v1_restore_block_rowid_idx'', ''pg_opt_v1_grid_covering_idx'', '
            || '''pg_opt_v1_trgm_message_idx'', ''pg_opt_v1_storage_params_and_stats'', ''pg_opt_v2_pg18_vacuum_params'', '
            || '''pg_compressed_time_rowid_v1'', ''pg_opt_v1_skull_profile_idx'')',
            target_schema, table_prefix || 'schema_migrations'
        );
    END IF;

    RAISE NOTICE 'Step 1 complete: moved % event tables and % child partitions from "%" to "%".',
        moved_tables, moved_children, target_schema, backup_schema;
    RAISE NOTICE 'Next: set "database-type: timescaledb" in config.yml, start the server once to initialize hypertables, stop it, then run step2-copy.sql.';
END
$migrate$;
