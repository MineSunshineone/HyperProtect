<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/banner.jpg" alt="HyperProtect — fast, modern, lightweight" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml"><img src="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml/badge.svg" alt="CI" /></a>
  <a href="https://bstats.org/plugin/bukkit/HyperProtect/35912"><img src="https://img.shields.io/bstats/servers/35912?label=bStats%20Servers&color=3b82f6" alt="bStats Servers" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-Artistic--2.0-blue.svg" alt="Artistic License 2.0" /></a>
  <img src="https://img.shields.io/badge/Paper%20%2F%20Folia-1.21%E2%80%9326.4.1-orange" alt="Paper & Folia 1.21-26.4.1" />
  <a href="https://qm.qq.com/q/3XXJQfqu2Q"><img src="https://img.shields.io/badge/QQ%20%E4%BA%A4%E6%B5%81%E7%BE%A4-1064723125-12B7F5?logo=tencentqq&logoColor=white" alt="QQ 交流群 1064723125" /></a>
</p>

<div align="center">

[![Modrinth](https://img.shields.io/badge/Modrinth-1BD96A?logo=modrinth&logoColor=white)](https://modrinth.com/plugin/hyperprotect)
[![Hangar](https://img.shields.io/badge/Hangar-2563EB)](https://hangar.papermc.io/MineSunshineone/HyperProtect)
[![MineBBS](https://img.shields.io/badge/MineBBS-168669)](https://www.minebbs.com/resources/hyperprotect-coreprotect-pg-timescaledb-folia-craftengine.19305/)
[![SpigotMC](https://img.shields.io/badge/SpigotMC-D97706?logo=spigotmc&logoColor=white)](https://www.spigotmc.org/resources/hyperprotect.141358/)
[![KLPBBS](https://img.shields.io/badge/KLPBBS-53852D)](https://klpbbs.com/thread-176054-1-1.html)

</div>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README.md"><img src="https://img.shields.io/badge/English-64748b?style=flat" alt="English" /></a>
  <a href="https://github.com/MineSunshineone/HyperProtect/blob/main/README_CN.md"><img src="https://img.shields.io/badge/%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87-2563eb?style=flat" alt="简体中文" /></a>
</p>

---

**HyperProtect** 是面向现代 **Paper / Purpur / Folia 1.21–26.4.1** 服务端的高性能 [CoreProtect](https://github.com/PlayPro/CoreProtect) 社区分支，原生支持 **PostgreSQL 17 + TimescaleDB (Hypercore)**、**PostgreSQL 17 原生声明式分区**、**MySQL 8+**，并提供零 NMS **CraftEngine** 联动与完整中文体验。

> **与 CoreProtect 功能 100% 一致**：完整保留所有命令（`/co`、`/hp`）、权限（`coreprotect.*` / `hyperprotect.*`）、`CoreProtectAPI` 及全部日志与回滚功能（高噪声项仅默认关闭，可随时在 `config.yml` 开启；旧版 SQLite 已替换为 PostgreSQL / TimescaleDB / MySQL）。
>
> 基于 [CoreProtect](https://github.com/PlayPro/CoreProtect) 的独立社区分支，遵循 **The Artistic License 2.0**（[LICENSE](LICENSE)），与 PlayPro 无官方隶属关系。

## 核心特性

- **100% 无缝替代 CoreProtect**：保留 `provides: [CoreProtect]`、`net.coreprotect.CoreProtectAPI`、所有 `/co` 与 `/hp` 命令及 `coreprotect.*` / `hyperprotect.*` 权限，所有依赖 CoreProtectAPI 的第三方插件可直接无缝联动。
- **现代高性能存储引擎**：原生支持 **PostgreSQL 17 + TimescaleDB**（Hypercore 列式压缩、128×128 空间网格索引、追加写事件表配合独立 `hp_rollback_state`、按条件使用 `drop_chunks` 清理过期块）、**PostgreSQL 17** 原生分区表，以及 **MySQL 8+** 兼容。
- **高吞吐低占用写入管线**：有界多生产者队列与异步磁盘溢写、按堆内存自适应的预算管理（`memory.profile: auto`）、二进制 `COPY` / `UNNEST` 批量写入、LZ4 二进制编码与 SHA-256 元数据/头颅去重。
- **Paper 与 Folia 1.21–26.4.1 原生适配**：区域安全的异步查询、游标分页与直达跳页、6 ms 协作式 Folia 区域分片回滚，完整覆盖 1.21–26.4.1 全部方块与实体。
- **零 NMS CraftEngine 与 WorldEdit 联动**：软依赖支持 **CraftEngine `26.5–26.12+`** 自定义方块、家具、物品及本地化中文名称，完整兼容 **WorldEdit `7.3+` / FAWE `2.11+`** 操作记录。
- **智能默认配置与 `x9999` 容器合并**：默认开启生产级防刷屏策略，支持红石机器容器高频交互 `x9999` 智能合并（贵重/带 NBT/自定义物品保持精确逐条记录），保留经典 `#tnt` / `#creeper` / `#bed` 爆炸归因。
- **在线无痛迁移工具**：内置 `/hp migrate`，可将旧版 CoreProtect MySQL 数据流式迁移至 PostgreSQL / TimescaleDB，支持断点续传与可选噪声过滤。
- **中文优先与多语言体验**：内置 `zh-cn` / `zh-tw` / `en` 离线语言包、Adventure 原生可翻译组件、可点击分页、中文参数别名（如 `t:7天`、`a:容器`、`b:橡木楼梯`），更新检查直接对接 Modrinth。

## 性能与存储优势：为什么更快、更省空间？

传统 CoreProtect 在 MySQL / SQLite 上随着运行时间增长，容易出现单表 B-Tree 膨胀、回滚与清理锁表卡顿、以及大量重复 NBT/头颅数据占满磁盘的问题。HyperProtect 针对 **PostgreSQL 17 + TimescaleDB** 重构了整套存储与查询引擎：

### 为什么更快？

- **有界队列与批量写入**：新事件和待重试批次共用主队列容量。队列满时，可编码的记录异步溢写到磁盘，无法编码的活对象使用独立的有界备用队列。PostgreSQL 使用 Hi-Lo 预分配 ID，并以二进制 `COPY` / `UNNEST` 批写。
- **时间分片 + 128×128 空间网格索引**：所有事件表按时间自动切块（12h / 3d / 7d），配合 `(wid, grid_x, grid_z, time DESC, rowid DESC)` 与 `(wid, x, z, y, time DESC, rowid DESC)` 索引。`/co i`、`/co l`、`/co near` 可直接按时间裁剪分片、下推 `grid_x`/`grid_z` 精准命中索引；首页先探查近期热块，第 2 页起通过标量 `time <= ?` 游标继续裁剪历史分片。
- **延迟关联 + 跳过无谓全表扫描**：查询内层直查基表、不展开视图，仅对最终返回的一页结果延迟关联元数据与回滚表；`#rolledback` 与容器/告示牌还原直接从体量极小的 `hp_rollback_state` 反查驱动。
- **在线清理**：在 PG17 和 TimescaleDB 上，`/hp purge t:30d` 和自动保留期清理允许审计写入继续。符合条件的完整过期分区或块可整段删除；部分过期数据和活跃实体引用需要额外处理。筛选清理、锁等待及 `#optimize` 的影响见[配置指南](docs/config_CN.md)。

### 为什么更省存储？

- **TimescaleDB Hypercore 列式压缩**：冷数据自动转为按 `(wid, grid_x, grid_z)` 分段、`time DESC` 排序的列存压缩块，配合 Bloom / MinMax 稀疏索引与 Chunk Skipping，时间戳和坐标按差值位打包压缩，**查询时可直接跳过无关压缩块而无需解压**。
- **事件表纯追加写入（零 MVCC 膨胀）**：回滚状态独立存放在 `hp_rollback_state`，绝不对历史事件表做原地 `UPDATE`，既保护压缩块不被反复解压重写，又避免产生大量死元组膨胀。
- **LZ4 二进制编码 + SHA-256 去重字典**：物品 NBT 元数据与玩家头颅 Profile 经 LZ4 压缩并按 SHA-256 存入 `hp_item_meta_map` / `hp_skull_profile_map` 字典表，成千上万个相同的附魔物品、自定义物品或头颅在事件表中仅存 8 字节引用 ID。
- **机器容器 `x9999` 合并与合理默认配置**：漏斗、投掷器、合成器、铜傀儡等刷石机/生电机器的高频批量传输自动合并压缩，同时保证贵重物品、带 NBT 物品与 CraftEngine 自定义物品逐条精确留痕。

### 后端架构对比：MySQL vs 原生 PostgreSQL 17 vs TimescaleDB

| 对比维度 | MySQL 8+（传统模式） | 原生 PostgreSQL 17 | PostgreSQL 17 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **表结构** | 单张大表随时间无限膨胀 | 声明式时间分区表（12h / 3d / 7d） | 自动时间超表分片（12h / 3d / 7d） |
| **冷数据压缩** | 仅 InnoDB 行存 | 行存 + LZ4 载荷编码 | **Hypercore 列式压缩** + Bloom/MinMax 稀疏索引 |
| **时空索引裁剪** | `(wid, x, z, time)` B-Tree | 128×128 `grid_x`/`grid_z` + 分区裁剪 | 128×128 `segmentby` + Chunk Skipping（免解压跳过无关块） |
| **写入管线** | 批量 `INSERT` | **Binary `COPY`** / `UNNEST` + Hi-Lo 预分配 | **Binary `COPY`** / `UNNEST` + Hi-Lo 预分配 |
| **回滚状态更新** | 原地 `UPDATE` 事件表 | 事件表纯追加 + 独立 `hp_rollback_state` | 事件表纯追加 + 独立 `hp_rollback_state`（不触发解压重写） |
| **NBT / 头颅存储** | 每行重复存储 | LZ4 压缩 + SHA-256 字典去重 | LZ4 压缩 + SHA-256 字典去重 |
| **在线清理（`/hp purge`）** | 逐行 `DELETE` 扫描锁表 | 在同一事务中分离并删除分区 | 按条件使用 `drop_chunks` |

### 真实生产大库压测（55 亿行，335 天历史）

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-zh.svg" alt="HyperProtect vs 旧 MySQL 55 亿行真实生产大库压测耗时对比" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-zh.svg" alt="HyperProtect vs 旧 MySQL 55 亿行真实生产大服存储占用与压缩率实测" width="100%" />
</p>

## 运行要求与快速开始

- **服务端**：Paper、Purpur 或 Folia **1.21 – 26.4.1**
- **Java 运行环境**：**Java 21+**（Minecraft 26.x 服务端需 Java 25+）
- **数据库**：**PostgreSQL 17 + TimescaleDB + `pg_trgm`**（**强烈推荐，默认模式**）、**PostgreSQL 17** 或 **MySQL 8+**

> **强烈推荐**：为了让所有服主获得最极致的存储压缩率（Hypercore 列存压缩）与查询/模糊搜索性能，**强烈推荐在 PostgreSQL 服务端安装 `timescaledb` 与 `pg_trgm` 扩展**。TimescaleDB 为 PostgreSQL 服务端原生扩展，需由服主先在数据库宿主机上安装并重启 PostgreSQL：
> - [Timescale 文档 | 在 Windows 上安装 TimescaleDB - TimescaleDB 时序数据库](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
> - [Timescale 文档 | 在 Linux 上安装 TimescaleDB - TimescaleDB 时序数据库](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

1. 从 [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases) 或页首列出的平台下载 HyperProtect JAR，放入 `plugins/` 目录。
2. 首次启动生成 `plugins/HyperProtect/config.yml`（默认 `database-type: timescaledb`），按需填写数据库连接（详见 [config.yml](src/main/resources/config.yml) 与 [中文配置指南](docs/config_CN.md)）：

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # 或通过环境变量 HYPERPROTECT_PG_PASSWORD 注入
```

3. **数据库扩展自动开启与降级提醒（无需手动建表/建索引）**：
   - 首次启动时，插件会自动尝试执行 `CREATE EXTENSION IF NOT EXISTS timescaledb`（当 `database-type: timescaledb` 且目标库尚未建立原生分区表时）与 `CREATE EXTENSION IF NOT EXISTS pg_trgm`（加速聊天/命令模糊搜索）。
   - 如果服务端尚未安装 `timescaledb`、未加入 `shared_preload_libraries`、账号无权限启用扩展，或**目标库已存在原生 PG17 分区表**（例如此前选了 `timescaledb` 但当时未装扩展，已自动回退并建成原生 PG17 分区表），插件会**自动回退/保持在原生 PostgreSQL 17 分区模式**以保证正常开服，并在启动日志与 `/hp status` 中按当前语言给出明显提醒。
   - 如果你的数据库账号是**非超级用户（最小权限账号）**，只需在首次启动前由管理员手动执行一次即可：

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
```

   - 若暂不安装 TimescaleDB，也可将 `config.yml` 中的 `database-type` 设为 `postgresql` 使用原生 PostgreSQL 17 分区模式。

4. **如果你是单 PostgreSQL 17（自查与无损迁移至 TimescaleDB）**：
   - 执行 `/hp status` 可直接确认实际运行的引擎（`PostgreSQL 17 + TimescaleDB` 或 `PostgreSQL 17 (原生分区)`）；若此前选了 `timescaledb` 但当时未装扩展，可能已自动回退并建成了原生 PG17 分区表。
   - 完整自查 SQL（含预期返回）与三步无损迁移指南请见 **[PG17 → TimescaleDB 迁移文档](scripts/README_CN.md)**；当然，留好 `pg_dump` 后你也可以直接复制这句丢给你的 AI Agent：

```text
Hey Claude, help me migrate my HyperProtect PostgreSQL 17 database to TimescaleDB following https://github.com/MineSunshineone/HyperProtect/blob/main/scripts/README_CN.md
```

5. **可选的低峰期索引维护**：
   - 默认启动和重载不会对已压缩的超表执行重型索引升级。跳过这些优化不会影响审计数据或正常使用。请勿删除 `<prefix>schema_migrations`。
   - 在维护窗口设置 `timescaledb-index-maintenance: true` 后执行 `/hp reload` 或重启。后台任务检查当前数据库、schema 和表前缀的缺失及旧版索引。索引操作可能阻塞写入：等锁超时 5 秒，单条语句超时 60 秒。检查日志后将开关改回 `false` 并重载，避免后续重复启动维护。
   - 要求 TimescaleDB ≥ 2.18 且已确认锁容量充足。检查或升级失败时，排除原因后在维护窗口再次重载；已有原生 PG17 分区的数据库仍保持原生模式。

## 增强兼容

| 插件 | 支持版本范围 | 说明 |
| :--- | :--- | :--- |
| **CraftEngine** | `26.5 – 26.12+` | 自定义方块、家具、物品、虚拟容器及中文名联动；旧版 `0.0.x` 自动安全降级 |
| **WorldEdit** | `7.3+` | 完整记录选区修改与方块实体数据（最低 API 校验 `7.1+`） |
| **FastAsyncWorldEdit (FAWE)** | `2.11+` | 异步批处理记录（2.x 系列，编译基线 `2.15.0`） |

## 常用命令与检查器

所有命令均同时支持 `/hp`、`/hyperprotect`、`/co`、`/core`、`/coreprotect`（完整说明见 [docs/commands.md](docs/commands.md)）：

| 命令 | 说明 |
| :--- | :--- |
| `/hp inspect`（`/hp i`、`/co i`） | 开关方块/容器检查器（左键查看放置记录，右键查看相邻破坏或容器/门/按钮交互）。 |
| `/hp lookup <参数>`（`/hp l`、`/co l`） | 查询方块、容器、物品、击杀、告示牌、聊天、命令、进退服与交互记录（支持中文参数如 `t:7天`、`a:容器`、`b:橡木楼梯`、`u:#tnt`）。 |
| `/hp rollback <参数>`（`/hp rb`、`/co rb`） | 回滚记录（支持 `#preview` 预览、`/hp apply`、`/hp cancel`、`/hp undo`）。 |
| `/hp restore <参数>`（`/hp rs`、`/co rs`） | 还原已被回滚的记录。 |
| `/hp status`（`/co status`） | 查看当前与最新正式版、数据库初始版本、存储、队列、连接池、CPU、堆内存、预算及插件联动状态。 |
| `/hp status detail`（或 `/hp status 2`） | 使用时长从当前前缀最早的有效 HP 版本记录算起，重启不重置。数据库占用为整库大小。HP 内存只估算内存队列、溢写缓冲、去重缓存、农场表数组和活跃回滚已采样的数据，不是 JVM 堆用量或插件全部对象的精确占用。TimescaleDB 显示最近生成的压缩块、最早转冷时间、下次策略检查和预计压缩时间。预计大小按下个任务所涉及数据块的当前大小及同表历史压缩比推算，不包含未来写入；没有历史样本时仅显示待处理量。仅按需异步查询，整库大小缓存 5 分钟，压缩信息缓存 30 秒；超过 64 个待压缩分块时跳过体积估算。 |
| `/hp purge t:<时间>`（`/co purge`） | 按截止时间清理历史。PG 和 TimescaleDB 无筛选时可在线执行，带筛选时暂停写入。 |
| `/hp migrate` | 将旧版 CoreProtect MySQL 数据流式迁移至 PostgreSQL / TimescaleDB：`/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]`（支持 `status` / `stop` / `reset`）。 |

## 统计信息 (bStats)

HyperProtect 使用 [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) 收集匿名使用统计（数据库引擎、Paper/Folia 平台、CraftEngine 联动与语言）。你随时可以在 `plugins/bStats/config.yml` 中关闭上报。

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

## 从源码构建

由于依赖 `paper-api:26.4.1.build.81-alpha`，编译需要 **JDK 25**（通过 `--release 21` 输出 **Java 21** 字节码，可在 Java 21+ / 25 服务端运行）：

```bash
mvn test     # 运行单元测试
mvn package  # 构建 shaded JAR：target/HyperProtect-<version>.jar
```

## 交流群

欢迎加入 **HyperProtect 插件交流群**（反馈问题、交流数据库调优与使用经验）：

[![QQ 交流群](https://img.shields.io/badge/QQ%20%E4%BA%A4%E6%B5%81%E7%BE%A4-1064723125-12B7F5?style=for-the-badge&logo=tencentqq&logoColor=white)](https://qm.qq.com/q/3XXJQfqu2Q)

## 开源协议

HyperProtect 采用 **The Artistic License 2.0** 开源协议，完整条款请参阅 [LICENSE](LICENSE)。
