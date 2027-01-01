"""Opt-in migration regression. Requires psycopg 3, PG17 + TimescaleDB/pg_trgm.
Set HP_MIGRATION_TEST_DSN to an admin DSN on a TEST cluster. Creates and removes
one disposable database and a non-superuser test owner; never runs migration scripts in the supplied DB.
"""
import os
from concurrent.futures import ThreadPoolExecutor
from time import monotonic, sleep
from pathlib import Path
from uuid import uuid4

import psycopg
from psycopg import sql
from psycopg.conninfo import make_conninfo

ROOT = Path(__file__).resolve().parent
PREP, COPY, CLEAN = [(ROOT / f'migrate-pg17-to-timescaledb-step{x}.sql').read_text(encoding='utf8')
                     for x in ('1-prepare', '2-copy', '3-cleanup')]
TABLES = 'block container item entity_container entity_interaction chat command session sign'.split()
COLS = '(time bigint NOT NULL, rowid bigint NOT NULL, payload bytea, grid bigint GENERATED ALWAYS AS (rowid >> 2) STORED, PRIMARY KEY(time,rowid))'


def exercise(db, dsn, owner):
    run = db.execute
    def one(q):
        return run(q).fetchone()[0]

    def fails(q, *states, message=None):
        try:
            run(q)
        except psycopg.Error as e:
            assert e.sqlstate in states, (e.sqlstate, str(e))
            assert not message or message in str(e), str(e)
        else:
            raise AssertionError(f'Expected failure ({states})')

    run('CREATE TABLE hp_schema_migrations(name text PRIMARY KEY); CREATE TABLE hp_rollback_state(n int)')
    for t in TABLES:
        run(f'CREATE TABLE hp_{t}{COLS} PARTITION BY RANGE(time); CREATE TABLE hp_{t}_p PARTITION OF hp_{t} DEFAULT')
        run(f"INSERT INTO hp_{t} VALUES (10,1,'\\x1234'),(11,2,NULL)")
    fails(PREP, 'P0001')  # no legacy backfill marker
    assert one("SELECT to_regnamespace('hp_pg17_backup') IS NULL")
    run("INSERT INTO hp_schema_migrations VALUES ('legacy_event_rollback_v1')")
    run('CREATE SCHEMA hp_pg17_backup; CREATE TABLE hp_pg17_backup.unrelated(n int)')
    fails(PREP, '42P06')
    run('ALTER SCHEMA hp_pg17_backup RENAME TO existing_backup; ALTER TABLE hp_session RENAME TO old_session')
    fails(PREP, 'P0001')
    run('ALTER TABLE old_session RENAME TO hp_session')
    run(PREP)
    fails(CLEAN, 'P0001')

    run('CREATE FUNCTION test_now() RETURNS bigint LANGUAGE SQL STABLE AS $$ SELECT 11::bigint $$')
    for t in TABLES:
        run(f'CREATE TABLE hp_{t}{COLS}')
        run(f"SELECT create_hypertable('hp_{t}',by_range('time',86400::bigint))")
    for t in ('block','sign'):
        run(f"SELECT set_integer_now_func('hp_{t}', 'test_now')")
        run(f'ALTER TABLE hp_{t} SET (timescaledb.compress)')
        jid = one(f"SELECT add_compression_policy('hp_{t}', 86400::bigint)")
        if t == 'sign':
            run('SELECT alter_job(%s, scheduled => false)', (jid,))
    run('SET timescaledb.enable_chunk_skipping = on')
    for t in ('block', 'sign'):
        run(f"SELECT enable_chunk_skipping('hp_{t}', 'rowid')")
    run('SET timescaledb.enable_chunk_skipping = off')
    def schedules():
        return run("SELECT scheduled FROM timescaledb_information.jobs WHERE proc_name='policy_compression' ORDER BY hypertable_name").fetchall()

    fails(COPY.replace("'hp_pg17_backup'", "'wrong_backup'"), '42P01')
    run('ALTER TABLE hp_pg17_backup.hp_session RENAME TO other_session')
    fails(COPY, 'P0001')
    run('ALTER TABLE hp_pg17_backup.other_session RENAME TO hp_session')
    run('ALTER TABLE hp_pg17_backup.hp_chat ADD COLUMN source_only text')
    fails(COPY, 'P0001')
    run('ALTER TABLE hp_pg17_backup.hp_chat DROP COLUMN source_only')
    assert schedules() == [(True,), (False,)]
    # FORCE applies even to the table owner. The directly-read leaf hides one real row.
    leaf = 'hp_pg17_backup.hp_chat_p'
    run(f'ALTER TABLE {leaf} ENABLE ROW LEVEL SECURITY; ALTER TABLE {leaf} FORCE ROW LEVEL SECURITY')
    run(f'CREATE POLICY subset ON {leaf} USING (rowid=1)')
    assert one(f'SELECT count(*) FROM {leaf}') == 1
    fails(COPY, '42501', message='row security')
    assert schedules() == [(True,), (False,)] and one('SELECT count(*) FROM hp_block') == 0
    assert one('SHOW row_security') == 'on'
    run(f'ALTER TABLE {leaf} DISABLE ROW LEVEL SECURITY')
    assert one(f'SELECT count(*) FROM {leaf}') == 2
    run("INSERT INTO hp_chat VALUES (10,1,'\\xff'),(12,3,NULL)")  # same key, different payload + extra event
    fails(COPY, 'P0001')
    assert schedules() == [(False,), (False,)]
    assert one('SELECT count(*) FROM hp_block') == 2  # preceding partition was committed
    fails(CLEAN,'P0001')
    # Retry while paused; abort recovery must still restore the original mixed state.
    fails(COPY, 'P0001')
    run(COPY.replace("operation TEXT := 'copy'", "operation TEXT := 'restore_jobs'"))
    assert schedules() == [(True,), (False,)]
    fails(CLEAN,'P0001')
    run('DELETE FROM hp_chat WHERE rowid=1')
    # Simulate a leaf committed by an older migration without a range entry. Retry in a
    # fresh session and verify immediately, before a plugin restart could hide a defect.
    with psycopg.connect(dsn, autocommit=True, options='-c timescaledb.enable_chunk_skipping=off') as old:
        old.execute(sql.SQL('SET ROLE {}').format(sql.Identifier(owner)))
        old.execute('INSERT INTO hp_sign SELECT time,rowid,payload FROM hp_pg17_backup.hp_sign WHERE rowid=1')
    with psycopg.connect(dsn, autocommit=True) as retry:
        retry.execute(sql.SQL('SET ROLE {}').format(sql.Identifier(owner)))
        retry.execute(COPY)
    with psycopg.connect(dsn, autocommit=True, options='-c timescaledb.enable_chunk_skipping=on') as reader:
        for t in ('block', 'sign'):
            assert reader.execute(f'SELECT count(*) FROM hp_{t} WHERE rowid=1').fetchone() == (1,), t
    run(COPY)
    assert schedules() == [(True,), (False,)]
    assert one('SELECT count(*) FROM hp_chat') == 3
    assert one('SHOW timescaledb.enable_chunk_skipping') == 'off'
    assert one("""SELECT count(*) FROM _timescaledb_catalog.chunk_column_stats s
                  JOIN _timescaledb_catalog.hypertable h ON h.id=s.hypertable_id
                  WHERE h.schema_name='public' AND h.table_name IN ('hp_block','hp_sign')
                    AND s.column_name='rowid' AND s.chunk_id > 0""") == 2
    for t in TABLES:
        assert not one(f'SELECT EXISTS (SELECT * FROM hp_pg17_backup.hp_{t} EXCEPT SELECT * FROM hp_{t})')
    # Same target OID, but a row deleted or its payload changed since verification.
    run('DELETE FROM hp_chat WHERE rowid=2')
    fails(CLEAN, 'P0001', message='rowid=2')
    assert one('SELECT count(*) FROM hp_pg17_backup.hp_block') == 2  # prior drops rolled back
    run(COPY)
    run("UPDATE hp_chat SET payload='changed' WHERE rowid=2")
    fails(CLEAN, 'P0001', message='rowid=2')
    run('UPDATE hp_chat SET payload=NULL WHERE rowid=2')
    # Rechecking the backup parent must not silently omit hidden rows either.
    run('ALTER TABLE hp_pg17_backup.hp_chat ENABLE ROW LEVEL SECURITY; ALTER TABLE hp_pg17_backup.hp_chat FORCE ROW LEVEL SECURITY')
    fails(CLEAN, '42501')
    run('ALTER TABLE hp_pg17_backup.hp_chat DISABLE ROW LEVEL SECURITY')
    assert one('SHOW row_security') == 'on'
    with db.transaction():
        run('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ')
        fails(CLEAN, 'P0001', message='READ COMMITTED')  # context exit rolls back aborted transaction
    run('CREATE VIEW outside_dependency AS SELECT * FROM hp_pg17_backup.hp_sign')
    fails(CLEAN, '2BP01')
    run('DROP VIEW outside_dependency; CREATE TABLE hp_pg17_backup.unrelated(n int)')
    fails(CLEAN, '2BP01')
    assert one('SELECT count(*) FROM hp_pg17_backup.migration_sources') == 9
    run('DROP TABLE hp_pg17_backup.unrelated')
    # Hold the last source so cleanup stops after verifying the first tables, then
    # prove an independent writer cannot invalidate verification before commit.
    with psycopg.connect(dsn, autocommit=True) as cleaner, ThreadPoolExecutor(1) as pool:
        cleaner.execute(sql.SQL('SET ROLE {}').format(sql.Identifier(owner)))
        cleaner.execute("SET statement_timeout='20s'")
        with db.transaction():
            run('LOCK TABLE hp_pg17_backup.hp_sign IN ACCESS EXCLUSIVE MODE')
            done = pool.submit(cleaner.execute, CLEAN)
            until = monotonic() + 10
            while not run("SELECT EXISTS (SELECT FROM pg_locks WHERE pid=%s AND relation='hp_block'::regclass AND mode='ShareLock' AND granted)", (cleaner.info.backend_pid,)).fetchone()[0]:
                if done.done(): done.result()
                if monotonic() > until: raise AssertionError('target not locked during cleanup')
                sleep(0.02)
            # Keep the guard lock until we have tested a direct write to the physical chunk.
            chunk = one('SELECT tableoid::regclass::text FROM hp_block LIMIT 1')
            run("SET LOCAL lock_timeout='250ms'")
            try:
                with db.transaction():
                    run(f'DELETE FROM {chunk} WHERE rowid=1')  # chunk is server-quoted regclass text
            except psycopg.errors.LockNotAvailable:
                pass
            else:
                raise AssertionError('chunk write was not blocked')
        done.result(timeout=20)
    assert one('SELECT count(*) FROM hp_chat') == 3  # target-only initialization event retained
    assert one("SELECT to_regnamespace('hp_pg17_backup') IS NULL")
    assert one("SELECT to_regclass('existing_backup.unrelated') IS NOT NULL")


