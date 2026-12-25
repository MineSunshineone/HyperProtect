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
        -- A matching OID proves identity, not content. Verify the current source rows against
        -- the locked target in this transaction. Target-only rows and columns are permitted.
        SELECT string_agg(format('s.%I',attname), ', ' ORDER BY attnum),
               string_agg(format('d.%I',attname), ', ' ORDER BY attnum)
          INTO src_cols,dst_cols FROM pg_attribute
         WHERE attrelid=m.source_oid AND attnum>0 AND NOT attisdropped;
        EXECUTE format('SELECT s.time,s.rowid FROM %I.%I s LEFT JOIN %I.%I d USING (time,rowid)
            WHERE d.rowid IS NULL OR ROW(%s) IS DISTINCT FROM ROW(%s) LIMIT 1',
            backup_schema,tbl,target_schema,tbl,src_cols,dst_cols) INTO bad;
        IF bad.rowid IS NOT NULL THEN
            RAISE EXCEPTION 'Cleanup refused: missing or changed event in %.%, time=%, rowid=%. Entire backup retained.',
                target_schema,tbl,bad.time,bad.rowid;
        END IF;
        -- Attached partitions go with their recorded parent; outside dependencies must block cleanup.
        EXECUTE format('DROP TABLE %I.%I RESTRICT',backup_schema,tbl);
    END LOOP;
    EXECUTE format('DROP TABLE %I.migration_sources, %I.migration_jobs RESTRICT',backup_schema,backup_schema);
    EXECUTE format('DROP SCHEMA %I RESTRICT',backup_schema);
    RAISE NOTICE 'Removed verified migration backup. Active tables and unrelated objects were not removed.';
END
$cleanup$;
