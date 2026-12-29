# 配置指南

[English](config.md) | **简体中文**

全局配置文件位于 `plugins/HyperProtect/config.yml`。

## 数据库存储

HyperProtect 支持 `timescaledb`（新安装的默认值，**新装推荐 PostgreSQL 18.7+ 搭配 TimescaleDB `2.32.3+`**；兼容 PostgreSQL 17/18 与 TimescaleDB `2.17–2.32+`，PostgreSQL 18 最低需 `>= 2.23`）、`postgresql`（PostgreSQL `18.7+ / 17 / 19`，`20` 待验证）和 `mysql`（MySQL `8.0 / 8.4 / 9.x / 26.10` 与 MariaDB `11+`），不提供嵌入式数据库。在 `timescaledb` 模式下，插件启动时会尝试启用 `timescaledb` 和 `pg_trgm`。如果 TimescaleDB 不可用，或目标库已经存在原生分区表（例如之前因扩展不可用而回退建表），插件会使用原生 PostgreSQL 声明式分区，并在启动日志和 `/hp status` 中提示。连接参数见[默认配置](../src/main/resources/config.yml)，从原生 PostgreSQL 迁移到 TimescaleDB 请参阅[迁移指南](../scripts/README_CN.md)。

新安装请使用空数据库或空 schema。插件使用配置的表前缀（默认 `hp_`）建表，审计类型 ID 为 32 位。更换数据库引擎、数据库、schema 或表前缀会切换到另一份数据，不会迁移已有历史。

**TimescaleDB 2.17.1+ 升级：** 替换 JAR 后重启服务器即可。建立连接池前，插件会检查当前 schema 下所有事件表是否有漏掉的 `chunk_column_stats` 记录，并自动在事务里只重注册缺失列（不改数据、不重压块）。修复后旧块的跳过范围会放宽，不影响查询结果；如果检查或修复失败，插件会对自身连接临时关闭 Chunk Skipping 并在下次启动重试，按日志排查权限或锁即可。如有外部脚本直接往这些表写数据建块，也需在写入会话开启 `timescaledb.enable_chunk_skipping`。

后台会检查现有 MySQL 库的 `entity_spawn(block_rowid, removed)` 索引。若缺失，在维护窗口设置 `mysql-index-maintenance: true` 后执行 `/hp reload` 或重启。后台仅请求在线建索引，等锁上限 4 秒，JDBC 语句超时 60 秒；失败可稍后重试，或由管理员执行警告中的 SQL。完成后关闭开关。新建的表已包含此索引。

`timescaledb-index-maintenance` 默认 `false`。仅在允许审计写入短时等待的维护窗口开启，并执行 `/hp reload`。任务只检查当前生效的目标；失败项可在下一个维护窗口重试。结束后关闭并重载。该选项不改变数据保留期限，也不适用于原生 PostgreSQL 或 MySQL。

### 数据库检查与维护（`coreprotect.database`，默认 OP）

1. `/hp database check` 只读检查当前目标。PG 显示扩展、分块与索引建议，失效行是估算值，不是可回收空间。MySQL / MariaDB 检查实体关联索引。运行正常时不用做任何操作。
2. `/hp database optimize` 只预览补建和修复已识别的索引。若确实需要，先备份，再由同一管理员在 2 分钟内提交提示中的 `/hp database optimize confirm <确认码>`。点击只填入命令，不会直接执行。新预览替换上一次预览。目标或计划变化需重新预览。
3. `/hp database progress` 查看本次或最近一次手动操作。每项单独提交；中途繁忙或失败时保留已完成项，低峰重新检查即可。此命令不清理历史、不切换引擎。

`/hp database optimize trim` 单独预览删除 TimescaleDB 中已有 `(time,rowid)` 主键覆盖的标准单列时间索引。若有外部报表、精确计数或同名自建索引，建议保留。压缩表仍受 `timescaledb-index-maintenance`、版本及锁容量限制；开启该设置并重载也会启动原有后台索引维护。`/hp database optimize repack` 是独立的原生 PG 19+ 维护入口，无需执行 `purge`。

### 可选的数据库维护策略

升级保留原配置即可。以下两项默认为 `0`，无需手工添加；无效值也不启用。它们面向不同数据库，不应同时作为通用调优模板开启。

