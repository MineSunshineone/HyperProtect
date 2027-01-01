<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/banner.jpg" alt="HyperProtect — fast, modern, lightweight" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml"><img src="https://github.com/MineSunshineone/HyperProtect/actions/workflows/build.yml/badge.svg" alt="CI" /></a>
  <a href="https://www.codefactor.io/repository/github/minesunshineone/hyperprotect"><img src="https://www.codefactor.io/repository/github/minesunshineone/hyperprotect/badge" alt="CodeFactor" /></a>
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

**HyperProtect** 是面向 **Paper、Purpur 和 Folia 1.21–26.4.1** 的高性能 [CoreProtect](https://github.com/PlayPro/CoreProtect) 分支。它完整保留 `/co`、`/hp` 命令、`coreprotect.*` / `hyperprotect.*` 权限与 `CoreProtectAPI`，将底层替换为 **PostgreSQL / TimescaleDB** 或 **MySQL / MariaDB**，并提供零 NMS **CraftEngine** 联动与完整中文体验。

> 基于 [CoreProtect](https://github.com/PlayPro/CoreProtect) 的独立社区分支，遵循 **The Artistic License 2.0**（[LICENSE](LICENSE)），与 PlayPro 无官方隶属关系。高噪声日志项默认关闭，可随时在 `config.yml` 开启。

## 核心特性

- **无缝替代 CoreProtect**：声明 `provides: [CoreProtect]` 并保留 `net.coreprotect.CoreProtectAPI`，依赖 CoreProtect 的第三方插件无需修改即可联动。
- **[免费自动清理](docs/config_CN.md#自动清理)**：MySQL、MariaDB、PostgreSQL 和 TimescaleDB 均可在线清理过期记录。支持指定每日执行时刻，也可只清理某个世界的聊天、命令等日志，无需付费订阅。
- **时间分区与列式压缩**：PostgreSQL / TimescaleDB 自动按 24h / 3d / 7d 分片，结合 128×128 空间网格、Hypercore 冷列存、独立回滚状态表（`hp_rollback_state`）与在线到期清理。
- **低占用批量写入**：有界 MPSC 队列与异步磁盘溢写、按 `-Xmx` 自适应内存预算（`memory.profile: auto`）、二进制 `COPY` / `UNNEST` 批写、LZ4 压缩与 SHA-256 NBT/头颅去重。
- **Paper 与 Folia 1.21–26.4.1 原生适配**：区域安全的异步查询、游标分页与直达跳页、6 ms 协作式 Folia 区域分片回滚。
- **CraftEngine 与 WorldEdit 联动**：软依赖支持 CraftEngine 自定义方块、家具、物品与中文名，完整兼容 WorldEdit 与 FAWE。
- **防刷屏默认配置与 `x9999` 合并**：默认关闭自然水流/岩浆流动与农场空载具环境销毁噪声（玩家倒桶、爆炸、命名/载客载具及非空容器载具仍完整记录）；红石机器高频容器传输自动合并至 `x9999`。
- **断点迁移与中文体验**：`/hp migrate` 支持旧版 CoreProtect MySQL 断点续传迁移；内置 `zh-cn` / `zh-tw` / `en`、中文参数（如 `t:7天`、`a:容器`、`b:橡木楼梯`）、可点击分页与 Modrinth 更新检查。

## 存储引擎对比与实测

| 对比项 | MySQL / MariaDB | 原生 PostgreSQL 17–19 | PostgreSQL 17/18 + TimescaleDB |
| :--- | :--- | :--- | :--- |
| **表结构** | 单张大表 | 声明式时间分区（24h / 3d / 7d） | 自动时间超表分片（24h / 3d / 7d） |
| **冷数据压缩** | InnoDB 行存 | 行存 + LZ4 载荷编码 | **Hypercore 列式压缩** + Bloom/MinMax 稀疏索引 |
| **时空裁剪** | `(wid, x, z, time)` B-Tree | 128×128 `grid_x`/`grid_z` + 分区裁剪 | 128×128 `segmentby` + Chunk Skipping |
| **写入管线** | 批量 `INSERT` | 二进制 `COPY` / `UNNEST` + Hi-Lo ID | 二进制 `COPY` / `UNNEST` + Hi-Lo ID |
| **回滚标记** | 原地 `UPDATE` 事件表 | 纯追加 + `hp_rollback_state` | 纯追加 + `hp_rollback_state`（不重写压缩块） |
| **NBT / 头颅** | 每行重复存储 | LZ4 + SHA-256 字典去重 | LZ4 + SHA-256 字典去重 |
| **自动清理** | 约每 6 小时或每日定时 | 约每 6 小时或每日定时 | 约每 6 小时或每日定时 |
| **在线清理** | 分批 `DELETE`，每批最多 10,000 行 | 分离并删除符合条件的分区 | 符合条件的块执行 `drop_chunks` |

真实生产库 **55 亿行（335 天历史）**下，HyperProtect（PostgreSQL + TimescaleDB）与旧版 MySQL 的耗时与存储对比：

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-zh.svg" alt="HyperProtect vs 旧 MySQL 55 亿行真实生产大库压测耗时对比" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-zh.svg" alt="HyperProtect vs 旧 MySQL 55 亿行真实生产大服存储占用与压缩率实测" width="100%" />
</p>

## 运行要求与快速开始

- **服务端**：Paper、Purpur 或 Folia **1.21 – 26.4.1**
- **Java**：**Java 21+**（Minecraft 26.x 需 **Java 25+**）
- **数据库**（默认 `timescaledb`）：
  - **推荐**：**PostgreSQL 18.7+**（兼容 `17.12+`）+ **TimescaleDB `2.32.3+`**（支持 `2.17–2.32+`，PG 18 需 `>= 2.23`）+ `pg_trgm`
  - **同时支持**：原生 **PostgreSQL 18.7+ / 17 / 19**（`20` 待验证）；**MySQL 8.0 / 8.4 LTS / 9.7 LTS / 26.10**；**MariaDB 11.4 / 11.8 LTS**

仅使用 TimescaleDB 时，需在首次启动前于 PostgreSQL 宿主机安装 TimescaleDB 并重启数据库：

- [Windows 安装文档](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Linux 安装文档](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

1. 从 [GitHub Releases](https://github.com/MineSunshineone/HyperProtect/releases)（或页首各平台）下载 JAR 放入 `plugins/`。
2. 启动一次生成 `plugins/HyperProtect/config.yml`，填写数据库连接（详见 [config.yml](src/main/resources/config.yml) 与[配置指南](docs/config_CN.md)）：

```yaml
# timescaledb | postgresql | mysql
database-type: timescaledb
table-prefix: hp_

postgresql-host: 127.0.0.1
postgresql-port: 5432
postgresql-database: hyperprotect
postgresql-username: hyperprotect
postgresql-password: "" # 或通过 HYPERPROTECT_PG_PASSWORD 环境变量注入
```

3. **自动启用扩展**：启动时插件会自动尝试启用 `timescaledb`（当目标库尚未建立原生分区表时）与 `pg_trgm`。若 `timescaledb` 不可用或库内已有原生分区表，会自动回退至原生 PostgreSQL 分区模式，并在日志和 `/hp status` 提示。使用非超级用户账号时，先由管理员执行一次：

```sql
CREATE EXTENSION IF NOT EXISTS timescaledb;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
```

   若打算直接使用原生 PostgreSQL，将 `database-type` 设为 `postgresql` 即可消除提醒。
4. **数据迁移**：原生 PostgreSQL 可直接继续使用。如需转为 TimescaleDB，请参阅[停服迁移指南](scripts/README_CN.md)；[旧版 CoreProtect MySQL 导入](docs/commands.md#hp-migrate)写入独立暂存表，默认 `clean` 会跳过聊天、命令、进退服和部分机器及自然事件。导入全部支持的历史请用 `/hp migrate start filter:none`。核验控制台输出的暂存前缀和数据、确认导入期间的新增记录已妥善处理，再停服切换 `table-prefix` 并重启。

## 升级说明

> **MySQL / MariaDB 用户请在重启前检查 `auto-purge`。** 过去被忽略的保留时长现在会生效。如需保留全部历史，请设为 `auto-purge: false`。

运行稳定的服务器可按需升级。升级步骤：正常停服、备份数据库和插件目录、替换 JAR 并重启，保持原引擎、schema、表前缀与配置不变，无需迁移或手工 SQL。启动后用 `/hp status`、`/hp database check`，以及抽查一条旧记录与一条新记录确认正常即可。

## 插件联动

| 插件 | 支持版本 | 说明 |
| :--- | :--- | :--- |
| **CraftEngine** | `26.5 – 26.12.3` | 支持自定义方块、家具、物品、虚拟容器与中文名。使用 `26.12.2` API 编译，已核对 `26.12.3` 统一版 JAR 的接口。旧版 `0.0.x` 不启用联动。 |
| **WorldEdit** | `7.3+` | 选区修改与方块实体记录（最低 API 校验 `7.1+`） |
| **FastAsyncWorldEdit (FAWE)** | `2.11+` | 异步批处理记录（2.x 系列；编译基线 `2.15.0`） |

## 常用命令

所有命令均支持 `/hp`、`/hyperprotect`、`/co`、`/core`、`/coreprotect`（完整列表见 [docs/commands.md](docs/commands.md) 与 [docs/permissions.md](docs/permissions.md)）。

| 命令 | 说明 |
| :--- | :--- |
| `/hp inspect`（`/hp i`） | 开关方块/容器检查器（左键查看放置，右键查看相邻破坏或容器/交互）。 |
| `/hp lookup <参数>`（`/hp l`） | 查询方块、容器、物品、击杀、告示牌、聊天、命令、进退服与交互（支持 `t:7天 a:容器 b:橡木楼梯 u:#tnt`）。 |
| `/hp rollback <参数>`（`/hp rb`） | 回滚记录（支持 `#preview`、`/hp apply`、`/hp cancel`、`/hp undo`）。 |
| `/hp restore <参数>`（`/hp rs`） | 还原已被回滚的记录。 |
| `/hp status` | 查看版本、数据库状态、队列、连接池、CPU、堆内存与插件联动。数据库查询卡住时仍可查看本地指标。 |
| `/hp status detail`（`/hp status 2`） | 查看库龄、整库大小、HP 估算内存与 TimescaleDB 压缩状态（[指标说明](docs/config_CN.md#状态与更新检查)）。 |
| `/hp purge t:<时间>` | 所有后端均可按保留时长在线清理。手动按世界、半径、方块或击杀筛选时暂停写入。 |
| `/hp database check` | 只读检查数据库（需 `coreprotect.database`）；`/hp database optimize` 预览修复，`/hp database progress` 查看进度。 |
| `/hp migrate` | 流式迁移旧版 CoreProtect MySQL 至 PG / TimescaleDB：`/hp migrate start [prefix:co_] [t:90d] [filter:clean\|none]`（支持 `status` / `stop` / `reset`）。 |

## 统计信息 (bStats)

HyperProtect 通过 [bStats](https://bstats.org/plugin/bukkit/HyperProtect/35912) 收集匿名统计（数据库引擎、Paper/Folia 平台、CraftEngine 联动与语言），可在 `plugins/bStats/config.yml` 随时关闭。

[![bStats Graph](https://bstats.org/signatures/bukkit/HyperProtect.svg)](https://bstats.org/plugin/bukkit/HyperProtect/35912)

## 从源码构建

编译依赖 `paper-api:26.4.1.build.94-beta`，需要 **JDK 25**（`--release 21` 输出 Java 21 字节码）：

```bash
mvn test     # 运行单元测试
mvn package  # 构建 target/HyperProtect-<version>.jar
```

## 交流与协议

- **QQ 交流群**：[![QQ 交流群](https://img.shields.io/badge/QQ%20%E4%BA%A4%E6%B5%81%E7%BE%A4-1064723125-12B7F5?style=flat&logo=tencentqq&logoColor=white)](https://qm.qq.com/q/3XXJQfqu2Q)
- **开源协议**：**The Artistic License 2.0**，详见 [LICENSE](LICENSE)。
