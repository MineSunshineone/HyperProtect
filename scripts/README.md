# Plain PostgreSQL (17 / 18+) Self-Check & Lossless Migration to TimescaleDB

**English** | [简体中文](README_CN.md)

This guide is for HyperProtect deployments currently running on **native PostgreSQL 17 / 18 declarative partitioning**. It explains how to verify which engine is actually active and how to migrate the 9 historical event tables to **TimescaleDB hypertables** without losing data (keeping all 17 non-event dimension/dedup/rollback/entity tables and all `rowid` sequences in place).

> **Version & Docker Requirements:**
> - **PostgreSQL 17**: TimescaleDB `>= 2.17.1` (`>= 2.26.0` for composite Bloom sparse indexes and cold chunk merge).
> - **PostgreSQL 18 (18.7+ recommended)**: requires **TimescaleDB `>= 2.23.0`**; **TimescaleDB `>= 2.32.3`** is strongly recommended for PG 18 `COPY`, background-worker owner-privilege, chunk-lock, and vectorized filter fixes.
> - **Upgrade order**: before PG 18.7 / 17.12, update TimescaleDB (at least 2.32.1 on the 2.32 branch; see [backports](../docs/config.md)) or scheduled compression can fail. Do not run this migration on PG 19 with TimescaleDB 2.32.3.
> - **Official PG 18 Docker images**: `timescale/timescaledb:2.32.3-pg18` or `timescale/timescaledb-ha:pg18`.
> - Existing migration filenames (`scripts/migrate-pg17-to-timescaledb-step{1,2,3}.sql`) and default backup schema (`hp_pg17_backup`) are kept unchanged for backward compatibility and are fully compatible with PostgreSQL 17 and 18.

---

## Quick path: native PostgreSQL to TimescaleDB only

**Skip this for a JAR upgrade.** Keep the `scripts/` files from one release together and run `psql` from the repository root against your target database (example: `hyperprotect`). Default mode only inspects. Start the new plugin once in native mode for backfill, stop all writers, take a restorable backup and install a compatible TimescaleDB build before preparation.

```sh
psql -X -d hyperprotect -f scripts/migrate-timescaledb.psql
# Check the database, schema, prefix and all nine native event tables before proceeding.
psql -X -d hyperprotect -v step=prepare -f scripts/migrate-timescaledb.psql
# Set database-type: timescaledb. Start once in maintenance mode to create hypertables. Stop again.
psql -X -d hyperprotect -v step=copy -f scripts/migrate-timescaledb.psql
```

For custom names add `-v schema=game -v prefix=co_` to inspection and preparation only. Copy reads the source manifest. If overriding `-v backup=backup_name`, use the same name throughout. Retry `copy` after interruptions; `restore_jobs` only restores scheduling. The backup stays by default. Only after checking historical lookups and stopping writers again should you consider `-v step=drop_verified_backup`. Never use `-1` or run concurrent writers or migration sessions. The steps below explain the same workflow and standalone SQL alternative; do not run both.

## Step 1: Install TimescaleDB (If Not Yet Installed)

TimescaleDB is a native PostgreSQL server extension. Install it on your PostgreSQL host, add `timescaledb` to `shared_preload_libraries`, and restart PostgreSQL:

