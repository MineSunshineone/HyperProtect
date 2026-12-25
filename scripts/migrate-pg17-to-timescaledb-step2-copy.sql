-- Step 2: keep HyperProtect and other writers offline. Use a dedicated autocommit
-- session (psql -X -v ON_ERROR_STOP=1 -f ...); do not use --single-transaction.
-- Never run two migration/cleanup sessions concurrently. Fix errors and rerun;
-- to abandon a partial copy, use the restore_jobs mode below and KEEP the backup.
DO $migrate$
DECLARE
    target_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_schema', true), ''), 'public');
    table_prefix  TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_prefix', true), ''), 'hp_');
    backup_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_backup', true), ''), 'hp_pg17_backup');
    operation TEXT := 'copy'; -- copy | restore_jobs (does not copy, verify, or remove data)
    suffixes CONSTANT text[] := ARRAY['block','container','item','entity_container','entity_interaction','chat','command','session','sign'];
    ts_schema text;
    t text;
    tbl text;
    names text[] := '{}';
    src oid;
    dst oid;
    targets oid[] := '{}';
    children oid[];
    leaf record;
    job record;
    ok boolean;
    cols text;
    src_cols text;
    dst_cols text;
    missing text;
    bad record;
    tracked_column name;
    check_stats boolean;
    retry boolean;
    total_leaves integer := 0;
    min_time bigint;
    max_time bigint;
    has_rows boolean;
    time_not_null boolean;
