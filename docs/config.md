# Configuration

**English** | [简体中文](config_CN.md)

HyperProtect reads its global settings from `plugins/HyperProtect/config.yml`.

## Database Storage

HyperProtect supports `timescaledb` (the bundled default for new installations), `postgresql`, and `mysql`. In `timescaledb` mode, HyperProtect automatically attempts to enable `timescaledb` and `pg_trgm` on startup; if `timescaledb` is unavailable or native PG17 partitioned tables already exist (including from an earlier fallback before installing the extension), it gracefully falls back to native PostgreSQL 17 partitioning and displays localized reminders on startup and in `/hp status`. There is no embedded database. See the repository README and bundled `config.yml` for connection options and PG17-to-TimescaleDB migration scripts.

Start with an empty database/schema. HyperProtect creates its current tables using the configured prefix (`hp_` by default) and 32-bit audit type IDs. Changing the backend, database, schema or prefix selects a different dataset; it does not migrate history.

**Upgrading on TimescaleDB 2.17.1+:** Replace the JAR and restart. Before opening the pools, HyperProtect checks the active event tables for missing `chunk_column_stats` rows and re-registers only the affected columns in a transaction, without touching event data or recompressing chunks. Existing chunks fall back to wider bounds afterwards (queries remain accurate, just less selective). If the check or repair fails, the plugin turns off chunk skipping on its own sessions and retries next startup—check the log for permission or lock issues. Any external writer creating chunks in these tables must also enable `timescaledb.enable_chunk_skipping`.

Existing MySQL databases are checked in the background for the entity lookup index on `entity_spawn(block_rowid, removed)`. To create a missing index, set `mysql-index-maintenance: true` during a maintenance window and run `/hp reload` or restart. The worker requests online DDL only (4-second lock wait, 60-second JDBC query timeout); if unsuccessful, retry later or use the SQL from the warning. Disable the option afterwards. New tables already include the index.

`timescaledb-index-maintenance` defaults to `false`. Enable it only during a maintenance window when audit writes can briefly wait, then run `/hp reload`. The task checks only the active database, schema and table prefix. If an upgrade fails, retry in a later maintenance window. Turn the option off and reload when finished. It does not change retention and has no effect on native PostgreSQL or MySQL.

## Optional: merge old compressed block chunks

**Disabled by default.** On TimescaleDB 2.26 or later, HyperProtect can merge small historical chunks of the active `<prefix>block` table. This can reduce query planning time when inspecting a single coordinate across the full history. Merging changes how rows are partitioned on disk: it does not delete or aggregate events, resize new chunks, change the compression window, enable index maintenance, or affect other tables.

```yaml
# Set to true to enable, then run /hp reload or restart.
timescaledb-cold-merge: false
# The newest chunk in the group must have ended at least this many days ago.
timescaledb-cold-merge-after-days: 30
# The merged chunk must cover exactly this many days (2–28).
timescaledb-cold-merge-span-days: 7
# Maintenance hour in UTC (0–23). For 04:00 in Beijing, use 20.
timescaledb-cold-merge-hour-utc: 4
# Maximum recorded compressed size of the whole input group, in MiB.
# This is not a limit on WAL or temporary disk usage.
timescaledb-cold-merge-max-mib: 4096
```

- **Schedule:** The plugin checks the window once a minute and schedules at most one attempt per UTC date while it stays running. Each attempt merges at most one group, starting with the oldest eligible group. Missed windows are not replayed. Restarting during the same window can trigger another attempt. No database job is installed. Disabling the option stops future scheduling; it does not split chunks that have already been merged.
- **Eligible chunks:** A group must contain 2–64 adjacent compressed chunks that exactly fill one target interval aligned to the Unix epoch. Hot chunks, gaps, groups that cross interval boundaries, and groups over the size limit are skipped. If `auto-purge` is enabled, the plugin leaves one target interval of margin inside the retention boundary. For example, with 30-day retention and a minimum merge age of 30 days, no group qualifies.
- **Limits and logging:** The minimum age is 1–3650 days and must be at least the target span. The size limit is 1–65536 MiB. Invalid settings log a warning and disable merging. Look for `TimescaleDB cold merge` in the log to see which table and time range were merged or why the task skipped a group.
- **Before enabling:** Take a backup and test both inspection queries and purges on a copy. Merging rewrites cold chunks and can block queries that need them. A purge that cuts through a larger chunk can also cost more. The task skips a candidate immediately if it cannot lock it; other lock waits are limited to 2 seconds, and each SQL statement to 60 seconds. A failed group is rolled back. Choose an off-peak hour, leave room for disk and WAL growth, and avoid repeated restarts to clear a backlog.

## Automatic windows

Leave these settings on `auto` unless you need a fixed interval. The compression window and the machine event coalescing window serve different purposes.

