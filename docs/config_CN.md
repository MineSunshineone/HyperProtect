# 配置指南

[English](config.md) | **简体中文**

全局配置位于 `plugins/HyperProtect/config.yml`（完整注释见[默认 config.yml](../src/main/resources/config.yml)）。

## 数据库存储

HyperProtect 仅支持外部数据库（不提供嵌入式 SQLite）。新安装请使用空数据库或空 schema；更换 `database-type`、库名、schema 或 `table-prefix`（默认 `hp_`）会切换数据集，不会迁移已有历史。审计类型 ID 为 32 位。

| 数据库引擎 | 支持版本 | 说明 |
| :--- | :--- | :--- |
| `timescaledb`（默认） | PG `18.7+`（推荐）/ `17.12+`，TimescaleDB `2.17–2.32+`（PG 18 需 `>= 2.23`，推荐 `2.32.3+`） | 启动时尝试启用 `timescaledb` 和 `pg_trgm`；若 `timescaledb` 不可用或已存在原生分区表，自动回退至原生 PG 分区。仅缺少 `pg_trgm` 不会触发回退。 |
| `postgresql` | PG `17 / 18.7+ / 19`（`20` 待验证） | 原生声明式分区。日后迁移至 TimescaleDB 见[迁移指南](../scripts/README_CN.md)。 |
| `mysql` | MySQL `8.0 / 8.4 LTS / 9.7 LTS / 26.10`，MariaDB `11.4 / 11.8 LTS` | 单表关系存储。 |

- **TimescaleDB 2.17.1+ 升级**：替换 JAR 并重启即可。建立连接池前，插件检查活跃事件表缺失的 `chunk_column_stats` 并在事务中仅重注册缺失列（不动数据、不重压块；旧块跳过范围会放宽但不影响准确性）。检查或修复失败时，插件在自身连接关闭 Chunk Skipping 并于下次启动重试。外部直接写表建块的脚本也须开启 `timescaledb.enable_chunk_skipping`。
- **MySQL 后台索引检查**：老库自动检查 `entity_spawn(block_rowid, removed)`（新表自带）。若缺失，在维护窗口设 `mysql-index-maintenance: true` 并 `/hp reload` 或重启（仅在线 DDL；等锁 4 秒，JDBC 超时 60 秒），完成后关闭。
- **TimescaleDB 索引维护**：`timescaledb-index-maintenance` 默认 `false`。仅在允许写入短时等待的维护窗口开启并 `/hp reload`，结束后关闭并重载。仅作用于当前目标；失败项可在下次维护窗口重试。不影响保留期、原生 PG 或 MySQL。

### 数据库检查与维护（`coreprotect.database`，默认 OP）

1. **`/hp database check`** — 只读检查当前目标。PG 报告扩展、分块与索引建议（失效行估算值不等于可回收空间）；MySQL / MariaDB 检查实体关联索引。健康时无需操作。
2. **`/hp database optimize`** — 预览缺失或旧版索引修复。先备份，由同一管理员在 2 分钟内执行提示中的 `/hp database optimize confirm <确认码>`（点击只填入命令）。新预览会覆盖旧预览；目标或计划变化需重新预览。
3. **`/hp database progress`** — 查看当前或最近一次手动操作。每步独立提交；中断后已完成步骤保留。这些命令均不清理历史或切换引擎。

- **`/hp database optimize trim`**：预览删除已被 `(time, rowid)` 主键覆盖的标准 TimescaleDB 单列时间索引。若依赖外部报表、无上限精确计数或同名自建索引，建议保留。压缩表仍受 `timescaledb-index-maintenance`、版本及锁容量限制（开启该开关并重载也会运行后台索引维护）。
- **`/hp database optimize repack`**：仅原生 PG 19+，无需配合 `purge`。

### 可选维护策略

两项均默认 `0`（关闭），无效值不启用。二者面向不同引擎，不要同时作为通用模板开启。

