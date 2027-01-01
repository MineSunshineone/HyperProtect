# Configuration

**English** | [简体中文](config_CN.md)

Global settings live in `plugins/HyperProtect/config.yml` (see [default config.yml](../src/main/resources/config.yml)).

## Database Storage

HyperProtect requires an external database (no embedded SQLite). Start with an empty database or schema; changing `database-type`, database, schema, or `table-prefix` (default `hp_`) points to a different dataset and does not migrate history. Audit type IDs are 32-bit.

| Backend | Supported Versions | Notes |
| :--- | :--- | :--- |
| `timescaledb` (default) | PG `18.7+` (recommended) / `17.12+`, TimescaleDB `2.17–2.32+` (`>= 2.23` on PG 18; `2.32.3+` recommended) | Auto-enables `timescaledb` and `pg_trgm` when permitted; falls back to native PG partitioning if `timescaledb` is unavailable or native partitioned tables already exist. Missing `pg_trgm` alone does not change the storage engine. |
| `postgresql` | PG `17 / 18.7+ / 19` (`20` unverified) | Native declarative partitioning. To move to TimescaleDB later, use [scripts/README.md](../scripts/README.md). |
| `mysql` | MySQL `8.0 / 8.4 LTS / 9.7 LTS / 26.10`, MariaDB `11.4 / 11.8 LTS` | Single-table relational layout. |

- **TimescaleDB 2.17.1+ upgrades**: Replace the JAR and restart. Before opening pools, HyperProtect checks active event tables for missing `chunk_column_stats` rows and re-registers only affected columns inside a transaction (no data or chunk rewrites; existing chunks fall back to wider skip bounds). If repair fails, HyperProtect disables chunk skipping on its sessions and retries next startup. External writers creating chunks must also enable `timescaledb.enable_chunk_skipping`.
- **MySQL background index check**: Existing MySQL installs check for `entity_spawn(block_rowid, removed)` (included on new tables). If missing, set `mysql-index-maintenance: true` during a maintenance window and run `/hp reload` or restart (online DDL only; 4s lock wait, 60s JDBC timeout), then disable it afterwards.
- **TimescaleDB index maintenance**: `timescaledb-index-maintenance` defaults to `false`. Enable only in a maintenance window where writes can wait briefly, run `/hp reload`, then disable and reload when done. Scoped to the active database, schema, and prefix; failed steps stay retryable. Does not affect retention, native PostgreSQL, or MySQL.

### Database Inspection & Maintenance (`coreprotect.database`, OP by default)

1. **`/hp database check`** — Read-only audit of the active target. PostgreSQL reports extensions, chunks, and index suggestions (dead-row estimates are not reclaimable bytes); MySQL/MariaDB checks the entity lookup index. No action is needed when healthy.
2. **`/hp database optimize`** — Previews missing and recognized legacy index repairs. Back up first. The same admin confirms via `/hp database optimize confirm <code>` within 2 minutes (clicking only prefills the command). A new preview replaces the old one; target or plan changes require a new preview.
3. **`/hp database progress`** — Shows the active or most recent manual run. Each step commits separately; completed steps stay applied if interrupted. None of these commands purge history or switch engines.

- **`/hp database optimize trim`**: Previews dropping TimescaleDB single-column time indexes already covered by `(time, rowid)` primary keys. Keep them if external reports, exact uncapped counts, or custom same-named indexes rely on them. Compressed tables still require `timescaledb-index-maintenance`, a supported TimescaleDB version, and lock headroom (enabling the toggle also runs the background index worker).
- **`/hp database optimize repack`**: Native PG 19+ only; requires no purge.

### Optional Maintenance Policies

Both default to `0` (off). Invalid values fail closed. Do not enable both as a blanket template—they target different backends.