if __name__ == '__main__':
    dsn = os.environ['HP_MIGRATION_TEST_DSN']
    name = 'hp_migration_test_' + uuid4().hex
    with psycopg.connect(dsn, autocommit=True) as admin:
        # Use a real non-superuser owner so FORCE RLS and lock privileges are exercised.
        owner = name + '_owner'
        admin.execute(sql.SQL('CREATE ROLE {} LOGIN NOSUPERUSER NOBYPASSRLS').format(sql.Identifier(owner)))
        try:
            admin.execute(sql.SQL('CREATE DATABASE {} OWNER {}').format(sql.Identifier(name), sql.Identifier(owner)))
            try:
                test_dsn = make_conninfo(dsn, dbname=name)
                with psycopg.connect(test_dsn, autocommit=True) as db:
                    db.execute('CREATE EXTENSION timescaledb; CREATE EXTENSION pg_trgm')
                    db.execute(sql.SQL('SET ROLE {}').format(sql.Identifier(owner)))
                    exercise(db, test_dsn, owner)
            finally:
                admin.execute(sql.SQL('DROP DATABASE {}').format(sql.Identifier(name)))
        finally:
            admin.execute(sql.SQL('DROP ROLE {}').format(sql.Identifier(owner)))
    print('PASS: native PG -> TimescaleDB migration, full visibility, recovery and locked cleanup')