- [Timescale Docs | Install TimescaleDB on Windows](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Timescale Docs | Install TimescaleDB on Linux](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

---

## Step 2: Self-Check Which Engine Is Actually Active

> **Note:** Even if your `config.yml` already says `database-type: timescaledb`, if the extension was not installed when tables were first created, HyperProtect automatically fell back to native PostgreSQL declarative partitioning and created native partitioned tables. Even after installing TimescaleDB later, existing native partitioned tables cannot be converted in place and remain in native PostgreSQL mode until migrated.

### Option A (Recommended — In-Plugin Check)

Run `/hp status` (or `/co status`) and inspect the **DB** line:

- **`PostgreSQL <major> + TimescaleDB <version> [pg_trgm ✓]`** (e.g. `PostgreSQL 18 + TimescaleDB 2.32.3 [pg_trgm ✓]`) → TimescaleDB hypertables and `pg_trgm` are truly active; no migration needed.
- **`PostgreSQL <major> (Native)`** (e.g. `PostgreSQL 18 (Native)` or `PostgreSQL 17 (Native)`) → you are actually running **plain PostgreSQL** (if `config.yml` requested `database-type: timescaledb` and fell back, it additionally displays `[timescaledb ✗ | ...]` and a yellow **`⚠`** alert distinguishing missing `timescaledb` vs. existing native partitioned tables; explicitly configured `database-type: postgresql` stays quiet with no extra warning).

### Option B (SQL Check, Optional)

```sql
-- 1) Check installed extensions
SELECT extname, extversion FROM pg_extension WHERE extname IN ('timescaledb', 'pg_trgm');
-- Expected (healthy): both timescaledb and pg_trgm are returned, e.g.:
--   timescaledb | 2.32.3
--   pg_trgm     | 1.6
-- If timescaledb is missing (or 0 rows), TimescaleDB is not enabled.

-- 2) Check hp_block relation kind
SELECT n.nspname AS schema, c.relname, c.relkind
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema() AND c.relname = 'hp_block';
-- Expected:
--   relkind = 'r' -> healthy (regular table / TimescaleDB hypertable; verify with query 3)
--   relkind = 'p' -> native partitioned table (plain PostgreSQL; migration needed)

-- 3) (When timescaledb is enabled) Confirm hp_block is a TimescaleDB hypertable
SELECT hypertable_name FROM timescaledb_information.hypertables
WHERE hypertable_schema = current_schema() AND hypertable_name = 'hp_block';
-- Expected: returns 1 row (`hp_block`), confirming TimescaleDB hypertables are active.
```

---

## Step 3: Lossless Migration to TimescaleDB Hypertables

- **Not ready to migrate yet**: Upgrading the plugin keeps existing plain PostgreSQL databases running smoothly in native partitioning mode with no forced shutdown.
- **Run the 3-step lossless migration** (original partitioned tables stay preserved in an isolated backup schema until every row is verified):
  1. **Back up & finish legacy backfill**: Retain an independent `pg_dump`. Start the current plugin once with `database-type: postgresql` to finish schema upgrades and the legacy rollback backfill on the original tables, then stop it. Install TimescaleDB and restart PostgreSQL.
  2. **Run [Step 1: prepare](migrate-pg17-to-timescaledb-step1-prepare.sql)**: Run as the migration administrator. It requires all nine native partitioned tables, a completed backfill marker, and a backup schema name that **does not exist**. For custom schemas/prefixes, use identical settings across all three scripts.
  3. **Initialize empty hypertables**: Set `database-type: timescaledb`, start once in maintenance mode to initialize all nine hypertables, then **stop the server**. Allow no other writers, DDL, or concurrent migrations during the copy.
  4. **Run [Step 2: copy and verify](migrate-pg17-to-timescaledb-step2-copy.sql)**: Run in a dedicated autocommit session (e.g. `psql -X -v ON_ERROR_STOP=1 -f scripts/migrate-pg17-to-timescaledb-step2-copy.sql`, **without `-1`**). If row-level security (RLS) would filter data for the migration role, the script fails rather than accepting partial visibility. Use a migration role authorized to read all rows. Where TimescaleDB supports it, the script turns on chunk skipping in each copy transaction and checks range stats after every table, re-registering only columns with gaps without rewriting rows; if repair fails, keep the backup, check table ownership, and retry. Each source row is verified by `(time, rowid)` and content within its partition. Conflicts never overwrite the target: retain the backup, investigate the reported key, then retry. An interruption can leave compression jobs paused; to stop without resuming the copy, rerun Step 2 with `operation` set to `restore_jobs` (this only restores schedules and does not finish the migration).
  5. **Verify & optional cleanup**: After success, start the server, check `/hp status` (`PostgreSQL <major> + TimescaleDB ... [pg_trgm ✓]`), and use `/hp lookup` to verify historical events. Then stop the server, other writers and purge jobs again. In a fresh `READ COMMITTED` session run the optional [Step 3: cleanup](migrate-pg17-to-timescaledb-step3-cleanup.sql). Cleanup locks the targets against writes and compares every source row again before committing. Missing or changed data retains the entire backup; target-only events are allowed. Budget downtime for large databases. Unexpected objects or external dependencies roll back cleanup atomically; **do not substitute `CASCADE`**.

> **Legacy backup note:** If you already ran an older Step 1 without a migration manifest (`migration_sources` / `migration_jobs`), keep that backup and rehearse recovery in a separate restore database; do not mix script versions or fabricate a manifest.

---

## PostgreSQL 18+ Upgrade & Tuning Notes (Optional Off-Peak Maintenance)

- **Authentication (`scram-sha-256`)**: PostgreSQL 18 deprecates MD5 password authentication (emitting warnings on `CREATE ROLE`/`ALTER ROLE`, with login warnings in PG 19+). Ensure `password_encryption = 'scram-sha-256'` in `postgresql.conf`, use `scram-sha-256` in `pg_hba.conf`, and rotate legacy MD5 role passwords before upgrading.
- **PostgreSQL 18 AIO advisory tuning (`postgresql.conf`, requires restart)**: HyperProtect never modifies cluster-level settings automatically. On PostgreSQL 18+, `io_method = 'worker'` is enabled by default (Linux hosts built with `liburing` can optionally set `io_method = 'io_uring'`), and tuning `io_workers` (PG 18; auto-scaled in PG 19+) and `effective_io_concurrency` can speed up historical partition/chunk scans and `VACUUM`.
- **Post-`pg_upgrade` `pg_trgm` GIN `REINDEX` (off-peak)**: If you upgrade an existing cluster from PostgreSQL 17 to PostgreSQL 18 via `pg_upgrade` (especially with OS/ICU collation changes), plan an off-peak `REINDEX` of `pg_trgm` GIN indexes on `hp_chat`, `hp_command`, and `hp_sign` (or affected child chunks/partitions) if PostgreSQL reports a collation version mismatch. Skipping this during startup is normal and does not affect writes, but reindexing during a maintenance window keeps substring lookups accurate.