- `timescaledb-block-target-mib: 0`：可设 `64..65536`，单位 MiB，是含索引的**目标**，不是硬上限。要求 `timescaledb-hot-window: auto`。每 6 小时后台检查一次最近 24 小时内结束的最新 `block` 块，只有未压缩、已有可读统计、宽度与当前设置一致时才评估。24 小时块大于目标的 125% 且按世界和网格估算每段至少 2000 行，才将未来块切成 12 小时。12 小时块小于目标的 37.5% 或每段低于 500 行时恢复 24 小时。开启意味着允许管理现有 12/24 小时设置；不接管其他间隔。仅影响未来建块，过渡块可能较短。不改保留期、分组和旧数据。设回 `0` 会停止调整，不会自动还原最后一次间隔。
- `postgres-repack-max-mib: 0`：仅原生 PG 19+。可设 `32..4096`，限制单表含索引的输入大小，不限制临时文件、WAL 和磁盘峰值。可单独通过 `/hp database optimize repack` 预览，也可在手动清理带 `#optimize` 且常规 VACUUM 完成后，依次评估 `rollback_state`、`entity_spawn`，每次最多对一张至少 32 MiB、估算空闲比例 ≥45%、没有其他会话占用的表执行 `REPACK (CONCURRENTLY, ANALYZE)`。需数据库管理员预装 `pgstattuple`、授予统计函数执行及目标表 `MAINTAIN` 权限；插件不自动安装或提权。缺权限、锁竞争、事务内、超过上限均不强制重写。最终切换仍需短时排他锁；请先备份，确认有可用的复制槽、充足磁盘和 WAL 空间，低峰执行，结束后关闭。不要为了测试该选项在生产服运行清理命令，清理本身会删除数据。
- 后台索引维护遇到连接池饱和、等待连接、队列落盘、待写入达到一批（1000 条）或回滚排队时会让路；TimescaleDB 的重型索引操作还会检查目标表及其块的锁。跳过时不把未完成迁移标为成功。待低峰再执行 `/hp reload`；不是自动循环重试。锁检查是瞬时判断，并非无锁保证。

### 按版本自适应的数据库特性

- **原生 PostgreSQL 17 / 18 / 19**：启动时读取 `server_version_num`，确认服务端支持 LZ4 才指定 `BYTEA COMPRESSION lz4`。空间网格始终显式 `STORED`。PG 18 起按字节列读取 `pg_stat_io`，追加写表只为有存储的分区设置 `vacuum_truncate=false`。PG 18 可调整 `io_workers`，PG 19 改用 `io_min_workers` / `io_max_workers`；并行 autovacuum 仅作建议，`REPACK` 需要显式开启并执行维护。`pg_upgrade` 到 19 后，如非 libc 的字符分类与 `LC_CTYPE` 不同，应在维护窗口重建受影响的 `pg_trgm` 索引。
- **TimescaleDB 2.17 – 2.32+：** 在 TimescaleDB `>= 2.18` 上自动使用标准列存语法（`timescaledb.enable_columnstore` / `add_columnstore_policy` / `convert_to_columnstore`），并在 `2.17.x` 上自动回退旧版压缩语法。按 SemVer 严格门控各项特性：`>= 2.17.1` 启用 `enable_chunk_skipping`，`>= 2.22` 启用 `sparse_index`，`>= 2.23` 支持 PostgreSQL 18（推荐 `>= 2.32.3` 以包含 PG 18 `COPY`、后台作业、分块锁与向量化过滤修复），`>= 2.26` 启用复合 `bloom(c1, c2)` 与可选冷块合并。
- 新超表使用 `(time,rowid)` 主键倒序翻页，不再额外创建默认单列时间索引。已有索引不会被删除；依赖不设上限的纯时间统计时应保留该索引。
- **先升级扩展，再升级 PostgreSQL**：PG 18.7 / 17.12 起，TimescaleDB 调度器修复版本为 2.27.3、2.28.5、2.29.3、2.30.3、2.31.2 或 2.32.1+（各自分支）。未修复时即使能正常读写，后台压缩也可能全部失败。2.32.3 的官方构建不支持 PG 19；已安装但版本不兼容的扩展会中止初始化，不会被当作缺失扩展自动改建原生分区。
- **旧列存数据**：`action` 是 `SMALLINT`。2.27 前不再为它生成 Bloom 索引；旧块如已有该索引，请按上游 #9579 升级说明检查，插件不自动改写。新目录未记录独立压缩时间时，状态页仍显示压缩前后大小，时间显示未知。
- **MySQL 8.0 / 8.4 LTS / 9.7 LTS / 26.10 与 MariaDB 11.4 / 11.8 LTS：** 统一使用可移植的 `CAST(... AS BINARY)`（避免使用 MySQL 已弃用的 `BINARY` 运算符），新建表显式声明 `DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci` 与连接排序规则对齐，并使用新版 `sslMode` 参数替代弃用的 `useSSL`（`enable-ssl: true` 在 MySQL Connector/J 下为 `sslMode=REQUIRED`、在 MariaDB Connector/J 下为 `sslMode=trust`；关闭 `enable-ssl` 时，MySQL Connector/J 始终保持 `sslMode=PREFERRED` 机会性 TLS，设置 `mysql-allow-public-key-retrieval: true` 仅额外开启 `allowPublicKeyRetrieval=true` 作为未加密 MySQL 8.4/9.x `caching_sha2_password` 连接的回退并提示优先启用显式 TLS）。启动时自动识别 MariaDB，将只读连接池超时变量切换为 `max_statement_time`（替代 MySQL 的 `max_execution_time`），并在非 TLS 下显式设置 `sslMode=disable`（同时启用 `allowLocalInfile=false` 与 `permitNoResults=true`）以安全兼容 MariaDB Connector/J 3.x/4.0；推荐使用 MariaDB Connector/J `>= 3.5.0` 以支持 `connectionCollation`。