- **`timescaledb-block-target-mib: 0`**（`64..65536` MiB，含索引目标而非硬上限；需 `timescaledb-hot-window: auto`）：每 6 小时采样最近 24 小时内最新结束的未压缩、已分析且宽度匹配当前设置的 `block` 块。24h 块 > 目标 125% 且每段估算 ≥2,000 行时，未来块切为 12h；12h 块 < 37.5% 或 < 500 行/段时恢复 24h。仅管理 12h/24h 间隔（不接管自定义间隔、保留期、分组或旧块），过渡块可能较短。设为 `0` 仅停止调整，不还原间隔。
- **`postgres-repack-max-mib: 0`**（仅原生 PG 19+；`32..4096` MiB 含索引输入上限，**不限** WAL、临时文件或峰值磁盘）：通过 `/hp database optimize repack` 或在手动 `#optimize` 清理与 `VACUUM` 后触发，每次最多对 `rollback_state` / `entity_spawn` 中一张表（≥32 MiB、估算空闲堆 ≥45%、无其他会话占用）执行 `REPACK (CONCURRENTLY, ANALYZE)`。需管理员预装 `pgstattuple`、授予统计函数执行权限与目标表 `MAINTAIN` 权限；插件不自动安装或提权。最终切换仍需短时排他锁；先备份并确认磁盘/WAL/复制槽余量，低峰执行后关闭。不要为测试该选项运行清理命令。
- **自动让路**：连接池紧张、队列落盘、待写 ≥1,000 条或有回滚排队时，可选索引维护自动让路；TimescaleDB 重型 DDL 还会检查目标表及分块锁（瞬时快照，非绝对无锁保证）。跳过项待低峰执行 `/hp reload` 重试。

### 存储引擎实现对比

| 对比项 | MySQL / MariaDB | 原生 PostgreSQL 17–19 | PostgreSQL 17/18 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **表结构** | 单张大表 | 声明式时间分区（24h / 3d / 7d） | 自动时间超表分片（24h / 3d / 7d） |
| **冷数据压缩** | InnoDB 行存 | 行存 + LZ4 载荷编码 | **Hypercore 列式压缩** + Bloom/MinMax 稀疏索引 |
| **时空裁剪** | `(wid, x, z, time)` B-Tree | 128×128 `grid_x`/`grid_z` + 分区裁剪 | 128×128 `segmentby` + Chunk Skipping |
| **写入管线** | 批量 `INSERT` | 二进制 `COPY` / `UNNEST` + Hi-Lo ID | 二进制 `COPY` / `UNNEST` + Hi-Lo ID |
| **回滚标记** | 原地 `UPDATE` 事件表 | 纯追加 + `hp_rollback_state` | 纯追加 + `hp_rollback_state`（不重写压缩块） |
| **NBT / 头颅** | 每行重复存储 | LZ4 + SHA-256 字典去重 | LZ4 + SHA-256 字典去重 |
| **在线清理** | 分批 `DELETE`，每批最多 10,000 行 | 分离并删除符合条件的分区 | 符合条件的块执行 `drop_chunks` |

### 按版本自适应的数据库特性

- **原生 PostgreSQL 17 / 18 / 19**：确认支持 LZ4 后才启用 `BYTEA COMPRESSION lz4`；空间网格列显式声明 `STORED`。PG 18+ 读取 `pg_stat_io` 字节列，仅在追加写子分区设 `vacuum_truncate=false`。PG 18 使用 `io_workers`，PG 19 使用 `io_min_workers` / `io_max_workers`。并行 autovacuum 为建议项，`REPACK` 需显式开启。`pg_upgrade` 至 19 后，若非 libc 字符分类与 `LC_CTYPE` 不一致，应在低峰重建受影响的 `pg_trgm` 索引。
- **TimescaleDB 2.17 – 2.32+**：`>= 2.18` 自动使用标准列存语法（`timescaledb.enable_columnstore` / `add_columnstore_policy` / `convert_to_columnstore`），`2.17.x` 自动回退旧语法。按 SemVer 门控：`enable_chunk_skipping`（`>= 2.17.1`）、`sparse_index`（`>= 2.22`）、PG 18 支持（`>= 2.23`，推荐 `>= 2.32.3` 修复 PG 18 `COPY`/后台作业/分块锁/向量化过滤）、复合 `bloom(c1, c2)` 与冷块合并（`>= 2.26`）。新超表倒序扫描 `(time, rowid)` 主键，不再默认新建单列时间索引；已有索引不删除。
- **先升 TimescaleDB，再升 PostgreSQL**：PG 18.7 / 17.12+ 需各分支修复调度器的版本（`2.27.3`、`2.28.5`、`2.29.3`、`2.30.3`、`2.31.2`、`2.32.1+`），否则读写正常但后台压缩可能全部失败。官方 `2.32.3` 不支持 PG 19；检测到已安装的不兼容扩展会中止初始化，不会回退建原生分区。
- **旧列存数据**：`action` 为 `SMALLINT`，2.27 前不再为它生成显式 Bloom 索引。升级前请对照上游 `#9579` 检查旧块（插件不自动改写）。目录无独立压缩时间字段时，状态页显示体积、时间记为未知。
- **MySQL 与 MariaDB**：使用 `CAST(... AS BINARY)`，新表显式 `utf8mb4` / `utf8mb4_unicode_ci`，采用 `sslMode`（`enable-ssl: true` → MySQL `REQUIRED` / MariaDB `trust`；`false` → MySQL `PREFERRED` / MariaDB `disable`）。`mysql-allow-public-key-retrieval: true` 仅作未加密 MySQL 8.4/9.x `caching_sha2_password` 回退并提示启用 TLS。自动识别 MariaDB 以切换 `max_statement_time`、`allowLocalInfile=false`、`permitNoResults=true`（推荐 Connector/J `>= 3.5.0` 支持 `connectionCollation`）。

