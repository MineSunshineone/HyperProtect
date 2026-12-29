<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/banner.jpg" alt="HyperProtect — fast, modern, lightweight" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml"><img src="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml/badge.svg" alt="CI" /></a>
  <a href="https://bstats.org/plugin/bukkit/HyperProtect/35912"><img src="https://img.shields.io/bstats/servers/35912?label=bStats%20Servers&color=3b82f6" alt="bStats Servers" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-Artistic--2.0-blue.svg" alt="Artistic License 2.0" /></a>
  <img src="https://img.shields.io/badge/Paper%20%2F%20Folia-1.21%E2%80%9326.4.1-orange" alt="Paper & Folia 1.21-26.4.1" />
  <a href="https://qm.qq.com/q/3XXJQfqu2Q"><img src="https://img.shields.io/badge/QQ%20Group-1064723125-12B7F5?logo=tencentqq&logoColor=white" alt="QQ Group 1064723125" /></a>
</p>

<div align="center">

[![Modrinth](https://img.shields.io/badge/Modrinth-1BD96A?logo=modrinth&logoColor=white)](https://modrinth.com/plugin/hyperprotect)
[![Hangar](https://img.shields.io/badge/Hangar-2563EB)](https://hangar.papermc.io/MineSunshineone/HyperProtect)
[![MineBBS](https://img.shields.io/badge/MineBBS-168669)](https://www.minebbs.com/resources/hyperprotect-coreprotect-pg-timescaledb-folia-craftengine.19305/)
[![SpigotMC](https://img.shields.io/badge/SpigotMC-D97706?logo=spigotmc&logoColor=white)](https://www.spigotmc.org/resources/hyperprotect.141358/)
[![KLPBBS](https://img.shields.io/badge/KLPBBS-53852D)](https://klpbbs.com/thread-176054-1-1.html)

</div>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README.md"><img src="https://img.shields.io/badge/English-2563eb?style=flat" alt="English" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README_CN.md"><img src="https://img.shields.io/badge/%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87-64748b?style=flat" alt="简体中文" /></a>
</p>

---

**HyperProtect** is a high-performance, drop-in fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) built for modern **Paper / Purpur / Folia 1.21–26.4.1** servers, powered by **PostgreSQL 18.7+ / 17 + TimescaleDB (Hypercore)** (**PostgreSQL 18.7 + TimescaleDB 2.32.3+** recommended), **native PostgreSQL 18.7+ / 17 partitioning**, **MySQL 8.0/8.4/9.x/26.10 & MariaDB 11+**, and zero-NMS **CraftEngine** integration.

> **100% CoreProtect Feature Parity**: Retains all CoreProtect commands (`/co`, `/hp`), permissions (`coreprotect.*` & `hyperprotect.*`), `CoreProtectAPI`, and logging/rollback features (high-noise loggers are off by default in `config.yml` and can be re-enabled anytime; legacy SQLite is replaced by PostgreSQL / TimescaleDB / MySQL).
>
> Independent community fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** ([LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE)); not affiliated with PlayPro.

## Key Enhancements Beyond CoreProtect

- **Complete CoreProtect Drop-in Compatibility**: Keeps `provides: [CoreProtect]`, `net.coreprotect.CoreProtectAPI`, all `/co` & `/hp` commands, and `coreprotect.*` + `hyperprotect.*` permissions so third-party plugins work without modification.
- **Storage**: Native PostgreSQL partitions, TimescaleDB hot rowstore and cold columnstore, or MySQL / MariaDB. Run `/hp database check` for a read-only inspection. See [configuration](docs/config.md) for version requirements and optional maintenance.
- **High-Throughput, Low-Footprint Pipeline**: Bounded MPSC queue with asynchronous disk spill, proportional heap-aware memory budgets (`memory.profile: auto`), binary `COPY` / `UNNEST` batching, LZ4 binary codecs, and SHA-256 metadata/skull deduplication.
- **Paper & Folia 1.21–26.4.1 Native**: Region-safe async lookups, keyset pagination with direct page jumps, cooperative 6 ms Folia region-scheduled rollbacks, and full 1.21–26.4.1 block/entity coverage.
- **Zero-NMS CraftEngine & WorldEdit**: Soft-depend integration for **CraftEngine `26.5–26.12+`** custom blocks, furniture, items, and localized names, plus **WorldEdit `7.3+` / FAWE `2.11+`** logging.
- **Smart Defaults & `x9999` Coalescing**: Production-safe defaults disable high-noise natural lava/water flow and environmental boat/minecart farm spam out of the box (while keeping player buckets, explosions, named/occupied vehicles, and non-empty container vehicles logged), plus optional `x9999` bulk machine-container merging.
- **Online CoreProtect Migration**: Built-in `/hp migrate` streams legacy CoreProtect MySQL databases directly into PostgreSQL/TimescaleDB with checkpoint resume and optional noise filtering.
- **Localization and Update Checks**: Built-in `en` / `zh-cn` / `zh-tw` localization, Adventure native translatable components, clickable pagination, and Modrinth update notifications.

## Why HyperProtect Is Fast & Storage-Efficient

Traditional CoreProtect deployments on MySQL/SQLite suffer from massive single-table B-tree bloat, slow `UPDATE`/`DELETE` lock contention during rollbacks and purges, and repetitive NBT/skull storage. HyperProtect redesigns the storage and query engine from the ground up for **PostgreSQL 17/18 + TimescaleDB**:

### Why It's Fast

- **Bounded Ingestion and Batch Writes**: New events and retained retries share the main queue capacity. Eligible overflow is staged for asynchronous disk writes; live objects use a separate bounded reserve. PostgreSQL batches use binary `COPY` / `UNNEST` and Hi-Lo ID allocation.
- **Time Partitioning + 128×128 Spatial Grid Indexing**: Tables are chunked by `time` (24h / 3d / 7d) and indexed on `(wid, grid_x, grid_z, time DESC, rowid DESC)` and `(wid, x, z, y, time DESC, rowid DESC)`. `/co i`, `/co l`, and `/co near` prune chunks by time, push `grid_x`/`grid_z` (`=` / `ANY`), probe hot chunks first on Page 1, and use scalar `time <= ?` keyset cursors on Page 2+ so queries avoid scanning cold history.
- **Deferred Joins & Base-Table Reads**: Lookup and inspector queries read base hypertables directly and defer `hp_item_meta_map` / `hp_rollback_state` joins to only the final page rows; `#rolledback` and container/sign restores reverse-drive directly from the tiny `hp_rollback_state` table.
- **Online Retention**: On PostgreSQL 17/18+ and TimescaleDB, `/hp purge t:30d` and scheduled retention allow audit writes to continue. Eligible expired partitions or chunks can be dropped as a unit. Partial ranges and active entity references need additional checks. See [configuration](docs/config.md) for scoped purges, lock waits and `#optimize`.

### Why It Saves Storage

- **TimescaleDB Hypercore Columnar Compression**: Cold chunks automatically transition to columnar storage segmented by `(wid, grid_x, grid_z)` with Bloom & MinMax sparse indexes, delta-encoding timestamps and coordinates while allowing queries to skip irrelevant chunks without decompressing them.
- **Append-Only Event Tables (Zero MVCC Bloat)**: Rollback flags live in a separate `hp_rollback_state` table instead of mutating historical event rows in place — keeping compressed chunks immutable and preventing dead-tuple bloat.
- **LZ4 Codecs & SHA-256 Deduplication**: Item NBT metadata and skull profiles are LZ4-compressed and content-deduplicated into `hp_item_meta_map` and `hp_skull_profile_map`; repeated enchanted/custom items or skulls store only an 8-byte reference instead of duplicating kilobytes of binary data per row.
- **`x9999` Machine Coalescing & Clean Defaults**: High-frequency farm containers (`#hopper`, `#dropper`, `#crafter`, `#copper_golem`) coalesce bulk transfers into compact records while keeping valuable/NBT/CraftEngine items logged individually.

### Backend Comparison: MySQL / MariaDB vs PostgreSQL 17/18+ vs TimescaleDB

| Aspect | MySQL 8.0/8.4/9.x/26.10 & MariaDB 11+ | Native PostgreSQL 17/18+ | PostgreSQL 17/18 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **Table Layout** | Monolithic single table | Declarative time partitions (24h / 3d / 7d) | Automatic time hypertables (24h / 3d / 7d) |
| **Cold Storage Compression** | Row-based InnoDB only | Row-based + LZ4 payload codecs | **Hypercore columnar compression** + Bloom/MinMax sparse indexes |
| **Spatial & Time Pruning** | `(wid, x, z, time)` B-tree | 128×128 `grid_x`/`grid_z` + partition pruning | 128×128 `segmentby` + Chunk Skipping (skips compressed chunks) |
| **Write Pipeline** | Batched `INSERT` | **Binary `COPY`** / `UNNEST` + Hi-Lo IDs | **Binary `COPY`** / `UNNEST` + Hi-Lo IDs |
| **Rollback Writes** | In-place `UPDATE` on event rows | Append-only events + `hp_rollback_state` | Append-only events + `hp_rollback_state` (zero chunk rewrites) |
| **NBT & Skull Storage** | Duplicated per row | LZ4 + SHA-256 deduplication dictionaries | LZ4 + SHA-256 deduplication dictionaries |
| **Online Purge (`/hp purge`)** | Row-by-row `DELETE` scans | Atomic partition detach and drop | `drop_chunks` for eligible chunks |

### Real-World Benchmark (5.5B Rows, 335 Days History)

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-en.svg" alt="HyperProtect vs Legacy MySQL Latency Benchmark (5.5B Rows, 335 Days)" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-en.svg" alt="HyperProtect vs Legacy MySQL Storage & Compression Benchmark (5.5B Rows, 335 Days)" width="100%" />
</p>

## Upgrading from 26.12.10

**If your current setup works well, upgrading is optional.** To upgrade, stop cleanly, back up the database and plugin directory, replace the JAR and restart. Keep the same backend, schema, prefix and configuration. No migration or SQL is required. Verify `/hp status`, `/hp database check`, one old lookup and one new event. If nothing needs attention, you are done.

## Requirements & Quick Start

- **Server**: Paper, Purpur, or Folia **1.21 – 26.4.1**
- **Java**: **Java 21+** runtime (Java 25+ for Minecraft 26.x servers)
- **Database**: **PostgreSQL 18.7+ (recommended; 17.12+ supported) + TimescaleDB (`2.32.3+` recommended; `2.17–2.32+` supported, `>= 2.23` required on PG 18) + `pg_trgm`** (**strongly recommended, default**), **PostgreSQL 18.7+ / 17** (native 19; 20 unverified), or **MySQL 8.0/8.4 LTS/9.7 LTS/26.10 / MariaDB 11.4/11.8 LTS**

> **Strongly Recommended**: For new deployments and upgrades, we recommend **PostgreSQL 18.7+ with TimescaleDB `2.32.3+` and `pg_trgm`** to combine Hypercore columnar compression with PostgreSQL 18 native asynchronous I/O (`io_method = 'io_uring'` on Linux or `'worker'`) for fast chunk scans and `VACUUM`. Because TimescaleDB is a native PostgreSQL server extension, install it on your PostgreSQL host first and restart PostgreSQL:
> - [Timescale Docs | Install TimescaleDB on Windows](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
> - [Timescale Docs | Install TimescaleDB on Linux](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

1. Download the HyperProtect JAR from [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases) or one of the platforms listed above and place it in `plugins/`.
2. Start the server once to generate `plugins/HyperProtect/config.yml` (defaults to `database-type: timescaledb`), then configure your database (see [config.yml](https://github.com/MineSunshineone/HyperProtect/blob/main/src/main/resources/config.yml) and [docs/config.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md)):

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # or HYPERPROTECT_PG_PASSWORD env var
```

3. **Automatic Extension Setup & Fallback Alerts (Zero Manual DDL)**:
   - On startup, HyperProtect automatically attempts `CREATE EXTENSION IF NOT EXISTS timescaledb` (when `database-type: timescaledb` is configured and tables are not already natively partitioned) and `CREATE EXTENSION IF NOT EXISTS pg_trgm` (for fast chat/command substring lookups).
   - If `timescaledb` is not installed on the PostgreSQL server, not preloaded in `shared_preload_libraries`, cannot be enabled due to role privileges, or **native partitioned tables already exist** (for example, `timescaledb` was previously selected before installing the extension, causing an automatic fallback that created native partitions), HyperProtect **gracefully falls back to / stays in native PostgreSQL partitioning** so your server still starts, and logs localized warnings on startup and in `/hp status`.
   - If you use a **least-privilege (non-superuser)** database role, run the following once as a database admin before first startup:

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
```

   - If you intentionally want plain PostgreSQL without TimescaleDB, set `database-type: postgresql` in `config.yml`.

4. **Migrate only when changing backends.** Native PostgreSQL can stay native. To switch to TimescaleDB, follow the [offline migration guide](scripts/README.md). For legacy CoreProtect MySQL imports use `/hp migrate`, not `/hp database optimize`.

## Enhanced Compatibility

| Plugin | Supported Versions | Notes |
| :--- | :--- | :--- |
| **CraftEngine** | `26.5 – 26.12+` | Custom blocks, furniture, items, virtual containers, and localized names; legacy `0.0.x` safely degrades to no-op |
| **WorldEdit** | `7.3+` | Edit session and block-entity logging (minimum API check `7.1+`) |
| **FastAsyncWorldEdit (FAWE)** | `2.11+` | Async batch processor logging (2.x line; built against `2.15.0`) |

## Commands & Inspector

Commands accept `/hp`, `/hyperprotect`, `/co`, `/core`, or `/coreprotect` (full reference in [docs/commands.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/commands.md)).

| Command | Description |
| :--- | :--- |
| `/hp inspect` (`/hp i`, `/co i`) | Toggle the block/container inspector (left-click: placed; right-click: adjacent broken / container / door / button). |
| `/hp lookup <params>` (`/hp l`, `/co l`) | Query blocks, containers, items, kills, signs, chat, commands, sessions, and interactions (e.g. `t:7d`, `a:container`, `b:oak_stairs`, `u:#tnt`). |
| `/hp rollback <params>` (`/hp rb`, `/co rb`) | Roll back changes (supports `#preview`, `/hp apply`, `/hp cancel`, `/hp undo`). |
| `/hp restore <params>` (`/hp rs`, `/co rs`) | Restore previously rolled-back changes. |
| `/hp status` (`/co status`) | Show installed and latest stable versions, initial database version, storage, queue, pools, CPU, heap, budgets and integrations. |
| `/hp status detail` (or `/hp status 2`) | Age since the earliest valid HP version record under this prefix, and whole database size. HP memory estimates the in-memory queue, spill buffers, dedup weights, farm arrays and sampled active rollback data, not the JVM heap or the plugin’s exact retained size. TimescaleDB shows the newest compressed chunk, earliest cold threshold, next policy check and projected compression. Sizes use the next batch’s current footprint and same-table historical compression ratio, excluding future writes. Without samples only the input size is shown. Storage probes run asynchronously on demand. Database size is cached for 5 minutes, compression for 30 seconds. Batches over 64 chunks skip the size estimate. |
| `/hp purge t:<time>` (`/co purge`) | Remove old history. Cutoff-only purges can run online on PG and TimescaleDB; scoped purges pause writes. |
| `/hp database check` | Read-only checks. Preview with `/hp database optimize`, confirm as prompted, then follow `/hp database progress`. Requires `coreprotect.database`. |
| `/hp migrate` | Stream legacy CoreProtect MySQL data into PostgreSQL/TimescaleDB: `/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]` (`status` / `stop` / `reset` supported). |

## Metrics (bStats)

HyperProtect uses [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) to collect anonymous usage statistics (database backend, Paper/Folia platform, CraftEngine integration, and language). You can opt out anytime in `plugins/bStats/config.yml`.

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

## Building

Requires **JDK 25** to compile against `paper-api:26.4.1.build.81-alpha` (`--release 21` outputs **Java 21** bytecode, compatible with Java 21+ / 25 servers):

```bash
mvn test     # Run unit tests
mvn package  # Build shaded JAR at target/HyperProtect-<version>.jar
```

## Community

Join the **HyperProtect QQ Group** for support, database tuning tips, and feedback:

[![QQ Group](https://img.shields.io/badge/QQ%20Group-1064723125-12B7F5?style=for-the-badge&logo=tencentqq&logoColor=white)](https://qm.qq.com/q/3XXJQfqu2Q)

## License

HyperProtect is licensed under **The Artistic License 2.0**. See [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE) for full terms.