## 状态与更新检查

`/hp status` 和 `/co status` 显示当前插件版本、最新正式版、数据库最早记录的插件版本，以及 JVM 可用的逻辑 CPU 数和堆内存。状态页只读取后台更新检查结果，不等待网络。`check-updates: true` 时，优先从 Modrinth 获取正式版，失败时回退到 GitHub Releases；即使已经是最新版，也显示查询到的版本号。首次检查尚未完成、暂不可用、使用上次成功的缓存或关闭检查时，会标明对应状态。溢写、丢弃、重试或备用队列使用情况仅在有记录时显示。

## 写入与回滚预算

- `memory.queue` 决定主队列的记录数上限，按每条 512 字节估算，并非进程堆内存硬上限。未提交的重试批次继续占用名额，先于后续普通事件处理。`memory.disk-spill` 限制临时溢写，设为 `0` 可关闭。**临时文件不是预写日志，不能用于崩溃或重启恢复。**
- 无法安全编码的对象和优先重试共用独立的有界备用容量。主队列和可用溢写容量耗尽后，非关键机器事件会被丢弃并计数；备用容量也满时，关键事件会明确报错。用 `/hp status` 查看积压、溢写和丢弃情况，优先检查数据库和磁盘。

`memory.profile` 决定标为 `auto` 的各项预算。表中比例按 JVM 最大堆（`-Xmx`）计算，括号内是下限与上限，单位 MiB。它们是按需使用的目标值，不会在启动时一次性分配。

| 档位 | 写入队列 | 运行缓存 | PG 去重缓存 | 回滚或恢复的初始预算 |
| --- | --- | --- | --- | --- |
| `auto`（默认） | 0.30%（32–512） | 0.12%（16–256） | 0.10%（8–256） | 1/16（16–2,048） |
| `low` | 0.08%（16–128） | 0.04%（8–64） | 0.02%（2–16） | 1/32（8–512） |
| `balanced` | 0.15%（32–256） | 0.08%（16–128） | 0.04%（4–32） | 1/20（16–1,024） |
| `high` | 0.50%（64–512） | 0.20%（32–512） | 0.20%（16–512） | 1/8（32–4,096） |