- **`timescaledb-block-target-mib: 0`** (`64..65536` MiB, target including indexes, not a hard limit; requires `timescaledb-hot-window: auto`): Every 6 hours, samples the newest closed, uncompressed, analyzed `block` chunk from the last 24h matching the current interval. A 24h chunk >125% of target with ≥2,000 estimated rows/segment switches future chunks to 12h; a 12h chunk <37.5% or <500 rows/segment switches back to 24h. Manages only 12h/24h intervals (never custom intervals, retention, segment keys, or past chunks); transition chunks may be shorter. Disabling stops updates without reverting the interval.
- **`postgres-repack-max-mib: 0`** (native PG 19+ only; `32..4096` MiB input cap including indexes, **not** WAL, temp files, or peak disk): Runs via `/hp database optimize repack` or after a manual `#optimize` purge and `VACUUM`. Evaluates at most one of `rollback_state` / `entity_spawn` (≥32 MiB, ≥45% estimated free heap, no other session holding the table) with `REPACK (CONCURRENTLY, ANALYZE)`. Requires admin-installed `pgstattuple`, stats execute privilege, and `MAINTAIN` on the target; never installs or escalates privileges. Final swap still takes a brief exclusive lock. Back up, verify free disk/WAL/replication slots, run off-peak, and disable afterwards. Never run a purge just to test this option.
- **Yielding**: Optional index maintenance yields on pool pressure, disk spill, a pending batch (1,000 rows), or queued rollback updates. Heavy TimescaleDB DDL also checks table and chunk locks (a point-in-time check, not a zero-blocking guarantee). Skipped work stays pending until the next off-peak `/hp reload`.

### Storage Engine Internals

| Aspect | MySQL / MariaDB | Native PostgreSQL 17–19 | PostgreSQL 17/18 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **Table Layout** | Single table | Declarative time partitions (24h / 3d / 7d) | Automatic time hypertables (24h / 3d / 7d) |
| **Cold Compression** | Row-based InnoDB | Row-based + LZ4 payload codecs | **Hypercore columnar** + Bloom/MinMax sparse indexes |
| **Spatial & Time Pruning** | `(wid, x, z, time)` B-tree | 128×128 `grid_x`/`grid_z` + partition pruning | 128×128 `segmentby` + Chunk Skipping |
| **Write Pipeline** | Batched `INSERT` | Binary `COPY` / `UNNEST` + Hi-Lo IDs | Binary `COPY` / `UNNEST` + Hi-Lo IDs |
| **Rollback Flags** | In-place `UPDATE` | Append-only + `hp_rollback_state` | Append-only + `hp_rollback_state` (no chunk rewrites) |
| **NBT & Skulls** | Stored per row | LZ4 + SHA-256 deduplication | LZ4 + SHA-256 deduplication |
| **Online Purge** | Batched `DELETE` (up to 10,000 rows) | Detach/drop eligible partitions | `drop_chunks` for eligible chunks |

### Versioned Database Capabilities

- **Native PostgreSQL 17 / 18 / 19**: Confirms LZ4 support before `BYTEA COMPRESSION lz4`. Spatial grid columns are explicitly `STORED`. PG 18+ reads `pg_stat_io` byte counters and sets `vacuum_truncate=false` on append-only leaves only. PG 18 uses `io_workers`; PG 19 uses `io_min_workers` / `io_max_workers`. Parallel autovacuum is advisory; `REPACK` is opt-in. After `pg_upgrade` to 19, reindex `pg_trgm` indexes off-peak if non-libc character classification differs from `LC_CTYPE`.
- **TimescaleDB 2.17 – 2.32+**: Uses canonical columnstore syntax (`timescaledb.enable_columnstore`, `add_columnstore_policy`, `convert_to_columnstore`) on `>= 2.18` with automatic `2.17.x` fallback. SemVer-gated features: `enable_chunk_skipping` (`>= 2.17.1`), `sparse_index` (`>= 2.22`), PG 18 (`>= 2.23`; `>= 2.32.3` recommended for PG 18 `COPY`, worker, chunk-lock, and vectorized-filter fixes), composite `bloom(c1, c2)` and cold merge (`>= 2.26`). New hypertables scan `(time, rowid)` backwards without creating a default time-only index; existing indexes stay untouched.
- **Upgrade TimescaleDB before PostgreSQL**: For PG 18.7 / 17.12+, scheduler fixes require TimescaleDB `2.27.3`, `2.28.5`, `2.29.3`, `2.30.3`, `2.31.2`, or `2.32.1+` on their respective branches, or scheduled compression jobs can fail while reads/writes keep working. Official TimescaleDB `2.32.3` builds do not support PG 19; an installed incompatible extension halts initialization instead of falling back to native partitions.
- **Existing columnstore data**: `action` is `SMALLINT`; builds before `2.27` no longer get explicit Bloom indexes on it. Check existing chunks against upstream `#9579` before upgrading (HyperProtect does not rewrite them). If catalog views lack a separate compression timestamp, status reports sizes with an unknown time.
- **MySQL & MariaDB**: Uses `CAST(... AS BINARY)`, explicit `utf8mb4` / `utf8mb4_unicode_ci` on new tables, and `sslMode` (`enable-ssl: true` → `REQUIRED` on MySQL / `trust` on MariaDB; `enable-ssl: false` → `PREFERRED` on MySQL / `disable` on MariaDB). Setting `mysql-allow-public-key-retrieval: true` adds `allowPublicKeyRetrieval=true` only as a fallback for unencrypted MySQL 8.4/9.x `caching_sha2_password` (logs a TLS advisory). MariaDB is auto-detected to use `max_statement_time`, `allowLocalInfile=false`, and `permitNoResults=true` (Connector/J `>= 3.5.0` recommended for `connectionCollation`).

