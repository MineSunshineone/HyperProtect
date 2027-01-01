# Commands

All commands accept `/hp`, `/hyperprotect`, `/co`, `/core`, or `/coreprotect`. Examples below use `/hp`.

## Overview

| Command | Aliases | Description |
| :--- | :--- | :--- |
| `/hp help` | — | List commands in-game |
| [`/hp inspect`](#hp-inspect) | `i`, `inspector` | Toggle the block/container inspector |
| [`/hp lookup`](#hp-lookup) | `l` | Query recorded history |
| `/hp page <page>[:<lines>]` | `pg` | Navigate existing results; does not start a new lookup |
| [`/hp rollback`](#hp-rollback--hp-restore) | `rb`, `ro` | Revert recorded changes |
| [`/hp restore`](#hp-rollback--hp-restore) | `rs`, `re` | Reapply rolled-back changes |
| `/hp apply` / `cancel` / `undo` | — | Confirm/cancel a `#preview` or reverse your last rollback/restore |
| `/hp near` | — | Lookup within a 5-block radius |
| `/hp teleport` | `tp` | Teleport to a lookup coordinate |
| [`/hp purge`](#hp-purge) | — | Delete old history |
| `/hp reload` | — | Reload `config.yml` and world configs |
| [`/hp status`](#hp-status) | `stats`, `version` | Show plugin, database, and runtime status |
| `/hp consumer` | — | Console command to pause or resume the write queue |
| [`/hp database`](#hp-database) | — | Read-only database audit and optional index/repack maintenance |
| [`/hp migrate`](#hp-migrate) | — | Stream legacy CoreProtect MySQL data into PostgreSQL/TimescaleDB |

---

## Command Details

### `/hp inspect`

Toggle the inspector (`/hp i`). Left-click checks placed blocks; right-click checks adjacent breaks, containers, or interactions. While active, the action bar reminds you every 2 seconds (set `inspector-action-bar: false` in `config.yml` to hide).

### `/hp lookup`

```text
/hp lookup u:<user> t:<time> r:<radius> a:<action> i:<include> e:<exclude> f:<filter> count:<range> #<hashtag>
```

Nearly all parameters are optional; lookups search globally unless `r:` is set.

- **Pagination**: `/hp l <page>` switches pages; `/hp l <page>:<lines>` sets rows per page (e.g. `/hp l 1:10`).
- **Per-row quantities (lookup only)**: `count:1-32` (short form `c:1-32`; `c:10,64,20` still means coordinates) filters inclusive row amounts before pagination, counting, or aggregation (`count:8` matches exactly 8; block breaks/places count as 1). `#count` still selects count output mode.

### `/hp rollback` & `/hp restore`

For ordinary in-game block rollbacks and restores, omitting `r:` uses `default-radius` (10 blocks by default). Set `r:10` for an explicit limit or `r:#global` for all worlds. The console has no default radius. A numeric radius requires a center; without one the command is rejected. Lookup-only filters such as `count:` do not apply.

- **Inventory**: `a:inventory` requires named, online players. Without `r:` it can affect transactions **across all worlds**, regardless of `default-radius`. Check the matching history with `/hp lookup` first.
- **Preview**: Use `#preview` in-game, then `/hp apply` or `/hp cancel`. Container, inventory, and sign transactions do not support rollback/restore previews. `/hp undo` reverses the last rollback or restore.

### `/hp purge`

Deletes historical records (never world blocks or live entities). **Back up your database first.**

```text
/hp purge t:<time> [r:<world|radius>] [i:<include>] [e:<exclude>] [a:kill] [#preview] [#optimize]
```

- **Minimum age**: `≥30d` in-game; `≥24h` from console. Example: `/hp purge t:30d` keeps the last 30 days.
- **Online cleanup**: A cutoff alone runs online on all backends. Manual filters and two-sided time ranges pause audit writes. For scheduled online cleanup by log category and world, see [Automatic Data Retention](config.md#automatic-data-retention).
- **World filter**: `r:#world_nether` limits deletion to that world.
- **Radius filter (in-game only)**: `r:50` or `r:50x10` (horizontal × vertical, capped by `max-radius`). Must be combined with `i:` or `a:kill`; applies to your current world only (cannot combine with `r:#world`).
- **Blocks & entity kills**:
  - `/hp purge t:30d i:stone,dirt` removes matching block history.
  - `/hp purge t:30d a:kill` removes all entity kills and their saved rollback data.
  - `/hp purge t:30d i:zombie,skeleton` removes matching kills (blocks and entities can mix in `i:`, but `a:kill` cannot mix with blocks).
  - `/hp purge t:30d a:kill e:villager,wolf` removes kills except those types. `e:` accepts entity types only, requires `a:kill` or an entity `i:`, takes precedence over `i:`, and aborts on unknown IDs.
- **Preview**: For block or kill filters, add `#preview` (e.g. `/hp purge t:30d a:kill i:zombie r:#world #preview`) for a read-only estimate (`1000+` is a lower bound; auxiliary records excluded; never runs `#optimize`).
- **Database optimization (`#optimize`)**: Allowed on unfiltered time purges only (rejected with world or target filters).
  - **PostgreSQL / TimescaleDB**: Sweeps orphaned entity records, collects unused deduplication dictionary entries (briefly pausing writes), and runs `VACUUM ANALYZE` on mutable tables (plus optional native PG 19+ `REPACK` when `postgres-repack-max-mib` is configured).
  - **MySQL / MariaDB**: Sweeps orphaned entity records (requires `CREATE TEMPORARY TABLES`) and runs `OPTIMIZE LOCAL TABLE` (can be slow and is usually unnecessary).

### `/hp status`

- `/hp status`: Installed/latest versions, initial DB version, engine, queue, pools, CPU, heap, memory budgets, and integrations.
- Local status stays available when lookups stall. If storage statistics are unavailable, retry after the background refresh or once the database recovers.
- `/hp status detail` (or `/hp status 2`): Database age, total size, estimated HP memory, and TimescaleDB compression status (see [docs/config.md](config.md#status-and-update-checks)).

### `/hp database`

Requires `coreprotect.database` (OP by default). See [docs/config.md](config.md#database-inspection--maintenance-coreprotectdatabase-op-by-default) for full behavior.

- `/hp database check`: Read-only audit of extensions, layout, and index recommendations.
- `/hp database optimize` (`trim`, `repack`): Preview maintenance repairs, then confirm within 2 minutes via `/hp database optimize confirm <code>`.
- `/hp database progress`: Inspect the active or most recent manual run.

### `/hp migrate`

With `coreprotect.migrate`, import legacy CoreProtect MySQL history into a separate PostgreSQL / TimescaleDB **staging prefix**. Configure the MySQL source and use a PostgreSQL-based target. `prefix:` names the **source** tables (default `co_`).

- **Default `filter:clean`** skips chat, commands, sessions, and selected events from sources such as `#hopper` and `#water`. For all supported history, use `/hp migrate start prefix:co_ filter:none` without a time limit. Resume with the same source, time window, and filter.
- **Cutover**: The import does not update or merge into the live tables. Verify the staging prefix printed in the console, account for any writes since the import began, then stop the server, change `table-prefix` to the verified prefix, and restart. Check old and new records before retiring the original data.

| Command | Purpose |
| :--- | :--- |
| `/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]` | Start or resume migration |
| `/hp migrate status` | Show live progress and table watermark |
| `/hp migrate stop` | Pause cleanly at the current checkpoint |
| `/hp migrate reset` | Clear saved migration checkpoints |

---

## Parameters

| Parameter | Syntax & Examples | Notes |
| :--- | :--- | :--- |
| `u:<user>` | `u:Notch`, `u:Notch,Intelli`, `u:#fire,#tnt,#creeper,#explosion` | Single or comma-separated players / non-player actors. |
| `t:<time>` | `t:2w,5d,7h,2m,10s`, `t:5d2h`, `t:1h-2h`, `t:2.50h` | Combines weeks, days, hours, minutes, seconds; supports ranges and decimals. |
| `r:<radius>` | `r:10`, `r:#world_the_end`, `r:#global`, `r:#worldedit` (`r:#we`) | Numeric block radius around you, a specific world, all worlds, or a WorldEdit selection. |
| `a:<action>` | `a:+block`, `a:container`, `a:kill` | Lookups can combine compatible actions, e.g. `a:block,kill`. Use one action for rollback/restore. |
| `i:<include>` | `i:stone`, `i:stone,oak_wood,bedrock` | Include specific blocks, items, or entities. |
| `e:<exclude>` | `e:tnt`, `e:villager` | Exclude specific blocks, items, entities, or users. |
| `f:<filter>` | `a:command f:/ban,-/banlist`, `a:chat f:-hello`, `a:sign f:Shop` | Comma-separated prefixes for `a:chat`, `a:command`, `a:sign` (≥3 chars excluding `-`; exclusions can stand alone; spaces allowed; `*`, `%`, `_`, `~` are literal). |
| `#<hashtag>` | `#preview`, `#count`, `#summary`, `#verbose`, `#silent` | Output or execution modifier (see table below). |

### Actions (`a:`)

| Action | Matches |
| :--- | :--- |
| `block` / `+block` / `-block` | Blocks placed & broken / placed / broken, including placements and removals of boats, minecarts, and cushions |
| `container` / `+container` / `-container` | Container item changes / added / removed |
| `inventory` / `+inventory` / `-inventory` | Player inventory changes / added / removed |
| `item` / `+item` / `-item` | World item drops, pickups, throws, ender transfers / picked up or withdrawn / dropped, thrown, or deposited |
| `click` | Player interactions |
| `kill` / `spawn` | Entity kills / spawns, excluding the placed entities covered by `block` |
| `chat` / `command` / `sign` | Chat messages / commands / sign text |
| `session` / `+session` / `-session` | Logins & logouts / logins / logouts |
| `username` | Username changes |

### Hashtags (`#`)

| Hashtag | Effect |
| :--- | :--- |
| `#preview` | Preview a rollback, restore, or purge without applying it |
| `#count` | Return matching row count for a lookup |
| `#summary` | Return row count and per-user material totals |
| `#verbose` | Show detailed rollback/restore progress |
| `#silent` | Show minimal rollback/restore output |

---

## Examples

### Rollbacks

- `/hp rb Notch t:1h r:10` — Roll back Notch's actions from the last hour within 10 blocks.
- `/hp rb u:Notch,Intelli t:1h #preview` — Preview rolling back both users.
- `/hp rb u:Notch t:1h i:stone a:-block` — Restore only stone broken by Notch.
- `/hp rb u:Notch t:1h r:#global e:stone,dirt` — Global rollback excluding stone and dirt.
- `/hp rb u:Notch t:1h r:#nether` — Roll back Notch only in the Nether.
- `/hp rb u:Notch t:5m a:inventory r:10` — Roll back inventory changes recorded within 10 blocks for online player Notch.
- `/hp rb t:15m r:#worldedit` — Roll back everything in a WorldEdit selection.

### Lookups (global unless `r:` is specified)

- `/hp l i:diamond_ore t:1h a:-block` — Diamond ore mined in the last hour.
- `/hp l u:Notch t:30m a:chat` — Chat messages sent by Notch in the last 30 minutes.
- `/hp l u:Notch t:3d a:inventory` — Notch's inventory transactions over 3 days.
- `/hp l u:Notch a:session` — Notch's login/logout history.
- `/hp l u:Notch a:username` — Notch's previous usernames.
- `/hp l r:50 t:7d a:block #summary` — Row count and per-user block totals within 50 blocks.
