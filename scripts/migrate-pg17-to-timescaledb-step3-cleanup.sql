-- OPTIONAL, irreversible cleanup. Take/retain an independent pg_dump. Run only
-- after successful Step 2 AND checking historical /hp lookups on the new backend.
-- Stop the plugin and other writers again: the final check locks all targets against writes.
-- Never run concurrently with Step 1/2 or edit the receipts/backup tables.
DO $cleanup$
DECLARE
    target_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_schema', true), ''), 'public');
    table_prefix  TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_prefix', true), ''), 'hp_');
    backup_schema TEXT := COALESCE(NULLIF(current_setting('hyperprotect.migration_backup', true), ''), 'hp_pg17_backup');
    suffixes CONSTANT text[] := ARRAY['block','container','item','entity_container','entity_interaction','chat','command','session','sign'];
    t text;
    tbl text;
    m record;
    pending boolean;
    src_cols text;
    dst_cols text;
    bad record;
    leaf record;
    min_time bigint;
    max_time bigint;
    has_rows boolean;
    time_not_null boolean;
BEGIN
    SET LOCAL row_security = off;
    -- A pre-existing repeatable-read snapshot could hide a delete committed before our lock.
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Run cleanup in a fresh READ COMMITTED session, with all writers stopped.';
    END IF;
    EXECUTE format('SELECT EXISTS (SELECT FROM %I.migration_jobs)', backup_schema) INTO pending;
    IF pending THEN RAISE EXCEPTION 'Pending job recovery. Finish Step 2 before cleanup.'; END IF;
    FOREACH t IN ARRAY suffixes LOOP
        tbl := table_prefix || t;
        EXECUTE format('SELECT * FROM %I.migration_sources WHERE target_schema=$1 AND table_prefix=$2 AND table_name=$3',backup_schema)
            INTO STRICT m USING target_schema, table_prefix, tbl;
        IF m.verified_target IS NULL THEN
            RAISE EXCEPTION 'Finish Step 2 before cleanup: %.% has no verification receipt.',target_schema,tbl;
        END IF;
        EXECUTE format('LOCK TABLE %I.%I IN ACCESS EXCLUSIVE MODE',backup_schema,tbl);
        -- Without ONLY: protect the hypertable and its chunks through transaction commit.
        EXECUTE format('LOCK TABLE %I.%I IN SHARE MODE',target_schema,tbl);
        IF m.source_oid IS DISTINCT FROM to_regclass(format('%I.%I',backup_schema,tbl))::oid
           OR m.children <> ARRAY(SELECT inhrelid FROM pg_inherits WHERE inhparent=m.source_oid ORDER BY inhrelid)
           OR m.verified_target IS DISTINCT FROM to_regclass(format('%I.%I',target_schema,tbl))::oid THEN
            RAISE EXCEPTION 'Missing verification or changed source/target: %.%. Keep the backup.',target_schema,tbl;
        END IF;
        IF row_security_active(m.source_oid) OR row_security_active(m.verified_target) OR EXISTS
           (SELECT FROM unnest(m.children) AS c(id) WHERE row_security_active(c.id)) THEN
            RAISE EXCEPTION 'Cleanup role is subject to row security on % or one of its partitions; use an authorized full-visibility role', tbl
                USING ERRCODE = '42501';
        END IF;
        -- A matching OID proves identity, not content. Verify the current source rows leaf-by-leaf
        -- against the locked target in this transaction so TimescaleDB prunes unrelated chunks.
        -- Target-only rows and columns are permitted.
        SELECT COALESCE(bool_and(attnotnull), false) INTO time_not_null
          FROM pg_attribute WHERE attrelid=m.source_oid AND attname='time' AND NOT attisdropped;
        SELECT string_agg(format('s.%I',attname), ', ' ORDER BY attnum),
               string_agg(format('d.%I',attname), ', ' ORDER BY attnum)
          INTO src_cols,dst_cols FROM pg_attribute
         WHERE attrelid=m.source_oid AND attnum>0 AND NOT attisdropped;
        FOR leaf IN SELECT n.nspname, c.relname FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid
                    JOIN pg_namespace n ON n.oid=c.relnamespace WHERE i.inhparent=m.source_oid ORDER BY c.relname LOOP
            EXECUTE format('SELECT min(time), max(time) FROM %I.%I', leaf.nspname, leaf.relname)
                INTO min_time, max_time;
            IF min_time IS NULL THEN
                EXECUTE format('SELECT EXISTS (SELECT FROM %I.%I)', leaf.nspname, leaf.relname) INTO has_rows;
                IF NOT has_rows THEN CONTINUE; END IF;
            END IF;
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
                RAISE EXCEPTION 'Cleanup refused: missing or changed event in %.%, time=%, rowid=%. Entire backup retained.',
                    target_schema,tbl,bad.time,bad.rowid;
            END IF;
        END LOOP;
        -- Attached partitions go with their recorded parent; outside dependencies must block cleanup.
        EXECUTE format('DROP TABLE %I.%I RESTRICT',backup_schema,tbl);
    END LOOP;
    EXECUTE format('DROP TABLE %I.migration_sources, %I.migration_jobs RESTRICT',backup_schema,backup_schema);
    EXECUTE format('DROP SCHEMA %I RESTRICT',backup_schema);
    RAISE NOTICE 'Removed verified migration backup. Active tables and unrelated objects were not removed.';
EXCEPTION
    WHEN SQLSTATE '53200' THEN
        RAISE EXCEPTION 'Insufficient shared lock memory during atomic Step 3 cleanup (%). Raise max_locks_per_transaction (e.g. >= 512) in postgresql.conf and restart PostgreSQL before rerunning Step 3; backup was retained untouched.',
            SQLERRM USING ERRCODE = '53200';
END
$cleanup$;
