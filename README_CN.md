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

> 基于 [CoreProtect](https://github.com/PlayPro/CoreProtect) 的独立社区分支，遵循 **The Artistic License 2.0**（[LICENSE](LICENSE)），与 PlayPro 无官方隶属关系。

## HyperProtect 与 CoreProtect 功能对比

| 对比项 | CO 社区版 | CO Patreon 版 | HyperProtect |
| :--- | :---: | :---: | :---: |
| **单次查询速度**¹ | — | — | **中位加速 12.1 倍** |
| **整库磁盘占用**¹ | — | — | **减少 88%**（168 GiB） |
| **在线自动清理** | ❌ | ✅ | ✅ **免费** |
| 查询、回滚与恢复 | ✅ | ✅ | ✅ |
| 手动清理（`/co purge`） | ✅ | ✅ | ✅ |
| MySQL 存储 | ✅ | ✅ | ✅ |
| PostgreSQL / TimescaleDB 存储 | ❌ | ❌ | ✅ |
| 方块放置、破坏与容器存取记录 | 默认开启 | 默认开启 | 默认开启 |
| 活塞、漏斗传输与流体流动记录 | 默认开启 | 默认开启 | **默认关闭** |
| 聊天、命令与进退服记录 | 默认开启 | 默认开启 | **默认关闭** |
| 自动清理最短保留时间 | — | 30 天 | **24 小时** |
| 自动清理频率 | — | 每日定时 | 约每 6 小时或每日定时 |
| 自动清理筛选条件 | — | 保留时长 | 保留时长、日志类别、世界 |
| MySQL 自动清理 | ❌ | ✅ | ✅ |
| PG / TimescaleDB 自动清理 | ❌ | ❌ | ✅ |

¹ [同机实测](#查询耗时与磁盘占用)：以旧版 CoreProtect + MySQL 8（64 GB 缓存）为基准，未分版测试。HyperProtect + TimescaleDB 的整库占用为 **168 GiB**，原库为 **1,402 GiB**。

[自动清理](docs/config_CN.md#自动清理)默认关闭（`auto-purge: false`）。

<sub>CoreProtect 对比依据：[社区版 25.0 默认配置](https://github.com/PlayPro/CoreProtect/blob/v25.0/src/main/java/net/coreprotect/config/Config.java#L114-L176) · [命令](https://docs.coreprotect.net/commands/) · [自动清理](https://docs.coreprotect.net/auto-purge/) · [存储引擎](https://docs.coreprotect.net/config/)</sub>

## 核心特性

- **无缝替代 CoreProtect**：声明 `provides: [CoreProtect]` 并保留 `net.coreprotect.CoreProtectAPI`，依赖 CoreProtect 的第三方插件无需修改即可联动。
- **[免费自动清理](docs/config_CN.md#自动清理)**：设为 `auto-purge: 90d` 即可保留最近 90 天的记录。清理符合条件的 PostgreSQL 分区或 TimescaleDB 数据块时，审计写入仍可继续。
- **按数量查物品**：用 `/hp l a:container count:64 t:7d` 查找近 7 天单次存取数量为 64 的容器记录。
- **数据库变慢时也能排查**：`/co status` 仍能显示写入队列、连接池和堆内存。用 `/co status detail` 查看整库大小与 TimescaleDB 压缩情况。
- **控制内存占用**：默认 `memory.profile: auto`，按服务器堆大小调整队列、缓存和回滚预算。写入积压时可暂存到磁盘，内存紧张的小服可选 `memory.profile: low`。
- **Paper 与 Folia 1.21–26.4.1 原生适配**：区域安全的异步查询、游标分页与直达跳页、6 ms 协作式 Folia 区域分片回滚。
- **CraftEngine 与 WorldEdit 联动**：软依赖支持 CraftEngine 自定义方块、家具、物品与中文名，完整兼容 WorldEdit 与 FAWE。
- **合并高频机器记录**：机器反复传输同类大宗物品时，每条记录最多可汇总 9,999 件。玩家手动存取不参与合并。
- **断点迁移与中文体验**：`/hp migrate` 支持旧版 CoreProtect MySQL 断点续传迁移；内置 `zh-cn` / `zh-tw` / `en`、中文参数（如 `t:7天`、`a:容器`、`b:橡木楼梯`）、可点击分页与 Modrinth 更新检查。

## 查询耗时与磁盘占用

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-latency-zh.svg" alt="单次查询中位加速比 12.1 倍，图中展示 28 个场景中的 8 个" width="100%" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/MineSunshineone/HyperProtect/main/docs/assets/benchmark-storage-zh.svg" alt="保留两天热数据，整库从 1,402 GiB 降至 168 GiB，节省 88.0%" width="100%" />
</p>

**两图测试环境相同**：同一台主机，335 天、55 亿行历史记录。CoreProtect 使用 **MySQL 8（64 GB 缓存）**，HyperProtect 使用 **PostgreSQL 17 + TimescaleDB 2.32**。回滚预览不含修改世界的耗时。磁盘图每组以 MySQL 占用为 100%，整库数据包含两天热数据。

## 运行要求与快速开始

**怎么选？** 长期保留大量历史、磁盘有限，优先考虑 **TimescaleDB**。无法安装扩展时可用**原生 PostgreSQL**。已有 **MySQL / MariaDB** 也可继续使用。[存储引擎实现对比](docs/config_CN.md#存储引擎实现对比)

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