BEGIN
    -- Fail instead of silently copying a policy-filtered subset. SET LOCAL must be
    -- renewed after each COMMIT; it never changes permissions or leaks into the caller.
    SET LOCAL row_security = off;
    operation := COALESCE(NULLIF(current_setting('hyperprotect.migration_operation', true), ''), operation);
    IF operation NOT IN ('copy','restore_jobs') OR operation IS NULL THEN
        RAISE EXCEPTION 'Unknown migration operation: %', operation;
    END IF;
    SELECT n.nspname INTO STRICT ts_schema FROM pg_extension e JOIN pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='timescaledb';
    FOREACH t IN ARRAY suffixes LOOP
        names := array_append(names, table_prefix || t);
    END LOOP;
    -- A wrong/missing schema, prefix, or incomplete receipt is an error, never an empty migration.
    EXECUTE format('SELECT count(*) = 9 AND count(*) FILTER (WHERE target_schema=$1 AND table_prefix=$2 AND table_name=ANY($3)) = 9 FROM %I.migration_sources', backup_schema)
        INTO ok USING target_schema, table_prefix, names;
    IF NOT ok THEN RAISE EXCEPTION 'Step 1 manifest does not match schema %, prefix %', target_schema, table_prefix; END IF;

    IF operation = 'copy' THEN
        -- Load hypertable metadata with skipping enabled, before preflight opens any target.
        check_stats := current_setting('timescaledb.enable_chunk_skipping', true) IS NOT NULL
            AND to_regclass('_timescaledb_catalog.chunk_column_stats') IS NOT NULL;
        IF check_stats THEN SET LOCAL timescaledb.enable_chunk_skipping = on; END IF;
        FOREACH tbl IN ARRAY names LOOP
            EXECUTE format('SELECT source_oid, children FROM %I.migration_sources WHERE table_name=$1', backup_schema)
                INTO STRICT src, children USING tbl;
            IF src IS DISTINCT FROM to_regclass(format('%I.%I', backup_schema, tbl))::oid
               OR children <> ARRAY(SELECT inhrelid FROM pg_inherits WHERE inhparent=src ORDER BY inhrelid) THEN
                RAISE EXCEPTION 'Backup table or its partitions missing/replaced: %.%', backup_schema, tbl;
            END IF;
            IF NOT EXISTS (SELECT FROM timescaledb_information.hypertables WHERE hypertable_schema=target_schema AND hypertable_name=tbl) THEN
                RAISE EXCEPTION 'Expected TimescaleDB hypertable %.%', target_schema, tbl;
            END IF;
            dst := to_regclass(format('%I.%I', target_schema, tbl));
            -- Fail before pausing jobs, even when only a directly-read leaf has RLS.
            IF row_security_active(src) OR row_security_active(dst) OR EXISTS
               (SELECT FROM unnest(children) AS c(id) WHERE row_security_active(c.id)) THEN
                RAISE EXCEPTION 'Migration role is subject to row security on % or one of its partitions; use an authorized full-visibility role', tbl
                    USING ERRCODE = '42501';
            END IF;
            targets := array_append(targets, dst);
            total_leaves := total_leaves + COALESCE(cardinality(children), 0);
            -- Do not silently drop a source column by copying only the intersection.
            SELECT string_agg(s.attname, ', ') INTO missing FROM pg_attribute s
            WHERE s.attrelid=src AND s.attnum>0 AND NOT s.attisdropped AND s.attgenerated=''
              AND NOT EXISTS (SELECT FROM pg_attribute d WHERE d.attrelid=dst AND d.attnum>0 AND NOT d.attisdropped AND d.attgenerated='' AND d.attname=s.attname);
            IF missing IS NOT NULL THEN RAISE EXCEPTION 'No writable destination for %.% column(s): %', target_schema, tbl, missing; END IF;
        END LOOP;
        IF total_leaves > 32
           AND COALESCE(NULLIF(current_setting('max_locks_per_transaction', true), '')::integer, 64) < GREATEST(256, total_leaves * 2) THEN
            RAISE WARNING 'max_locks_per_transaction (%) is low for % source partitions; recommend >= 512 in postgresql.conf before large migrations or Step 3 cleanup',
                current_setting('max_locks_per_transaction', true), total_leaves;
        END IF;

        EXECUTE format('UPDATE %I.migration_sources SET verified_target=NULL', backup_schema);
        -- Snapshot and pause atomically. A retry must not replace the original state with FALSE.
        FOR job IN SELECT job_id, hypertable_name, scheduled FROM timescaledb_information.jobs
                   WHERE hypertable_schema=target_schema AND hypertable_name=ANY(names) AND proc_name IN ('policy_compression','policy_columnstore') LOOP
            EXECUTE format('INSERT INTO %I.migration_jobs VALUES ($1,$2,$3) ON CONFLICT (job_id) DO NOTHING', backup_schema)
                USING job.job_id, job.hypertable_name, job.scheduled;
            IF job.scheduled THEN EXECUTE format('SELECT %I.alter_job($1, scheduled => FALSE)', ts_schema) USING job.job_id; END IF;
        END LOOP;
        COMMIT;
        SET LOCAL row_security = off;
        IF check_stats THEN SET LOCAL timescaledb.enable_chunk_skipping = on; END IF;

        FOREACH tbl IN ARRAY names LOOP
            src := to_regclass(format('%I.%I', backup_schema, tbl));
            SELECT COALESCE(bool_and(attnotnull), false) INTO time_not_null
              FROM pg_attribute WHERE attrelid=src AND attname='time' AND NOT attisdropped;
            SELECT string_agg(format('%I',attname), ', ' ORDER BY attnum),
                   string_agg(format('s.%I',attname), ', ' ORDER BY attnum),
                   string_agg(format('d.%I',attname), ', ' ORDER BY attnum)
            INTO cols, src_cols, dst_cols FROM pg_attribute
            WHERE attrelid=src AND attnum>0 AND NOT attisdropped AND attgenerated='';
            -- A native partitioned parent with no children cannot contain rows.
            FOR leaf IN SELECT n.nspname, c.relname FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid
                        JOIN pg_namespace n ON n.oid=c.relnamespace WHERE i.inhparent=src ORDER BY c.relname LOOP
                EXECUTE format('SELECT min(time), max(time) FROM %I.%I', leaf.nspname, leaf.relname)
                    INTO min_time, max_time;
                IF min_time IS NULL THEN
                    EXECUTE format('SELECT EXISTS (SELECT FROM %I.%I)', leaf.nspname, leaf.relname) INTO has_rows;
                    IF NOT has_rows THEN CONTINUE; END IF;
                END IF;
                EXECUTE format('INSERT INTO %I.%I (%s) SELECT %s FROM %I.%I ON CONFLICT (time,rowid) DO NOTHING',
                    target_schema,tbl,cols,cols,leaf.nspname,leaf.relname);
                -- The target can also contain legitimate events from the initialization boot.
                -- Every source key must exist with identical payload (including NULLs and bytea).
                -- Bound d.time by the leaf's [min_time, max_time] so TimescaleDB prunes unrelated chunks.
                IF time_not_null AND min_time IS NOT NULL AND max_time IS NOT NULL THEN
                    EXECUTE format('SELECT q.time, q.rowid FROM (
                        SELECT s.time, s.rowid FROM %I.%I s
                        LEFT JOIN %I.%I d ON d.time >= $1 AND d.time <= $2 AND d.time = s.time AND d.rowid = s.rowid
                        WHERE d.rowid IS NULL OR ROW(%s) IS DISTINCT FROM ROW(%s)
                        OFFSET 0
                    ) q LIMIT 1',
                        leaf.nspname,leaf.relname,target_schema,tbl,src_cols,dst_cols)
                        INTO bad USING min_time, max_time;
                ELSE
                    EXECUTE format('SELECT s.time,s.rowid FROM %I.%I s LEFT JOIN %I.%I d USING (time,rowid)
                        WHERE d.rowid IS NULL OR ROW(%s) IS DISTINCT FROM ROW(%s) LIMIT 1',
                        leaf.nspname,leaf.relname,target_schema,tbl,src_cols,dst_cols) INTO bad;
                END IF;
                IF bad.rowid IS NOT NULL THEN
                    RAISE EXCEPTION 'Verification failed: %.%, partition %, time=%, rowid=%. Backup retained; correct the conflict before retrying.',
                        target_schema,tbl,leaf.relname,bad.time,bad.rowid;
                END IF;
                COMMIT;
                SET LOCAL row_security = off;
                IF check_stats THEN SET LOCAL timescaledb.enable_chunk_skipping = on; END IF;
            END LOOP;
            -- 2.17.1 can retain hypertable metadata loaded while skipping was off. Also
            -- cover chunks committed by a previous, interrupted copy. Recheck before
            -- issuing a verification receipt, without ever writing the extension catalog.
            IF check_stats THEN
                FOR pass IN 1..2 LOOP
                    retry := false;
                    FOR tracked_column IN
                        SELECT DISTINCT r.column_name
                        FROM _timescaledb_catalog.hypertable h
                        JOIN _timescaledb_catalog.chunk_column_stats r ON r.hypertable_id=h.id
                            AND (r.chunk_id IS NULL OR r.chunk_id=0)
                        JOIN _timescaledb_catalog.chunk c ON c.hypertable_id=h.id
                        WHERE h.schema_name=target_schema AND h.table_name=tbl
                          AND NOT coalesce((to_jsonb(c)->>'dropped')::boolean,false)
                          AND NOT EXISTS (SELECT FROM _timescaledb_catalog.chunk_column_stats a
                              WHERE a.hypertable_id=h.id AND a.chunk_id=c.id AND a.column_name=r.column_name)
                    LOOP
                        IF pass=2 THEN
                            RAISE EXCEPTION 'Missing chunk statistics for %.%.%; keep backup and retry in a fresh session', target_schema,tbl,tracked_column;
                        END IF;
                        retry := true;
                        EXECUTE format('SELECT %I.disable_chunk_skipping($1::regclass,$2)',ts_schema)
                            USING to_regclass(format('%I.%I',target_schema,tbl)),tracked_column;
                        EXECUTE format('SELECT %I.enable_chunk_skipping($1::regclass,$2)',ts_schema)
                            USING to_regclass(format('%I.%I',target_schema,tbl)),tracked_column;
                    END LOOP;
                    EXIT WHEN NOT retry;
                END LOOP;
            END IF;
            EXECUTE format('ANALYZE %I.%I', target_schema,tbl);
            COMMIT;
            SET LOCAL row_security = off;
            IF check_stats THEN SET LOCAL timescaledb.enable_chunk_skipping = on; END IF;
            RAISE NOTICE 'Verified %.% and all its source partitions', target_schema, tbl;
        END LOOP;
    END IF;

    -- Shared by normal completion and manual recovery. Do not touch unrelated/new jobs.
    FOR job IN EXECUTE format('SELECT * FROM %I.migration_jobs ORDER BY job_id',backup_schema) LOOP
        IF EXISTS (SELECT FROM timescaledb_information.jobs j WHERE j.job_id=job.job_id) THEN
            IF NOT EXISTS (SELECT FROM timescaledb_information.jobs j WHERE j.job_id=job.job_id AND j.proc_name IN ('policy_compression','policy_columnstore')
                            AND j.hypertable_schema=target_schema AND j.hypertable_name=job.table_name) THEN
                RAISE EXCEPTION 'Job % no longer identifies the recorded compression policy; inspect before retrying', job.job_id;
            END IF;
            EXECUTE format('SELECT %I.alter_job($1, scheduled => $2)',ts_schema) USING job.job_id,job.scheduled;
        ELSE
            RAISE NOTICE 'Recorded policy job % no longer exists; no schedule to restore', job.job_id;
        END IF;
    END LOOP;
    EXECUTE format('DELETE FROM %I.migration_jobs',backup_schema);
    IF operation='copy' THEN
        EXECUTE format('UPDATE %I.migration_sources s SET verified_target=p.id FROM unnest($1,$2) AS p(name,id) WHERE s.table_name=p.name',backup_schema)
            USING names,targets;
        RAISE NOTICE 'All 9 source tables verified by key and content. Check /hp status and historical lookups before optional Step 3 cleanup.';
    ELSE
        RAISE NOTICE 'Recorded schedules restored. No data copied or verified. Keep the backup.';
    END IF;
END
$migrate$;