| Setting | How `auto` works | Fixed override |
| --- | --- | --- |
| `timescaledb-hot-window` | For large event tables, the plugin estimates the last 24 hours of writes from hot chunks. It chooses the longest window of 7, 3 or 1 day whose estimated data fits in half of PostgreSQL's `shared_buffers`; otherwise it uses 12 hours. Without data it starts at 12 hours. Small event tables use 7 days. | `3d` makes chunks on all event tables eligible for compression 3 days after they end. Range: 1 hour to 365 days. |
| `farm-control.container-coalescing.window-seconds` | Applies only to ordinary machine-container event batches. The window starts at 30 seconds. Every 10 seconds, the plugin uses the machine event rate to choose 10, 30 or 60 seconds. With many active batches or high JVM heap usage, it favors 5–10 seconds instead. | `30`, `30s` or `2m`. Range: 1 second to 1 day. |

**Compression is not deletion.** Closed chunks are compressed by a background job once they age past the hot window: every `1 hour` for windows ≤ 24h, every `6 hours` for ≤ 3d, and daily for longer windows. Only policies created by the plugin whose interval hasn't been edited manually are rescheduled; pre-upgrade policies keep their existing interval and only update the compression age. Settings apply on startup, and `auto` re-checks roughly every 6 hours without scanning rows or decompressing cold chunks. Restart or run `/hp reload` after changes. Native PostgreSQL and MySQL ignore this setting.

**Coalescing does not delay every write.** Player events do not enter machine batches. A machine batch can flush early when it reaches its count limit or is inspected. In `COALESCE` mode, high-frequency bulk item events can be grouped for up to `rules.machine-container.sample-interval-seconds` (default: 300 seconds); in automatic mode this is also capped at 10 times the current ordinary window. `/hp farmtop` shows the current ordinary window. Existing numeric settings remain fixed windows. An invalid duration logs a warning and falls back to `auto`.

## Debug Timing

Set `debug-timing: true` in `config.yml` (default `false`) and run `/hp reload` to append the elapsed time (`ms`) after lookups, pagination, inspector clicks, rollbacks/restores, purges, teleports, reloads, and status checks. Messages follow the configured `language`.

## 定时清理（`scheduled-cleanup`，默认关闭）

与按总保留期无差别清空历史的 `auto-purge` 互补，`scheduled-cleanup` 支持按规则仅清理过期噪声记录（例如每天凌晨 04:00 清理满 7 天的 `#` 开头非真人方块记录，永久保留真人玩家记录）：

- 支持多条规则：按表（`tables`）、保留期（`retain`）、来源模式（`non-player` / `only` / `all`）、排除名单（`exclude-actors`，如 `#tnt`）及限定世界（`worlds`）。
- 支持批大小、批间隔、单次最大时长限流，默认跳过 TimescaleDB 已压冷块（`skip-compressed-chunks: true`）；按来源/世界清理时，建议把 `timescaledb-hot-window` 设得略大于 `retain`（如 7 天清理配 `8d` 热窗）。
- 管理命令：`/hp cleanup status | dryrun [规则] | run [规则] | stop`（权限 `coreprotect.cleanup`，兼容 `coreprotect.purge`）。

## Per-World Configuration

If you'd like to modify the logging settings for a specific world, simply do the following:

1. Copy the config.yml file to the name of the world (e.g. world_nether.yml)
2. In the new file, modify the logging settings as desired.
3. Either restart your server, or type "/co reload" in-game.

Secondary configuration files override the value specified in config.yml. If you leave an option out of a secondary configuration file, then the option specified in config.yml will be used.

#### Examples
* If you'd like to disable all logging for the End, copy the `config.yml` file to `world_the_end.yml` (matching the folder name for the world). Then, simply disable all logging options within the new file.
* If you just want to disable entity death logging in the Nether, but keep all other logging options the same, simply create a file named `world_nether.yml` containing the text "rollback-entities: false".

## Disabling Logging

To disable logging for specific users, blocks or commands, simply do the following:

1. In the HyperProtect plugin directory, create a file named `blacklist.txt`.
2. Enter the names of the users, commands, blocks, or entities you'd like to disable logging for (each entry on a new line).
3. Either restart your server, or type "/co reload" in-game.

The blacklist supports disabling logs for:

- Users, which includes Players and non-player users, such as "#creeper"
- Commands, such as `/help`
- Blocks, such as minecraft:stone. Only `block` actions are affected.
- Entities, such as minecraft:creeper, which will disable logging the death for that entity. *Note: renamed entities will be logged even if blacklisted.*
- Filters can also be specified for a particular user, by using the `@` symbol after the specific item, block, or entity namespaced ID. The format is `id@user`. This will filter all `block`, `kill`, `item` and `container` actions involving that particular block, item or mob, only when caused by the specified player or non-player user. 
- Items and container actions are only affected by filtered blacklist entries, not by generic item or block IDs.

*Please note that you must include the namespace (e.g. minecraft:) for blocks, entities and items.*

An example blacklist.txt file would look like this:

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```


*Please note that to disable logging for blocks, CoreProtect v23+ is required.*
*To disable logging for entities or to use filtering, CoreProtect v24+ is required.*