## Status and Update Checks

- **`/hp status`** (`/co status`): Shows installed version, latest stable release, earliest recorded plugin version in the DB, storage backend, queues, pools, logical CPUs, heap, memory budgets, and integrations. Status has its own worker. A cold storage cache gets up to 200 ms to refresh in the background; if the database is slow or offline, local metrics still appear. Database health reflects normal traffic, not a live ping. With `check-updates: true`, queries Modrinth and falls back to GitHub Releases; pending, unavailable, cached, and disabled states are labeled. Spill, drop, retry, and reserve counters appear only when non-zero.
- **`/hp status detail`** (`/hp status 2`):
  - **Age & DB size**: Age starts from the earliest valid HP version record under the active prefix; DB size covers the whole database (cached 5 minutes).
  - **HP memory estimate**: Covers the in-memory queue, spill buffers, dedup weights, farm arrays, and sampled active rollback data—not total JVM heap or exact retained plugin size.
  - **TimescaleDB compression**: Reports the newest compressed chunk, earliest cold threshold, next policy check, and projected compression (cached 30 seconds). Projected sizes use the next batch's current footprint and same-table historical compression ratio (excluding future writes; without samples, shows input size only; batches >64 chunks skip size estimation). Probes run asynchronously on demand.

## Ingestion and Rollback Budgets

- **`memory.queue`**: Sets main record capacity (estimated at 512 B/event; not a hard heap limit). Uncommitted retries keep their slots and run ahead of new ordinary events.
- **`memory.disk-spill`**: Bounds temporary spill files (`0` disables). **Not a write-ahead log—does not survive crashes or restarts.**
- **Reserve & overflow**: Unencodable live objects share a bounded reserve with priority retries. When main queue and spill fill, noncritical machine events are dropped and counted; if the reserve fills, critical submissions fail explicitly. Check `/hp status` and inspect DB/disk health.

`memory.profile` sets targets for `auto` entries as fractions of `-Xmx` (parentheses show MiB clamps). Targets are on-demand, not pre-allocated at startup:

| Profile | Write queue | Runtime caches | PG deduplication | Initial rollback/restore window |
| :--- | :--- | :--- | :--- | :--- |
| `auto` (default) | 0.30% (32–512) | 0.12% (16–256) | 0.10% (8–256) | 1/16 (16–2,048) |
| `low` | 0.08% (16–128) | 0.04% (8–64) | 0.02% (2–16) | 1/32 (8–512) |
| `balanced` | 0.15% (32–256) | 0.08% (16–128) | 0.04% (4–32) | 1/20 (16–1,024) |
| `high` | 0.50% (64–512) | 0.20% (32–512) | 0.20% (16–512) | 1/8 (32–4,096) |

