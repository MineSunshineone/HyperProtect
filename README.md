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

> Independent community fork of [CoreProtect](https://github.com/PlayPro/CoreProtect) under **The Artistic License 2.0** ([LICENSE](https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE)); not affiliated with PlayPro.

## HyperProtect vs. CoreProtect

| Comparison | CO Community | CO Patreon | HyperProtect |
| :--- | :---: | :---: | :---: |
| **Single-query speed**¹ | — | — | **12.1× median speedup** |
| **Total disk usage**¹ | — | — | **88% less** (168 GiB) |
| **Background auto-purge** | ❌ | ✅ | ✅ **Free** |
| Lookup, rollback & restore | ✅ | ✅ | ✅ |
| Manual purge (`/co purge`) | ✅ | ✅ | ✅ |
| MySQL storage | ✅ | ✅ | ✅ |
| PostgreSQL / TimescaleDB storage | ❌ | ❌ | ✅ |
| Player block & container logs | On by default | On by default | On by default |
| Piston, hopper transfer & fluid flow logs | On by default | On by default | **Off by default** |
| Chat, command & session logs | On by default | On by default | **Off by default** |
| Minimum automatic retention | — | 30 days | **24 hours** |
| Auto-purge schedule | — | Daily at `HH:mm` | About every 6 h or daily at `HH:mm` |
| Auto-purge filters | — | Age | Age, log type & world |
| MySQL auto-purge | ❌ | ✅ | ✅ |
| PG / TimescaleDB auto-purge | ❌ | ❌ | ✅ |

¹ [Same-host benchmarks](#query-latency-and-disk-usage) used legacy CoreProtect + MySQL 8 (64 GB cache) as the baseline, not separate runs for each edition. HyperProtect + TimescaleDB used **168 GiB instead of 1,402 GiB**, including two days of hot data.

[Auto-purge](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md#automatic-data-retention) is off by default (`auto-purge: false`).

<sub>CoreProtect sources: [CE 25.0 defaults](https://github.com/PlayPro/CoreProtect/blob/v25.0/src/main/java/net/coreprotect/config/Config.java#L114-L176) · [Commands](https://docs.coreprotect.net/commands/) · [Auto-purge](https://docs.coreprotect.net/auto-purge/) · [Storage](https://docs.coreprotect.net/config/)</sub>

## Highlights

- **Drop-in CoreProtect compatibility**: Declares `provides: [CoreProtect]` and exposes `net.coreprotect.CoreProtectAPI` so dependent plugins work unchanged.
- **[Free Automatic Data Retention](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md#automatic-data-retention)**: Keep the last 90 days with `auto-purge: 90d`. Eligible PostgreSQL partitions and TimescaleDB chunks can be removed while logging continues.
- **Find transfers by quantity**: `/hp l a:container count:64 t:7d` finds container transactions of exactly 64 items in the past week.
- **Diagnostics during database slowdowns**: `/co status` still shows the write queue, connection pools, and heap. Use `/co status detail` for database size and TimescaleDB compression statistics.
- **Memory controls**: By default, `memory.profile: auto` sizes queue, cache, and rollback budgets to your server heap. Write backlogs can spill to disk. Use `memory.profile: low` on smaller servers.
- **Paper & Folia 1.21–26.4.1 native**: Region-safe async lookups, keyset pagination with direct page jumps, and cooperative 6 ms Folia region-scheduled rollbacks.
- **CraftEngine & WorldEdit**: Soft-depend integration for CraftEngine custom blocks, furniture, items, and localized names, plus WorldEdit and FAWE logging.
- **Fewer machine logs**: HyperProtect can group up to 9,999 identical bulk items from repeated machine transfers into one record. Player deposits and withdrawals stay separate.
- **Resumable import & localization**: `/hp migrate` streams legacy CoreProtect MySQL databases into PostgreSQL/TimescaleDB with checkpoint resume. Ships with `en`, `zh-cn`, and `zh-tw` locales, clickable pagination, and Modrinth update checks.

## Query latency and disk usage

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-en.svg" alt="12.1× median single-query speedup, with 8 of 28 workloads shown" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-en.svg" alt="Total disk usage fell 88.0%, from 1,402 GiB to 168 GiB with two hot days" width="100%" />
</p>

**Shared test environment:** same host, 5.5 billion rows over 335 days. CoreProtect ran on **MySQL 8 with a 64 GB cache**, HyperProtect on **PostgreSQL 17 + TimescaleDB 2.32**. Rollback previews exclude world edits. The disk chart sets each MySQL value to 100%; total disk usage includes two hot days.

## Requirements & Quick Start

**Which database?** Choose **TimescaleDB** for long histories on limited disk, **native PostgreSQL** if extensions are unavailable, or keep an existing **MySQL / MariaDB** setup. [Compare storage engines](https://github.com/MineSunshineone/HyperProtect/blob/main/docs/config.md#storage-engine-internals).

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