- `memory.queue` 换算后的记录数向上取整到 2 的幂，最多 1,048,576 条。`memory.disk-spill: auto` 取队列目标字节数的 4 倍（`low` 为 2 倍）。运行缓存按条目数缩放，去重缓存按权重控制，均不等于 JVM 实测占- `memory.rollback: auto` 时，表中数值是**初始预算，不是整次操作的上限**。主查询与物品查询共用预算。用完时会检查实时堆余量，足够就继续分段扩展。例如 8 GiB 堆上 `auto` 从 512 MiB 起步，可以继续处理超过 512 MiB 的回滚，不需要切到 `high`。
- 需要明确限制时，设为固定值（如 `1G`）或百分比（如 `50%`）。范围为 4 MiB 到最大堆，不再限制为最大堆的 1/4。即使手动填写的值恰好等于对应档位的初始预算，它也是不可超出的上限。
- 所有模式都为服务器预留最大堆的 1/32（8–256 MiB）。开始、每计入约 4 MiB、需要扩展时以及派发世界任务前检查堆余量。瞬时的低余量不会永久压低后续额度。达到手动上限或堆余量不足时，在修改世界前终止，不会截断结果。该保护针对取数和分组，不能保证整个 JVM 不会耗尽内存。
算。
- `/hp status` 的主队列水位包含批内记录，重试或延后是批内记录的子集，备用队列单列。内存行显示配置目标；如果当前堆余量不足，会附上新操作可用的回滚预算。
- `/hp reload` 会更新溢写上限、缓存及后续回滚预算。若主队列记录容量发生变化，插件会提示当前容量和目标容量，**重启服务器后**才切换；不会为了重建队列而丢弃积压。仅目标字节数改变但换算后的容量相同，不需要重启。

## 清理期间的写入

PG 和 TimescaleDB 的无筛选截止清理（如 `/hp purge t:30d` 或 `auto-purge`）不暂停整个写入线程，但数据库锁仍可能短暂阻塞相关写入。指定世界、范围、事件过滤或双端时间区间时，清理使用排他模式。`#optimize` 回收共享去重字典时需要隔离写入。避免与回滚、恢复或重载同时执行。

## 可选：把旧的已压缩 `block` 块合成较大的冷块

适用于实际运行在 TimescaleDB 2.26+ 的库，**默认关闭**。它只改变当前 schema、当前前缀 `block` 表的物理分块，不删除或汇总事件，不改变热窗口、近期写入块大小、索引维护开关或其他表。适合有大量历史小块、全历史精确坐标查询规划较慢的服务器。

```yaml
# 要启用时才改 true，/hp reload 或重启
timescaledb-cold-merge: false
# 整组最后一个块也必须已结束至少 30 天
timescaledb-cold-merge-after-days: 30
# 每个目标块覆盖 7 天；可选 2～28 天
timescaledb-cold-merge-span-days: 7
# UTC 小时 0～23；默认 20 对应北京时间凌晨 04:00
timescaledb-cold-merge-hour-utc: 20
# 整组已记录压缩体积上限，不是对 WAL 或临时空间的配额
timescaledb-cold-merge-max-mib: 4096
```

- 每分钟检查窗口，每次最多合并**最老的一组**；同一插件运行期间每个 UTC 日期最多调度一次。停机错过窗口不补跑，同一窗口重启可能再处理一组。不创建数据库定时作业。关闭后不再调度；已提交的周块不会自动拆回。
- 只选以 Unix epoch 对齐、时间边界连续且跨度正好等于目标天数的 2～64 个已压缩块。保留热块、跨边界块、不完整组及超出预算的组。启用 `auto-purge` 时，在保留期边界再留一个目标跨度；例如只保留 30 天且设为 30 天后才合并，就不会做无用重写。
- 年龄范围 1～3650 天且不得短于目标跨度，体积范围 1～65536 MiB；启用时参数无效会告警并禁用。看 `TimescaleDB cold merge` 日志确认合并的表、时间范围或跳过原因。
- 合并会重写冷块并可能阻塞相关查询；较大的块也会增加清理部分过期块的成本。等待候选块锁时直接跳过，其他锁等待上限 2 秒、单条 SQL 上限 60 秒；单组事务失败则回滚。先保留备份，在副本上验证查询和清理，再选低峰时段启用；给磁盘和 WAL 留足空间，不要为追赶历史积压反复重启。

## 自动期限：一般保持 `auto` 即可