- **Sizing rules**: Queue slots round up to a power of two (max `1,048,576`). `memory.disk-spill: auto` is 4× the queue byte target (2× on `low`). Runtime caches scale by entry count and dedup caches by weight; neither measures actual heap bytes directly.
- **`memory.rollback: auto`**: Table values are an **initial window, not a hard ceiling**. Main and item queries share the budget; when full, a fresh heap check opens another window if headroom allows (e.g., `auto` on an 8 GiB heap starts at 512 MiB and can grow without switching to `high`).
- **Explicit rollback ceiling**: Set a fixed size (`1G`) or percentage (`50%`), clamped to `4 MiB .. -Xmx`. Even if equal to the profile's initial window, an explicit value acts as a hard ceiling.
- **Heap reserve**: All modes reserve `1/32` of `-Xmx` (8–256 MiB) for the server, checked at admission, roughly every 4 MiB, on window renewal, and before dispatching world edits. Transient dips do not permanently shrink later allowances. Running out of headroom or hitting a ceiling aborts before world changes rather than truncating results. HyperProtect also checks space for both sort arrays and estimates an additional 72 bytes per row for undo capture before dispatch. These checks cannot prevent every JVM out-of-memory error.
- **Status & reloads**: `/hp status` includes buffered rows in the main watermark (retries/deferred are subsets; reserve is separate) and shows the effective rollback allowance when lower than target. `/hp reload` updates spill, caches, and future rollback budgets immediately; changing queue slot count requires a **server restart** (same rounded slot count needs no restart).

## Automatic Data Retention

**Free on all backends, off by default.** Back up first: purged history can no longer be looked up or rolled back. On MySQL/MariaDB, check for an existing `auto-purge` duration before upgrading—it now takes effect.

This example deletes only chat and command records older than 90 days in `world_nether`, every day at 03:30. Put these top-level keys in `config.yml`, then run `/hp reload`.

```yaml
auto-purge: 90d
auto-purge-time: "03:30"
auto-purge-tables: chat,command
auto-purge-world: world_nether
```

- **Retention:** `false` disables cleanup. Use `30d`, `12w`, `6mo`, or a whole number of days. Minimum 24 hours. The legacy `auto-purge: true` with `auto-purge-time: 30d` still means 30 days, not a clock time.
- **Schedule:** `interval` (default) runs about every six hours of uptime. `"HH:mm"` uses the server JVM's local clock instead. A missed minute is not replayed. A repeated minute runs at most once per local date within the same runtime.
- **Scope:** Use `all` and `"*"` (defaults) for all eligible history. To narrow the scope, list `chat`, `command`, `session`, `sign`, `item`, `container`, `entity_container` or `entity_interaction`, separated by commas. An exact world name requires an explicit list. Invalid schedules and lists disable cleanup; an unknown world skips the run. No filtered run drops a partition or chunk.
- **Online writes:** Scheduled jobs and `/hp purge t:30d` leave the audit writer running. PostgreSQL can drop expired partitions, TimescaleDB can drop eligible chunks, and MySQL/MariaDB deletes up to 10,000 rows per batch. Allow one extra database connection. Locks can briefly delay writes. Manual world, radius, event and time-range filters pause writes. Keep `#optimize`, rollback, restore and reload in separate maintenance windows.

## Optional: Merge Old Compressed Block Chunks

**Disabled by default.** On TimescaleDB `>= 2.26`, merges small historical chunks of the active `<prefix>block` table to cut planning time on full-history coordinate lookups. Re-partitions rows on disk only—does not delete/aggregate events, resize new chunks, change compression windows, enable index maintenance, or touch other tables.

```yaml
timescaledb-cold-merge: false          # true to enable, then /hp reload or restart
timescaledb-cold-merge-after-days: 30  # min age of newest edge in group (1–3650, >= span)
timescaledb-cold-merge-span-days: 7    # merged chunk width in days (2–28)
timescaledb-cold-merge-hour-utc: 20    # UTC hour 0–23 (20 = 04:00 UTC+8)
timescaledb-cold-merge-max-mib: 4096   # max recorded compressed input size (1–65536; not WAL/temp cap)
```