## 状态与更新检查

- **`/hp status`**（`/co status`）：显示当前版本、最新正式版、库内最早插件版本、存储引擎、队列、连接池、逻辑 CPU、堆内存、内存预算与联动状态。状态页使用独立线程，首次获取存储统计最多等待 200 毫秒，慢查询或断连时仍显示本地指标。数据库健康状态来自日常读写，不是实时探测。开启 `check-updates: true` 时优先查 Modrinth 并回退 GitHub Releases；待检查/不可用/缓存/关闭状态独立标注；溢写、丢弃、重试、备用队列仅非零时显示。
- **`/hp status detail`**（`/hp status 2`）：
  - **库龄与整库大小**：库龄从当前前缀最早有效 HP 版本记录起算（重启不重置）；数据库大小为整库占用（缓存 5 分钟）。
  - **HP 估算内存**：统计内存队列、溢写缓冲、去重权重、农场表数组及活跃回滚已采样数据，并非 JVM 堆用量或插件全部保留内存。
  - **TimescaleDB 压缩状态**：显示最新压缩块、最早转冷时间、下次策略检查与预计压缩（缓存 30 秒）。预计体积按下批待压块当前大小与同表历史压缩比估算（不含未来写入；无样本仅显示待压量；超过 64 块跳过体积估算）。所有存储探针均按需异步执行。

## 写入与回滚预算

- **`memory.queue`**：主队列记录数上限（按 512 B/条估算，非堆内存硬上限）。未提交重试保留名额并优先于普通新事件。
- **`memory.disk-spill`**：临时磁盘溢写上限（`0` 关闭）。**不是预写日志，不支持崩溃或重启恢复。**
- **备用队列与满载处理**：无法编码的活对象与优先重试共用独立有界备用队列。主队列与溢写全满时，非关键机器事件被丢弃并计数；备用队列亦满时，关键事件明确报错。请看 `/hp status` 并排查数据库与磁盘。

`memory.profile` 为标为 `auto` 的项按 `-Xmx` 比例设定按需目标（括号内为 MiB 下限–上限，启动不预分配）：

| 档位 | 写入队列 | 运行缓存 | PG 去重缓存 | 回滚/恢复初始窗口 |
| :--- | :--- | :--- | :--- | :--- |
| `auto`（默认） | 0.30%（32–512） | 0.12%（16–256） | 0.10%（8–256） | 1/16（16–2,048） |
| `low` | 0.08%（16–128） | 0.04%（8–64） | 0.02%（2–16） | 1/32（8–512） |
| `balanced` | 0.15%（32–256） | 0.08%（16–128） | 0.04%（4–32） | 1/20（16–1,024） |
| `high` | 0.50%（64–512） | 0.20%（32–512） | 0.20%（16–512） | 1/8（32–4,096） |

