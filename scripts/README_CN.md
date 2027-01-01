# 原生 PostgreSQL（17 / 18+）自查与无损迁移至 TimescaleDB 指南

[English](README.md) | **简体中文**

**仅更新插件 JAR 时跳过本文档。** 本指南仅用于检查当前实际运行的 PostgreSQL 引擎，或将 9 张历史事件表从**原生 PostgreSQL 17 / 18 分区**无损迁移至 **TimescaleDB 超表**（其余 17 张维度、去重、回滚、实体表及所有 `rowid` 序列留在原位）。

## 版本要求

- **PostgreSQL 17**：TimescaleDB `>= 2.17.1`（`>= 2.26.0` 支持复合 Bloom 索引与冷块合并）。
- **PostgreSQL 18（推荐 `18.7+`）**：TimescaleDB `>= 2.23.0`（推荐 `>= 2.32.3`，修复 PG 18 `COPY`、后台权限、分块锁与向量化过滤）。官方镜像：`timescale/timescaledb:2.32.3-pg18` 或 `timescale/timescaledb-ha:pg18`。
- **升级顺序**：升至 PG `18.7` / `17.12` 前先升级 TimescaleDB（2.32 分支至少 `2.32.1`，其他分支见[修复版本](../docs/config_CN.md#按版本自适应的数据库特性)），否则后台压缩可能全部失败。`2.32.3` 不支持 PG 19，勿在 PG 19 执行本迁移。
- **命名说明**：脚本名（`migrate-pg17-to-timescaledb-step{1,2,3}.sql`）与默认备份 schema（`hp_pg17_backup`）为兼容性保留不变，同时支持 PG 17 与 18。

## 第一步：自查当前实际引擎

仅修改 `database-type: timescaledb` 不会原地转换已有的原生分区表；迁移前插件会继续运行在原生分区模式。

- **插件内检查（`/hp status`）**：
  - `PostgreSQL <主版本> + TimescaleDB <版本> [pg_trgm ✓]` → 已运行在 TimescaleDB 超表模式，无需迁移。
  - `PostgreSQL <主版本> (原生分区)` → 当前为原生分区（若配置了 `timescaledb` 却回退，会附加 `[timescaledb ✗ | ...]` 与黄色 `⚠` 提示；显式配置 `postgresql` 则无告警）。
- **可选 SQL 自查**：

```sql
-- 1) 已启用扩展（正常应同时返回 timescaledb 与 pg_trgm）
SELECT extname, extversion FROM pg_extension WHERE extname IN ('timescaledb', 'pg_trgm');

-- 2) 检查表类型（'p' = 原生分区表；'r' = 普通表/超表）
SELECT n.nspname AS schema, c.relname, c.relkind
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = current_schema() AND c.relname = 'hp_block';

-- 3) 仅在第 1 条查询返回 timescaledb 时执行，否则跳至第二步安装扩展。
-- hp_block 已是超表时返回 1 行，原生分区表返回 0 行。
SELECT hypertable_name FROM timescaledb_information.hypertables
WHERE hypertable_schema = current_schema() AND hypertable_name = 'hp_block';
```

## 第二步：安装 TimescaleDB

在 PostgreSQL 宿主机安装扩展、将 `timescaledb` 加入 `shared_preload_libraries` 并重启数据库：

- [Windows 安装文档](https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/)
- [Linux 安装文档](https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/)

## 第三步：执行无损迁移

保持同一版本的 `scripts/` 文件成套使用，在仓库根目录执行 `psql`（将示例库名 `hyperprotect` 替换为你的库名）。不打算迁移的原生 PostgreSQL 服可直接继续运行。

1. **备份与回填**：保留独立的 `pg_dump` 备份。用当前插件以 `database-type: postgresql` 启动一次，完成表结构升级与历史回滚状态回填，然后停服并停止其他写入。
2. **检查与准备**（默认模式只读，不移动数据）：
   ```sh
   psql -X -d hyperprotect -f scripts/migrate-timescaledb.psql
   # 确认库名、schema、表前缀以及 9 张原生事件表齐全后执行：
   psql -X -d hyperprotect -v step=prepare -f scripts/migrate-timescaledb.psql
   ```
   要求 9 张原生分区表齐全、回填标记存在，且备份 schema 尚不存在。
3. **初始化空超表**：改配置为 `database-type: timescaledb`，维护模式启动一次创建 9 张超表，然后**停服**。复制期间禁止其他写入、DDL 或并发迁移。
4. **复制与逐条校验**：
   ```sh
   psql -X -d hyperprotect -v step=copy -f scripts/migrate-timescaledb.psql
   ```
   逐分区按 `(time, rowid)` 与内容核对每条源记录，冲突绝不覆盖目标。支持的版本会在事务内开启 Chunk Skipping 并按表修复缺失列统计（不重写数据）。若迁移角色受行级安全策略（RLS）过滤会直接报错，请使用有权读取全量数据的角色。
5. **验收与可选清理**：开服检查 `/hp status` 显示 TimescaleDB + `[pg_trgm ✓]`，并用 `/hp lookup` 抽查迁移前记录。备份 schema 默认保留；确认无误后如需删除，再次停服并停掉其他写入/清理任务，再执行：
   ```sh
   psql -X -d hyperprotect -v step=drop_verified_backup -f scripts/migrate-timescaledb.psql
   ```
   清理在 `READ COMMITTED` 下锁定目标表并重新逐条核对后再删除（允许目标端正常新增记录；存在意外对象或外部依赖会整体回滚，**严禁改用 `CASCADE`**）。大库请预留停机时间。

### 参数、中断恢复与独立 SQL 用法

- **自定义目标**：检查与 `prepare` 传 `-v schema=<模式名> -v prefix=<前缀>`（`copy` 直接读清单）。自定义备份名时，每步均传同一 `-v backup=<名称>`。
- **会话约束**：严禁加 `-1`（单事务模式），严禁与其他写入、清理或迁移并发。
- **中断处理**：中断后直接重跑 `step=copy` 即可续传。若放弃续传且压缩任务仍暂停，执行 `-v step=restore_jobs` 恢复原调度（不代表迁移完成）。
- **独立 SQL 替代方案**（勿与上方封装脚本混跑）：依次执行 [Step 1（准备）](migrate-pg17-to-timescaledb-step1-prepare.sql) → 启动/停服建空超表 → 自动提交会话 `psql -X -v ON_ERROR_STOP=1`（不加 `-1`）执行 [Step 2（复制）](migrate-pg17-to-timescaledb-step2-copy.sql) → 可选 [Step 3（清理）](migrate-pg17-to-timescaledb-step3-cleanup.sql)，三份脚本顶部参数须一致。
- **旧版备份提示**：若曾运行未生成迁移清单（`migration_sources` / `migration_jobs`）的旧版 Step 1，请保留备份并在独立恢复库演练，勿混用脚本版本或伪造清单。

## PostgreSQL 18+ 可选低峰调优

- **认证方式（`scram-sha-256`）**：PG 18 已弃用 MD5 密码（PG 19+ 登录告警）。确保 `postgresql.conf` 为 `password_encryption = 'scram-sha-256'`、`pg_hba.conf` 使用 `scram-sha-256`，升级前轮换旧 MD5 密码。
- **PostgreSQL 18 AIO（`postgresql.conf`，需重启）**：HyperProtect 不自动改集群配置。PG 18+ 默认 `io_method = 'worker'`（带 `liburing` 的 Linux 可选 `io_method = 'io_uring'`）；调优 `io_workers`（PG 18 可配，PG 19+ 自动伸缩）与 `effective_io_concurrency` 可加速压缩块扫描与 `VACUUM`。
- **`pg_upgrade` 后 `pg_trgm` `REINDEX`**：PG 17 → 18 升级若遇排序规则版本不匹配，在低峰对 `hp_chat`、`hp_command`、`hp_sign`（或对应分块/分区）的 `pg_trgm` GIN 索引执行 `REINDEX`。启动时跳过属正常行为，不影响写入。
