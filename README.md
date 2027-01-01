<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/banner.jpg" alt="HyperProtect — fast, modern, lightweight" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml"><img src="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml/badge.svg" alt="CI" /></a>
  <a href="https://www.codefactor.io/repository/github/minesunshineone/hyperprotect"><img src="https://www.codefactor.io/repository/github/minesunshineone/hyperprotect/badge" alt="CodeFactor" /></a>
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

**HyperProtect** is a drop-in [CoreProtect](https://github.com/PlayPro/CoreProtect) fork for **Paper, Purpur, and Folia 1.21–26.4.1**. It keeps all `/co` and `/hp` commands, `coreprotect.*` / `hyperprotect.*` permissions, and `CoreProtectAPI`, while replacing SQLite with **PostgreSQL / TimescaleDB** or **MySQL / MariaDB** and adding zero-NMS **CraftEngine** support.

> Independent community fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** ([LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE)); not affiliated with PlayPro. High-noise loggers default to off in `config.yml` and can be re-enabled anytime.

## Highlights

- **Drop-in CoreProtect compatibility**: Declares `provides: [CoreProtect]` and exposes `net.coreprotect.CoreProtectAPI` so dependent plugins work unchanged.
- **[Free Automatic Data Retention](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md#automatic-data-retention)**: Purge expired history online on MySQL, MariaDB, PostgreSQL, and TimescaleDB. Choose a daily time and limit cleanup to selected logs in one world. No subscription required.
- **Time-partitioned PostgreSQL & TimescaleDB**: Uses 24h/3d/7d partitions or hypertables, 128×128 spatial grids, Hypercore columnar compression, append-only event tables (`hp_rollback_state`), and online cutoff purges.
- **Low-footprint write pipeline**: Bounded MPSC queue with asynchronous disk spill, heap-aware memory budgets (`memory.profile: auto`), binary `COPY` / `UNNEST` batching, LZ4 codecs, and SHA-256 NBT/skull deduplication.
- **Paper & Folia 1.21–26.4.1 native**: Region-safe async lookups, keyset pagination with direct page jumps, and cooperative 6 ms Folia region-scheduled rollbacks.
- **CraftEngine & WorldEdit**: Soft-depend integration for CraftEngine custom blocks, furniture, items, and localized names, plus WorldEdit and FAWE logging.
- **Quieter defaults & `x9999` coalescing**: Natural lava/water flow and environmental empty-vehicle farm spam are off by default (player buckets, explosions, named/occupied vehicles, and non-empty container vehicles stay logged); bulk machine-container transfers coalesce up to `x9999`.
- **Resumable import & localization**: `/hp migrate` streams legacy CoreProtect MySQL databases into PostgreSQL/TimescaleDB with checkpoint resume. Ships with `en`, `zh-cn`, and `zh-tw` locales, clickable pagination, and Modrinth update checks.

## Storage Backends & Benchmarks

| Aspect | MySQL / MariaDB | Native PostgreSQL 17–19 | PostgreSQL 17/18 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **Table Layout** | Single table | Declarative time partitions (24h / 3d / 7d) | Automatic time hypertables (24h / 3d / 7d) |
| **Cold Compression** | Row-based InnoDB | Row-based + LZ4 payload codecs | **Hypercore columnar** + Bloom/MinMax sparse indexes |
| **Spatial & Time Pruning** | `(wid, x, z, time)` B-tree | 128×128 `grid_x`/`grid_z` + partition pruning | 128×128 `segmentby` + Chunk Skipping |
| **Write Pipeline** | Batched `INSERT` | Binary `COPY` / `UNNEST` + Hi-Lo IDs | Binary `COPY` / `UNNEST` + Hi-Lo IDs |
| **Rollback Flags** | In-place `UPDATE` | Append-only + `hp_rollback_state` | Append-only + `hp_rollback_state` (no chunk rewrites) |
| **NBT & Skulls** | Stored per row | LZ4 + SHA-256 deduplication | LZ4 + SHA-256 deduplication |
| **Automatic Retention** | About every 6 hours or daily | About every 6 hours or daily | About every 6 hours or daily |
| **Online Purge** | Batched `DELETE` (up to 10,000 rows) | Detach/drop eligible partitions | `drop_chunks` for eligible chunks |

Production benchmark on **5.5B rows (335 days of history)** comparing HyperProtect on PostgreSQL + TimescaleDB against legacy MySQL:

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-en.svg" alt="HyperProtect vs Legacy MySQL Latency Benchmark (5.5B Rows, 335 Days)" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-en.svg" alt="HyperProtect vs Legacy MySQL Storage & Compression Benchmark (5.5B Rows, 335 Days)" width="100%" />
</p>

## Requirements & Quick Start

- **Server**: Paper, Purpur, or Folia **1.21 – 26.4.1**
- **Java**: **Java 21+** (**Java 25+** for Minecraft 26.x)
- **Database** (default: `timescaledb`):
  - **Recommended**: **PostgreSQL 18.7+** (`17.12+` supported) + **TimescaleDB `2.32.3+`** (`2.17–2.32+` supported; `>= 2.23` required on PG 18) + `pg_trgm`
  - **Also supported**: Native **PostgreSQL 18.7+ / 17 / 19** (`20` unverified); **MySQL 8.0 / 8.4 LTS / 9.7 LTS / 26.10**; **MariaDB 11.4 / 11.8 LTS**

For the TimescaleDB backend only, install TimescaleDB on your PostgreSQL host and restart PostgreSQL before first startup:

- [Install on Windows](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Install on Linux](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

1. Download the JAR from [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases) (or Modrinth/Hangar) into `plugins/`.
2. Start once to generate `plugins/HyperProtect/config.yml`, then set your connection details (see [config.yml](https://github.com/MineSunshineone/HyperProtect/blob/main/src/main/resources/config.yml) and [docs/config.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md)):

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

3. **Automatic extension setup**: On startup, HyperProtect runs `CREATE EXTENSION IF NOT EXISTS` for `timescaledb` (when tables are not already natively partitioned) and `pg_trgm`. If `timescaledb` is unavailable, lacks privileges, or native partitioned tables already exist, it falls back to native PostgreSQL partitioning and logs a reminder in `/hp status`. For non-superuser roles, run once as an admin before first startup:

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
```

   To use plain PostgreSQL without warnings, set `database-type: postgresql`.
4. **Migration**: Native PostgreSQL installs can stay native. To switch native PostgreSQL to TimescaleDB, use the [offline migration guide](scripts/README.md). [MySQL imports](docs/commands.md#hp-migrate) use a staging prefix. The default `clean` filter skips chat, commands, sessions, and some machine/natural events. Use `/hp migrate start filter:none` for all supported history. Verify the import and stop the server before switching `table-prefix`.

## Upgrading

> **MySQL / MariaDB:** Check `auto-purge` before restarting. Previously ignored retention durations now take effect. Leave `auto-purge: false` to keep all history.

If your current setup runs well, upgrading is optional. To upgrade: stop cleanly, back up the database and plugin directory, replace the JAR, and restart with the same backend, schema, prefix, and config. No migration or manual SQL is required. Verify with `/hp status`, `/hp database check`, one old lookup, and one new event.

## Integrations

| Plugin | Supported Versions | Notes |
| :--- | :--- | :--- |
| **CraftEngine** | `26.5 – 26.12.3` | Custom blocks, furniture, items, virtual containers and localized names. Built against the `26.12.2` API; checked with the unified `26.12.3` JAR. Legacy `0.0.x` integration stays disabled. |
| **WorldEdit** | `7.3+` | Edit sessions and block entities (min API check `7.1+`) |
| **FastAsyncWorldEdit (FAWE)** | `2.11+` | Async batch logging (2.x line; built against `2.15.0`) |

## Commands

All commands accept `/hp`, `/hyperprotect`, `/co`, `/core`, or `/coreprotect`. See [docs/commands.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/commands.md) and [docs/permissions.md](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/permissions.md) for the full reference.

| Command | Description |
| :--- | :--- |
| `/hp inspect` (`/hp i`) | Toggle the block/container inspector (left-click: placed; right-click: adjacent broken or container/interaction). |
| `/hp lookup <params>` (`/hp l`) | Query blocks, containers, items, kills, signs, chat, commands, sessions, and interactions (e.g. `t:7d a:container b:oak_stairs u:#tnt`). |
| `/hp rollback <params>` (`/hp rb`) | Roll back changes (supports `#preview`, `/hp apply`, `/hp cancel`, `/hp undo`). |
| `/hp restore <params>` (`/hp rs`) | Restore previously rolled-back changes. |
| `/hp status` | Show versions, database health, queue, pools, CPU, heap, and integrations, even when database queries stall. |
| `/hp status detail` (`/hp status 2`) | Show database age, total size, estimated HP memory, and TimescaleDB compression status ([details](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md#status-and-update-checks)). |
| `/hp purge t:<time>` | Purge by age online on all backends. Manual world, radius, material, and kill filters pause writes. |
| `/hp database check` | Read-only database audit (`coreprotect.database`). Preview repairs with `/hp database optimize` and track with `/hp database progress`. |
| `/hp migrate` | Stream legacy CoreProtect MySQL data into PG/TimescaleDB: `/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]` (`status` / `stop` / `reset`). |

## Metrics (bStats)

HyperProtect sends anonymous usage stats (backend, Paper/Folia platform, CraftEngine integration, language) via [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912). Opt out anytime in `plugins/bStats/config.yml`.

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

## Building

Requires **JDK 25** to compile against `paper-api:26.4.1.build.94-beta` (`--release 21` produces Java 21 bytecode):

```bash
mvn test     # Run unit tests
mvn package  # Build target/HyperProtect-<version>.jar
```

## Community & License

- **QQ Group**: [![QQ Group](https://img.shields.io/badge/QQ%20Group-1064723125-12B7F5?style=flat&logo=tencentqq&logoColor=white)](https://qm.qq.com/q/3XXJQfqu2Q)
- **License**: **The Artistic License 2.0** — see [LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE).