- **换算规则**：队列槽位向上取整到 2 的幂（上限 `1,048,576`）。`memory.disk-spill: auto` 取队列目标字节数的 4 倍（`low` 为 2 倍）。运行缓存按条目数、去重缓存按权重控制，均非 JVM 实测占用。
- **`memory.rollback: auto`**：表中为**初始窗口而非整次硬上限**。主查询与物品查询共用预算；用满时若实时堆余量充足则分段扩展（如 8 GiB 堆下 `auto` 从 512 MiB 起步并可继续增长，无需切 `high`）。
- **显式回滚上限**：填写固定大小（如 `1G`）或百分比（如 `50%`），范围 `4 MiB .. -Xmx`；即使数值等于初始窗口也作为硬上限执行。
- **服务器预留**：所有模式均保留 `1/32` 最大堆（8–256 MiB），在准入、每约 4 MiB、扩展窗口及派发世界修改前检查余量。瞬时低余量不永久压低后续额度；超限或余量不足在改世界前中止，绝不截断结果。排序前还会检查两个索引数组所需的空间，派发前按每条读取记录约 72 字节估算撤销快照所需的额外空间。它不会限制整个 JVM 的内存用量，也无法保证永不 OOM。
- **状态与重载**：`/hp status` 主水位含批内记录（重试/延后为其子集，备用单列），堆余量低于目标时显示实际可用回滚额度。`/hp reload` 即时更新溢写、缓存与后续回滚预算；主队列槽位数变化需**重启服务器**（取整后槽位不变则无需重启）。

## 自动清理

**所有后端免费，默认关闭。** 请先备份，清理后的记录无法再查询或用于回滚。MySQL / MariaDB 用户升级前请检查已有的 `auto-purge` 配置：过去被忽略的保留时长现在会生效。

例如，每天 03:30 只清理 `world_nether` 中超过 90 天的聊天和命令记录，在 `config.yml` 顶层设置以下选项，然后执行 `/hp reload`：

```yaml
auto-purge: 90d
auto-purge-time: "03:30"
auto-purge-tables: chat,command
auto-purge-world: world_nether
```

- **保留时长**：`false` 关闭；可填 `30d`、`12w`、`6mo` 或整数天数，至少 24 小时。旧写法 `auto-purge: true` 配合 `auto-purge-time: 30d` 仍表示保留 30 天。
- **执行时间**：默认 `interval`，服务器每运行约 6 小时执行一次。改为 `"HH:mm"` 后只按服务器 JVM 本地时间每日执行。错过该分钟不补跑；同一次运行期间，即使时钟回拨，同一日期也最多调度一次。
- **清理范围**：默认 `all` 和 `"*"` 表示全部可清理历史。可选 `chat`、`command`、`session`、`sign`、`item`、`container`、`entity_container`、`entity_interaction`，多个名称用逗号分隔。指定世界须同时列出日志类别，世界名精确匹配。时间或列表无效则禁用，世界未找到则跳过，不会扩大为全库清理。带筛选时只按行删除，不删除整个分区或数据块。
- **在线写入**：自动清理和 `/hp purge t:30d` 不暂停审计写入。PostgreSQL 可删除完整过期分区，TimescaleDB 可移除符合条件的数据块，MySQL / MariaDB 每批最多删除 10,000 行。请预留一个额外数据库连接。数据库锁仍可能短暂延迟写入。手动按世界、范围、事件或双端时间区间筛选时会暂停写入。`#optimize`、回滚、恢复和重载应与清理错开。

## 可选：合并旧的已压缩 `block` 块

**默认关闭**，仅适用于 TimescaleDB `>= 2.26`。将当前 `<prefix>block` 表的历史小块合并为大块，降低全历史精确坐标查询规划耗时。仅改变磁盘分块，不删改事件、不改变热窗口/新块宽度/索引维护或其他表。

```yaml
timescaledb-cold-merge: false          # 改为 true 后 /hp reload 或重启生效
timescaledb-cold-merge-after-days: 30  # 组内最新边界至少结束天数（1–3650，>= span）
timescaledb-cold-merge-span-days: 7    # 目标块跨度天数（2–28）
timescaledb-cold-merge-hour-utc: 20    # UTC 小时 0–23（20 = 北京时间 04:00）
timescaledb-cold-merge-max-mib: 4096   # 整组已记录压缩体积上限（1–65536；非 WAL/临时空间上限）
```

