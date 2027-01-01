# Native PostgreSQL (17 / 18+) Check & Migration to TimescaleDB

**English** | [简体中文](README_CN.md)

**Skip this for a normal JAR upgrade.** Use this guide only to verify your active PostgreSQL engine or move the 9 event tables from **native PostgreSQL 17 / 18 partitioning** to **TimescaleDB hypertables** without data loss (the 17 dimension, deduplication, rollback, and entity tables and all `rowid` sequences stay in place).

## Requirements

- **PostgreSQL 17**: TimescaleDB `>= 2.17.1` (`>= 2.26.0` for composite Bloom indexes and cold chunk merge).
- **PostgreSQL 18 (`18.7+` recommended)**: TimescaleDB `>= 2.23.0` (`>= 2.32.3` recommended for PG 18 `COPY`, worker-privilege, chunk-lock, and vectorized-filter fixes). Official Docker images: `timescale/timescaledb:2.32.3-pg18` or `timescale/timescaledb-ha:pg18`.
- **Upgrade order**: Update TimescaleDB before upgrading to PG `18.7` / `17.12` (at least `2.32.1` on the 2.32 branch; see [backports](../docs/config.md#versioned-database-capabilities)), or scheduled compression jobs can fail. Do not run this migration on PG 19 with TimescaleDB `2.32.3`.
- **Naming**: Script names (`migrate-pg17-to-timescaledb-step{1,2,3}.sql`) and default backup schema (`hp_pg17_backup`) remain unchanged for compatibility and support both PG 17 and 18.

## Step 1: Check Your Active Engine

Setting `database-type: timescaledb` does not convert existing native partitioned tables in place; HyperProtect stays in native partitioning mode until migrated.

- **In-plugin (`/hp status`)**:
  - `PostgreSQL <major> + TimescaleDB <version> [pg_trgm ✓]` → already on TimescaleDB; no migration needed.
  - `PostgreSQL <major> (Native)` → running native partitioning (adds `[timescaledb ✗ | ...]` and a yellow `⚠` alert if `database-type: timescaledb` fell back; stays quiet when `database-type: postgresql`).
- **Optional SQL check**:

```sql
-- 1) Active extensions (healthy: both timescaledb and pg_trgm)
SELECT extname, extversion FROM pg_extension WHERE extname IN ('timescaledb', 'pg_trgm');

-- 2) Table kind ('p' = native partitioned; 'r' = regular/hypertable)
SELECT n.nspname AS schema, c.relname, c.relkind
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema() AND c.relname = 'hp_block';

-- 3) Run only if query 1 returned timescaledb. Otherwise skip to Step 2.
-- A migrated hp_block returns one row; native partitioning returns none.
SELECT hypertable_name FROM timescaledb_information.hypertables
WHERE hypertable_schema = current_schema() AND hypertable_name = 'hp_block';
```

## Step 2: Install TimescaleDB

Install TimescaleDB on your PostgreSQL host, add `timescaledb` to `shared_preload_libraries`, and restart PostgreSQL:

- [Install on Windows](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Install on Linux](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

## Step 3: Run the Lossless Migration

Keep all files in `scripts/` from the same release together and run `psql` from the repository root (replace `hyperprotect` with your database name). Native PostgreSQL servers that do not want to migrate can keep running natively.

1. **Back up & backfill**: Take an independent `pg_dump`. Start the current plugin once with `database-type: postgresql` so schema upgrades and the legacy rollback backfill complete, then stop the server and all other writers.
2. **Inspect & prepare** (default mode is read-only):
   ```sh
   psql -X -d hyperprotect -f scripts/migrate-timescaledb.psql
   # Confirm database, schema, prefix, and all 9 native event tables, then:
   psql -X -d hyperprotect -v step=prepare -f scripts/migrate-timescaledb.psql
   ```
   Requires all 9 native partitioned tables, a completed backfill marker, and a backup schema name that does not yet exist.
3. **Create empty hypertables**: Set `database-type: timescaledb`, start once in maintenance mode so HyperProtect initializes all 9 hypertables, then **stop the server**. Allow no concurrent writers, DDL, or migrations.
4. **Copy & verify**:
   ```sh
   psql -X -d hyperprotect -v step=copy -f scripts/migrate-timescaledb.psql
   ```
   Every source row is verified per partition by `(time, rowid)` and content; conflicts never overwrite target data. Where supported, `copy` enables chunk skipping per transaction and repairs missing column range stats without rewriting rows. If row-level security (RLS) filters rows for the migration role, `copy` aborts—use a role authorized to read all rows.
5. **Verify & optional cleanup**: Start the server, confirm `/hp status` shows TimescaleDB + `[pg_trgm ✓]`, and spot-check historical `/hp lookup` results. The backup schema stays by default. To drop it later, stop all writers and purge jobs again, then run:
   ```sh
   psql -X -d hyperprotect -v step=drop_verified_backup -f scripts/migrate-timescaledb.psql
   ```
   Cleanup runs in `READ COMMITTED`, locks target tables against writes, and re-verifies every source row before dropping (target-only new rows are allowed; unexpected objects or dependencies roll back atomically—**never use `CASCADE`**). Budget downtime on large databases.

### Flags, Interruptions & Standalone SQL

- **Custom targets**: Pass `-v schema=<schema> -v prefix=<prefix>` to inspect and `prepare` only (`copy` reads the saved manifest). If overriding `-v backup=<name>`, pass the same name to every step.
- **Session rules**: Never pass `-1` (`--single-transaction`) and never run concurrent writers or migrations.
- **Interruptions**: Re-run `step=copy` to resume. If you stop without resuming and compression jobs remain paused, run `-v step=restore_jobs` (restores schedules only; does not finish migration).
- **Standalone SQL alternative**: Do not mix with the wrapper above. Run [step 1 (prepare)](migrate-pg17-to-timescaledb-step1-prepare.sql), initialize hypertables, run [step 2 (copy)](migrate-pg17-to-timescaledb-step2-copy.sql) in an autocommit `psql -X -v ON_ERROR_STOP=1` session (without `-1`), then optionally [step 3 (cleanup)](migrate-pg17-to-timescaledb-step3-cleanup.sql). Keep schema/prefix/backup settings identical across all three files.
- **Legacy backups**: If an older Step 1 ran without creating a migration manifest (`migration_sources` / `migration_jobs`), keep that backup and test recovery in a separate restore database; never mix script versions or fabricate a manifest.

## Optional Post-Upgrade Tuning (PostgreSQL 18+)

- **Authentication (`scram-sha-256`)**: PG 18 deprecates MD5 passwords (login warnings in PG 19+). Set `password_encryption = 'scram-sha-256'` in `postgresql.conf`, use `scram-sha-256` in `pg_hba.conf`, and rotate MD5 role passwords before upgrading.
- **PostgreSQL 18 AIO (`postgresql.conf`, requires restart)**: HyperProtect never edits cluster config. PG 18+ defaults to `io_method = 'worker'` (Linux hosts with `liburing` can try `io_method = 'io_uring'`); tuning `io_workers` (PG 18; auto-scaled in PG 19+) and `effective_io_concurrency` speeds up chunk scans and `VACUUM`.
- **Post-`pg_upgrade` `pg_trgm` `REINDEX`**: After upgrading PG 17 → 18 (especially with OS/ICU collation changes), run an off-peak `REINDEX` on `pg_trgm` GIN indexes (`hp_chat`, `hp_command`, `hp_sign`, or affected chunks/partitions) if PostgreSQL reports a collation mismatch. Skipping on startup is normal and does not affect writes.