- **Schedule**: Checked once per minute; at most one attempt per UTC day while running, merging one oldest eligible group. Missed windows are not replayed (restarting inside the window can trigger another attempt). Creates no DB jobs. Disabling stops future runs without splitting merged chunks.
- **Eligibility**: 2–64 adjacent compressed chunks filling one Unix-epoch-aligned interval. Skips hot chunks, gaps, boundary crossings, and oversized groups. With `auto-purge`, leaves one full target span of margin inside retention (e.g., 30d retention + 30d merge age matches nothing).
- **Safety**: Invalid settings log a warning and disable merging; check `TimescaleDB cold merge` logs for results or skip reasons. Back up and test lookups/purges on a copy first—rewriting cold chunks can block queries on them, and partial purges over wider chunks cost more. Unobtainable candidate locks skip immediately; other lock waits cap at 2s, SQL at 60s, and failures roll back cleanly. Choose off-peak hours, leave disk/WAL headroom, and avoid restart loops to clear backlogs.

## Automatic Windows & High-Noise Defaults

Leave both windows on `auto` unless you need a fixed interval.

| Setting | `auto` behavior | Fixed override |
| :--- | :--- | :--- |
| `timescaledb-hot-window` | Large tables estimate the last 24h of writes from hot chunks and pick the longest of 7d, 3d, or 1d fitting inside half of `shared_buffers` (floor: 24h; no data starts at 24h). Small tables stay at 7d. | `24h`, `3d`, etc. (`1h`–`365d`); applies to all event tables. |
| `farm-control.container-coalescing.window-seconds` | Machine-container batches only. Starts at 30s; adjusts every 10s to 10s, 30s, or 60s by machine rate (shrinks to 5–10s under many active batches or high heap pressure). | `30`, `30s`, `2m` (`1s`–`1d`). |

- **Compression is not deletion**: Closed chunks compress after aging past the hot window. Background job cadence: every `2h` for `12h–24h` (including the 24h auto floor), `6h` for `>24h–3d`, `12h` for `>3d` (including 7d small tables), and `1h` only for explicit `<12h`. Only plugin-created, unedited policies are rescheduled; pre-upgrade policies keep their interval and update compression age only. `auto` re-evaluates roughly every 6h without scanning rows or decompressing chunks. Reload or restart after edits. Ignored on native PostgreSQL and MySQL.
- **Coalescing scope**: Player events bypass machine batches; batches flush early on count limit or inspection. In `COALESCE` mode, bulk machine items group up to `rules.machine-container.sample-interval-seconds` (default 300s), capped at 10× the current ordinary window in `auto` mode. Invalid durations warn and fall back to `auto`.
- **High-noise defaults**: `water-flow`, `lava-flow`, and `logging.mob-farms.vehicle-destroy-environmental` default to `false` to prevent Nether/cobble-generator flow bloat and boat/minecart farm spam from exhausting 32-bit `entity` IDs. Player buckets/dispensers, explosions (`#tnt`, `#creeper`), player vehicle breaks, named/occupied vehicles, and non-empty container vehicles remain logged.

## Debug Timing

Set `debug-timing: true` (default `false`) and run `/hp reload` to append elapsed `ms` to lookups, pagination, inspector clicks, rollbacks/restores, purges, teleports, reloads, and status checks.

## Per-World Configuration

Copy `config.yml` (or create a partial override file) named `<world_folder>.yml` (e.g. `world_nether.yml`) in `plugins/HyperProtect/`, then restart or run `/hp reload`. Omitted keys inherit from `config.yml`.

- Example: put `entity-kills: false` in `world_nether.yml` to disable kill logging in the Nether. `rollback-entities` is read from the global config, not per world.

## Disabling Logging (`blacklist.txt`)

Create `plugins/HyperProtect/blacklist.txt` with one entry per line, then restart or run `/hp reload`. Blocks, entities, and items require namespaces (e.g. `minecraft:`).

- **Users / sources**: Player names or non-player actors (`#creeper`).
- **Commands**: e.g. `/help`.
- **Blocks**: e.g. `minecraft:stone` (affects `block` actions only).
- **Entities**: e.g. `minecraft:creeper` (disables death logs; renamed entities are still logged).
- **Source-scoped filters (`id@user`)**: Filters `block`, `kill`, `item`, and `container` actions for that ID only when caused by that actor. Item and container actions only match `id@user` rules.

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```
