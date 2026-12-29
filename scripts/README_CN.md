# 单 PostgreSQL（17 / 18+）自查与无损迁移至 TimescaleDB 指南

[English](README.md) | **简体中文**

本指南适用于当前运行在**原生 PostgreSQL 17 / 18 声明式分区模式**的 HyperProtect 数据库，帮助你先自查当前实际运行的引擎，再按三步脚本将 9 张历史事件表无损迁移至 **TimescaleDB 超表**（保留全部 17 张维度/去重/回滚/实体表与所有 `rowid` 序列在原位不动）。

> **版本与 Docker 镜像要求：**
> - **PostgreSQL 17**：需要 TimescaleDB `>= 2.17.1`（`>= 2.26.0` 支持复合 Bloom 稀疏索引与冷块合并）。
> - **PostgreSQL 18（推荐 18.7+）**：最低要求 **TimescaleDB `>= 2.23.0`**，强烈推荐使用 **`>= 2.32.3`**（包含 PG 18 的 `COPY`、后台工作线程属主权限、分块锁与向量化过滤修复）。
> - **升级顺序**：PG 18.7 / 17.12 前先升级 TimescaleDB（2.32 分支至少 2.32.1；其他分支看[修复版本](../docs/config_CN.md)），否则后台压缩可能全部失败。2.32.3 不支持 PG 19，不要在 PG 19 上执行本迁移。
> - **官方 PG 18 Docker 镜像**：`timescale/timescaledb:2.32.3-pg18` 或 `timescale/timescaledb-ha:pg18`。
> - 现有脚本文件名（`scripts/migrate-pg17-to-timescaledb-step{1,2,3}.sql`）与默认备份 schema（`hp_pg17_backup`）为保持向后兼容未改名，已完整兼容 PostgreSQL 17 与 18。

---

## 快速入口：只在原生 PostgreSQL 转 TimescaleDB 时使用

**只更新插件就不用运行脚本。** 需要转换时，保留同一版本的 `scripts/` 目录，在仓库根目录用 `psql` 连接目标库（下例库名为 `hyperprotect`）。默认仅检查，不移动数据。先用新版插件在原生模式启动一次完成回填，停服并备份，确认数据库已安装兼容的 TimescaleDB。

```sh
psql -X -d hyperprotect -f scripts/migrate-timescaledb.psql
# 确认数据库、schema、前缀正确且显示 9 张原生事件表后：
psql -X -d hyperprotect -v step=prepare -f scripts/migrate-timescaledb.psql
# 改为 database-type: timescaledb，在维护模式启动一次，确认超表创建后再次停服。
psql -X -d hyperprotect -v step=copy -f scripts/migrate-timescaledb.psql
```

自定义目标时，检查和准备命令加 `-v schema=游戏库模式名 -v prefix=co_`，复制时直接读取备份清单。若自定义备份名，所有步骤均加同一个 `-v backup=备份模式名`。复制中断可重跑 `copy`；`restore_jobs` 只恢复调度。备份默认保留。核对历史记录并再次停服后，才可选择 `-v step=drop_verified_backup`。不要加 `-1`，不要与其他写入、迁移或清理并行。下文是各步骤的说明与独立 SQL 用法，不需要重复执行。

## 第一步：安装 TimescaleDB（如尚未安装）

TimescaleDB 为 PostgreSQL 服务端原生扩展，需先在数据库宿主机安装并加入 `shared_preload_libraries` 后重启 PostgreSQL：

