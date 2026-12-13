# Configuration

**English** | [简体中文](config_CN.md)

HyperProtect reads its global settings from `plugins/HyperProtect/config.yml`.

## Database Storage

HyperProtect supports `timescaledb` (the bundled default for new installations), `postgresql`, and `mysql`. In `timescaledb` mode, HyperProtect automatically attempts to enable `timescaledb` and `pg_trgm` on startup; if `timescaledb` is unavailable or native PG17 partitioned tables already exist (including from an earlier fallback before installing the extension), it gracefully falls back to native PostgreSQL 17 partitioning and displays localized reminders on startup and in `/hp status`. There is no embedded database. See the repository README and bundled `config.yml` for connection options and PG17-to-TimescaleDB migration scripts.

Start with an empty database/schema. HyperProtect creates its current tables using the configured prefix (`hp_` by default) and 32-bit audit type IDs. Changing the backend, database, schema or prefix selects a different dataset; it does not migrate history.

**Upgrading on TimescaleDB 2.17.1+:** Replace the JAR and restart. Before opening the pools, HyperProtect checks the active event tables for missing `chunk_column_stats` rows and re-registers only the affected columns in a transaction, without touching event data or recompressing chunks. Existing chunks fall back to wider bounds afterwards (queries remain accurate, just less selective). If the check or repair fails, the plugin turns off chunk skipping on its own sessions and retries next startup—check the log for permission or lock issues. Any external writer creating chunks in these tables must also enable `timescaledb.enable_chunk_skipping`.

Existing MySQL databases are checked in the background for the entity lookup index on `entity_spawn(block_rowid, removed)`. To create a missing index, set `mysql-index-maintenance: true` during a maintenance window and run `/hp reload` or restart. The worker requests online DDL only (4-second lock wait, 60-second JDBC query timeout); if unsuccessful, retry later or use the SQL from the warning. Disable the option afterwards. New tables already include the index.

`timescaledb-index-maintenance` defaults to `false`. Enable it only during a maintenance window when audit writes can briefly wait, then run `/hp reload`. The task checks only the active database, schema and table prefix. If an upgrade fails, retry in a later maintenance window. Turn the option off and reload when finished. It does not change retention and has no effect on native PostgreSQL or MySQL.

## Status and update checks

`/hp status` and `/co status` show the installed plugin version, latest stable release, earliest plugin version recorded in the database, and the JVM's available logical CPUs and heap. Rendering uses the background check result without waiting on the network. With `check-updates: true`, the updater checks Modrinth and falls back to GitHub Releases. The status page shows the release number even when it matches the installed version. Pending, unavailable, cached and disabled results are labeled separately. Spill, drop, retry and reserve counts appear only when relevant.

## Ingestion and rollback budgets

- `memory.queue` sets the main record capacity, estimated at 512 bytes per event. It is not a hard heap limit. Uncommitted retries keep their slots and run before newer ordinary events. `memory.disk-spill` bounds temporary spill data; set it to `0` to disable spilling. **Spill files are not a write-ahead log and do not support restart or crash recovery.**
- Live objects that cannot be encoded safely share a separate bounded reserve with priority retries. When the main queue and available spill space fill up, noncritical machine events are dropped and counted. If the reserve also fills up, critical submissions fail explicitly. Check pending, spilled and dropped counts in `/hp status` and investigate database and disk health.

`memory.profile` sets the targets for entries left on `auto`. Fractions refer to the JVM maximum heap (`-Xmx`); ranges in parentheses are in MiB. These are on-demand targets, not startup allocations.

| Profile | Write queue | Runtime caches | PG deduplication | Initial rollback or restore window |
| --- | --- | --- | --- | --- |
| `auto` (default) | 0.30% (32–512) | 0.12% (16–256) | 0.10% (8–256) | 1/16 (16–2,048) |
| `low` | 0.08% (16–128) | 0.04% (8–64) | 0.02% (2–16) | 1/32 (8–512) |
| `balanced` | 0.15% (32–256) | 0.08% (16–128) | 0.04% (4–32) | 1/20 (16–1,024) |
| `high` | 0.50% (64–512) | 0.20% (32–512) | 0.20% (16–512) | 1/8 (32–4,096) |

- Queue slots round up to a power of two, capped at 1,048,576. `memory.disk-spill: auto` allows four times the queue byte target (twice for `low`). Runtime caches scale by entry count and deduplication caches by weight; neither measures actual h- With `memory.rollback: auto`, the table specifies an **initial window, not a hard per-operation ceiling**. Main and item queries share the budget. When the window fills, a fresh heap check allows another window if space is available. For example, `auto` on an 8 GiB heap starts at 512 MiB and can grow beyond it without switching to `high`.
- To enforce a ceiling, use a size such as `1G` or a percentage such as `50%`. Values are clamped to 4 MiB through the maximum heap, not one quarter of it. An explicit value equal to the initial window is still a hard ceiling.
- All modes reserve 1/32 of the maximum heap (8–256 MiB) for the server. Headroom is checked at admission, roughly every 4 MiB of estimated charges, on renewal and before dispatching world work. A transient low sample does not permanently reduce subsequent allowances. Insufficient headroom or hitting an explicit ceiling aborts before world changes, never by truncating results. This guard covers read and grouping costs, not the whole JVM.
the limit.
- `/hp status` includes buffered rows in the main watermark; retries and deferred rows are a subset, and the reserve is separate. The memory line shows targets and, when lower, the rollback allowance for a new operation.
- `/hp reload` applies spill limits, caches and future rollback budgets. If the main queue slot count changes, the plugin shows both the live and requested capacities. **Restart the server** to switch capacities without discarding the backlog. No restart is needed if both byte targets round to the same slot count.

## Writes during retention

On PostgreSQL and TimescaleDB, cutoff-only retention (`/hp purge t:30d` or `auto-purge`) does not pause the entire writer. Database locks can still delay individual writes. World, radius, event filters and two-sided time ranges require exclusive maintenance. With `#optimize`, collecting unused deduplication entries also requires write isolation. Do not overlap purges with rollback, restore or reload.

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