| 配置项 | `auto` 做什么 | 手动示例 |
| --- | --- | --- |
| `timescaledb-hot-window` | 大表按最近 24 小时热块的估算写入体积与 PostgreSQL `shared_buffers` 的一半比较，选择能放下的 7 天、3 天，否则 1 天（`auto` 模式保底 24 小时，使 `00:00 UTC` 封口的分块落在早间低峰期压缩）。无数据时从 24 小时起，小表保持 7 天。 | `24h` 或 `3d`：所有事件表的块结束满该时长后可压缩；可填 1 小时～365 天。 |
| `farm-control.container-coalescing.window-seconds` | 仅对机器容器的普通合并桶生效。初始 30 秒，每 10 秒按机器事件速率选 10、30 或 60 秒；活跃桶多或 JVM 堆使用率高时优先缩到 5～10 秒。 | `30`、`30s` 或 `2m`，可填 1 秒～1 天。 |

**转冷不是删除。** 块结束后超过热窗口才会被后台任务压缩：热窗口为 `12h`～`24h`（含默认的 `24 小时` 热窗口）时每 `2 小时` 检查一次，`> 24h`～`3 天` 时每 `6 小时` 检查一次，超过 `3 天`（如 `7 天` 小表）时每 `12 小时` 检查一次，显式设为 `< 12h` 时每 `1 小时` 检查一次。只有插件新建且未被手动改过周期的任务会自动跟着调频；升级前已有的任务保持原周期，只同步新的压缩期限。配置在启动时生效，`auto` 模式下约每 6 小时复核一次，不会逐条扫表，也不会解压冷块。修改后重启或 `/hp reload` 生效。原生 PostgreSQL 和 MySQL 不使用此项。

**合并不是所有事件的写入延迟。** 玩家不进入机器合并桶；机器达到数量上限或被检查时仍可提前写出。高频大宗物品在 `COALESCE` 模式下最多再汇总 `rules.machine-container.sample-interval-seconds`（默认 300 秒）；自动模式下还受当前普通窗口的 10 倍限制。`/hp farmtop` 显示当前普通合并窗口。已有数字配置仍为固定窗口。无效期限会给出警告并回退 `auto`。

**高频流体与农场载具默认防刷屏。** `water-flow`、`lava-flow` 与 `logging.mob-farms.vehicle-destroy-environmental` 默认均为 `false`，开箱即拦截下界/刷石机自然岩浆流动、下界顶层船门刷怪塔烧船及仙人掌/岩浆收矿车产生的高频空载具快照（防止 `entity` 表膨胀及 32 位 `rowid` 耗尽）；玩家倒桶、发射器放收液体、爆炸破坏（`#tnt`/`#creeper`）、玩家拆毁载具、命名或载客载具以及仍装有物品的容器载具均保持完整记录。

## 耗时调试

把 `config.yml` 里的 `debug-timing` 改成 `true`（默认 `false`）并 `/hp reload`，之后每次查询、翻页、检查器点击、回滚/恢复、清理、传送、重载或状态检查完成时都会附带本次耗时（`ms`），提示语言跟随 `language` 设置。

## 按世界配置

要为某个世界使用不同的日志设置，可将 `config.yml` 复制为与世界文件夹同名的 `.yml` 文件（如 `world_nether.yml`），修改其中的日志选项，然后重启服务器或执行 `/co reload`。世界配置只覆盖其中明确写出的选项；省略的选项继承全局配置。

- 要关闭末地的全部日志，将 `config.yml` 复制为 `world_the_end.yml`，关闭其中的所有日志选项。
- 如果只想关闭下界的实体死亡日志，则只需在 `world_nether.yml` 中写入 `rollback-entities: false`。

## 排除特定日志

在 HyperProtect 插件目录新建 `blacklist.txt`，每行写一条规则，然后重启服务器或执行 `/co reload`。可排除以下日志：

- **用户或来源**：包括玩家，以及 `#creeper` 等非玩家来源。
- **命令**：例如 `/help`。
- **方块**：例如 `minecraft:stone`；不带来源的规则只影响 `block` 动作。
- **实体**：例如 `minecraft:creeper`，排除该实体的死亡日志。已命名的实体即使在黑名单中，死亡时仍会记录。
- **按来源过滤**：使用 `id@user`，只过滤指定玩家或非玩家来源对该方块、物品或实体产生的 `block`、`kill`、`item` 和 `container` 动作。物品和容器动作只受带来源的规则影响，单独填写方块或物品 ID 不会排除这些动作。

方块、实体和物品都必须填写命名空间（如 `minecraft:`）。示例：

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```

CoreProtect 版本兼容性：按方块排除日志需要 v23+；按实体排除或使用 `id@user` 过滤需要 v24+。