- [Timescale 文档 | 在 Windows 上安装 TimescaleDB - TimescaleDB 时序数据库](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Timescale 文档 | 在 Linux 上安装 TimescaleDB - TimescaleDB 时序数据库](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

---

## 第二步：自查当前到底有没有真正用上 TimescaleDB

> **注意**：哪怕你之前在 `config.yml` 里选了 `database-type: timescaledb`，如果当时服务端没有安装/启用 `timescaledb` 扩展，插件会自动回退到原生 PostgreSQL 声明式分区并创建原生分区表；之后即使装好了扩展，由于目标库已存在原生分区表无法原地转超表，插件仍会保持在原生 PostgreSQL 分区模式，直到完成迁移。

### 方法 A（推荐，插件内一键自查）

在游戏内或后台执行 `/hp status`（或 `/co status`），查看第一行 **存储 / DB**：

- 显示 **`PostgreSQL <主版本> + TimescaleDB <版本> [pg_trgm ✓]`**（如 `PostgreSQL 18 + TimescaleDB 2.32.3 [pg_trgm ✓]`）→ 已真正运行在 TimescaleDB 超表模式，无需迁移。
- 显示 **`PostgreSQL <主版本> (原生分区)`**（如 `PostgreSQL 18 (原生分区)` 或 `PostgreSQL 17 (原生分区)`）→ 说明当前实际运行在**单 PostgreSQL**（若 `config.yml` 配置了 `database-type: timescaledb` 却发生回退，还会额外标出 `[timescaledb ✗ | ...]` 并在下方显示黄色 **`⚠` 提醒**，明确区分「未装/无权限启用 `timescaledb` 已自动回退」或「目标库已存在原生分区表」；显式配置 `database-type: postgresql` 时不会弹出多余告警）。

### 方法 B（数据库 SQL 自查，可选）

```sql
-- 1) 检查扩展是否已启用
SELECT extname, extversion FROM pg_extension WHERE extname IN ('timescaledb', 'pg_trgm');
-- 预期返回（正常）：同时看到 timescaledb 和 pg_trgm 两行，例如：
--   timescaledb | 2.32.3
--   pg_trgm     | 1.6
-- 若缺少 timescaledb（或返回空），说明未启用 TimescaleDB 扩展。

-- 2) 检查 hp_block 的表类型
SELECT n.nspname AS schema, c.relname, c.relkind
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema() AND c.relname = 'hp_block';
-- 预期返回：
--   relkind = 'r' -> 正常（普通表 / TimescaleDB 超表，可再用第 3 条复核）
--   relkind = 'p' -> 原生分区表（单 PostgreSQL，需要按下方步骤迁移）

-- 3) （仅在已启用 timescaledb 时）复核 hp_block 是否为 TimescaleDB 超表
SELECT hypertable_name FROM timescaledb_information.hypertables
WHERE hypertable_schema = current_schema() AND hypertable_name = 'hp_block';
-- 预期返回：返回一行 hp_block 即确认已真正运行在 TimescaleDB 超表模式。
```

---

## 第三步：无损迁移至 TimescaleDB 超表

- **暂不迁移**：如果你确认当前是单 PostgreSQL，直接升级插件后仍会平稳运行在原生分区模式，不会强制报错停服。
- **开始无损迁移**（原分区表会保留在独立备份 schema 中直到逐条校验完成）：
  1. **备份与回填准备**：保留独立的 `pg_dump` 备份。先用当前插件以 `database-type: postgresql` 启动一次，确认原生库已完成升级和回滚状态回填，再停服。安装 TimescaleDB 并重启数据库。
  2. **运行 [Step 1：准备](migrate-pg17-to-timescaledb-step1-prepare.sql)**：以迁移管理员在目标库执行。它要求 9 张原生分区表齐全、回填标记存在，且备份 schema **尚不存在**。使用自定义 schema 或表前缀时，三个脚本顶部参数必须一致。
  3. **初始化空超表**：设置 `database-type: timescaledb`，在维护模式启动一次，确认 9 张超表初始化成功，然后**停服**。复制期间禁止其他写入、DDL 和并行迁移。
  4. **运行 [Step 2：复制与校验](migrate-pg17-to-timescaledb-step2-copy.sql)**：用独立的自动提交会话执行（例如 `psql -X -v ON_ERROR_STOP=1 -f scripts/migrate-pg17-to-timescaledb-step2-copy.sql`，**不要加 `-1`**）。如果迁移角色会受到行级安全策略（RLS）过滤，脚本会报错，不会将可见的部分记录当作完整数据；请使用有权读取全部数据的迁移角色。复制时脚本会在每个事务里开启 Chunk Skipping（若当前版本支持），每导完一张表就检查范围统计，只对有缺口的列重注册并复查，不动历史数据；修复失败时保留备份并检查表权限后重试。脚本会逐分区按 `(time, rowid)` 核对每条源记录及其内容；遇到冲突不会覆盖目标数据，请保留备份并排查报出的键后重试。若中途中断导致压缩任务仍处于暂停状态且暂不继续迁移，可将 Step 2 的 `operation` 改为 `restore_jobs` 再执行，仅恢复原压缩调度（不代表迁移完成）。
  5. **验证与可选清理**：迁移成功后开服，用 `/hp status` 确认显示 **`PostgreSQL <主版本> + TimescaleDB ... [pg_trgm ✓]`**，并用 `/hp lookup` 抽查迁移前的历史数据。确认无误后，再次停服并暂停其他写入及自动清理，然后在默认 `READ COMMITTED` 隔离级别下运行可选的 [Step 3：清理](migrate-pg17-to-timescaledb-step3-cleanup.sql)。清理在同一事务中锁定目标表并重新逐条比对；源记录缺失或内容改变都会保留整个备份，目标端正常新增的记录不受影响。大库请预留停机时间。若存在额外对象或外部依赖，清理会整体回滚；**不要改用 `CASCADE`**。

> **旧版备份提示**：如果此前已经执行过不生成迁移清单（`migration_sources` / `migration_jobs`）的旧版 Step 1，请保留该备份，在独立恢复库演练处理；不要混用脚本版本或手工伪造清单。

---

## PostgreSQL 18+ 升级与调优说明（可选低峰维护）

- **认证方式（`scram-sha-256`）**：PostgreSQL 18 已弃用 MD5 密码认证（执行 `CREATE ROLE`/`ALTER ROLE` 时会发出告警，PG 19+ 登录也会告警）。建议在 `postgresql.conf` 中保持 `password_encryption = 'scram-sha-256'`，在 `pg_hba.conf` 中使用 `scram-sha-256`，并在升级前轮换旧版 MD5 角色密码。
- **PostgreSQL 18 异步 I/O（AIO）调优建议（`postgresql.conf`，需重启生效）**：HyperProtect 不会自动修改集群级配置。PostgreSQL 18+ 默认开启 `io_method = 'worker'`（编译带 `liburing` 的现代 Linux 宿主机可选 `io_method = 'io_uring'`）；合理调整 `io_workers`（PG 18 可配，PG 19+ 自动伸缩）与 `effective_io_concurrency` 可进一步加速历史分区/压缩块扫描及 `VACUUM`。
- **`pg_upgrade` 后的 `pg_trgm` GIN 索引重建（低峰维护）**：若通过 `pg_upgrade` 从 PostgreSQL 17 升级到 PostgreSQL 18（特别是涉及系统/ICU 排序规则版本变化时），当 PostgreSQL 提示排序规则版本不匹配，建议在低峰维护窗口对 `hp_chat`、`hp_command`、`hp_sign`（或对应分块/分区）上的 `pg_trgm` GIN 索引执行 `REINDEX`。插件启动时跳过该操作属于正常行为，不影响写入，但在低峰期重建可确保子串查询准确性。