- **调度**：每分钟检查，单次运行期每个 UTC 日最多合并最老的一组。错过窗口不补跑（同窗口重启可能再跑一组），不建数据库定时作业。关闭后不自动拆回已合并块。
- **筛选条件**：2–64 个连续已压缩块，恰好填满一个 Unix epoch 对齐的目标跨度。跳过热块、缺口、跨界组与超预算组。开启 `auto-purge` 时在保留边界再留一个目标跨度（如 30 天保留 + 30 天合并不匹配任何组）。
- **风险与日志**：无效参数告警并禁用；看 `TimescaleDB cold merge` 日志了解结果或跳过原因。先备份并在副本验证查询与清理——重写冷块可能阻塞相关查询，跨大块的部分清理成本也更高。拿不到候选锁直接跳过；其余等锁上限 2 秒、单条 SQL 60 秒，失败回滚。选低峰执行，预留磁盘与 WAL，勿反复重启追赶积压。

## 自动窗口与防刷屏默认项

无固定需求时保持 `auto` 即可。

| 配置项 | `auto` 行为 | 手动覆盖示例 |
| :--- | :--- | :--- |
| `timescaledb-hot-window` | 大表按最近 24h 热块写入量与 `shared_buffers` 一半对比，在 7d / 3d / 1d 中选能放下的最长值（保底 24h，无数据从 24h 起）。小表保持 7d。 | `24h`、`3d`（`1h`–`365d`），作用于全部事件表。 |
| `farm-control.container-coalescing.window-seconds` | 仅作用于机器容器普通合并桶。初始 30s，每 10s 按速率选 10s / 30s / 60s（活跃桶多或堆压高时缩至 5–10s）。 | `30`、`30s`、`2m`（`1s`–`1d`）。 |

- **转冷不是删除**：块结束满热窗口后由后台压缩。调度频率：`12h–24h`（含 24h 保底）每 `2h`，`>24h–3d` 每 `6h`，`>3d`（含 7d 小表）每 `12h`，仅显式 `<12h` 每 `1h`。仅插件新建且未手改周期的任务会调频；旧任务只同步压缩年龄。`auto` 约每 6h 复核，不扫表不解压。修改后重载或重启生效；原生 PG 与 MySQL 忽略。
- **合并范围**：玩家操作不进机器桶；达数量上限或被检查会提前落盘。`COALESCE` 模式下高频大宗物品最多汇总 `rules.machine-container.sample-interval-seconds`（默认 300s），`auto` 模式同时受普通窗口 10 倍上限约束。无效时长告警并回退 `auto`。
- **高噪声默认关闭**：`water-flow`、`lava-flow` 与 `logging.mob-farms.vehicle-destroy-environmental` 默认 `false`，避免下界/刷石机流体与船门/矿车农场刷屏耗尽 32 位 `entity` ID。玩家倒桶/发射器、爆炸（`#tnt`/`#creeper`）、玩家拆载具、命名/载客载具与非空容器载具均保持记录。

## 耗时调试

将 `debug-timing` 设为 `true`（默认 `false`）并 `/hp reload`，查询、翻页、检查器点击、回滚/恢复、清理、传送、重载与状态检查完成后会附带耗时（`ms`）。

## 按世界配置

在 `plugins/HyperProtect/` 下新建 `<世界文件夹名>.yml`（如 `world_nether.yml`）覆盖局部日志项，重启或 `/hp reload` 生效；省略项继承 `config.yml`。

- 示例：在 `world_nether.yml` 中设置 `entity-kills: false`，可单独关闭下界的实体击杀日志。`rollback-entities` 读取全局配置，不支持按世界覆盖。

## 排除特定日志（`blacklist.txt`）

在 `plugins/HyperProtect/` 新建 `blacklist.txt`，每行一条规则，重启或 `/hp reload` 生效。方块、实体与物品均须带命名空间（如 `minecraft:`）。

- **用户或来源**：玩家名或非玩家来源（如 `#creeper`）。
- **命令**：如 `/help`。
- **方块**：如 `minecraft:stone`（仅影响 `block` 动作）。
- **实体**：如 `minecraft:creeper`（排除死亡日志；已命名实体仍记录）。
- **按来源过滤（`id@user`）**：仅过滤该来源对该 ID 产生的 `block`、`kill`、`item`、`container` 动作。物品与容器动作仅受 `id@user` 规则影响。

```text
Notch ; User
#tnt ; TNT explosions
/help ; Help command
minecraft:stone ; Stone blocks
minecraft:creeper ; Creeper entity
minecraft:shears@#dispenser ; Shears being dispensed
```
