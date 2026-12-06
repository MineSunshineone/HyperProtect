# 定期清理历史记录

HyperProtect 的 `scheduled-cleanup` 可以只清理特定来源的过期记录，无需对整个数据库执行 `/hp purge`。默认关闭。已有 `config.yml` 没有这一段也不会启用，旧 `auto-purge` 的值不会自动转换为清理规则。

## 示例：只清理超过 7 天的自然或机器方块记录

把下面的配置放在全局 `config.yml` 顶层。先保持 `enabled: false`，执行 `/hp reload` 并检查规则。确认范围和备份后，再打开总开关并重载。

```yaml
scheduled-cleanup:
  enabled: false
  time: "04:00"
  timezone: "Asia/Shanghai"
  catchup-delay-seconds: 60
  batch-size: 5000
  batch-pause-ms: 150
  max-duration-minutes: 90
  skip-compressed-chunks: true
  rules:
    - name: non-player-blocks
      enabled: true
      tables: [block]
      retain: 7d
      actor-mode: non-player
      actors: []
      exclude-actors: ["#tnt"]
      worlds: []
```

此例只选 `block` 表里名称以 `#` 开头的来源，并保护 `#tnt`。因此旧 `#water`、`#fire` 记录可以被删，真人方块记录、聊天、指令、登录记录均不受此例影响。**这个保护范围由规则决定：其他规则若使用 `all`，仍可能删除真人历史。** 删除后的记录不能再用来查询或回滚。

## 规则怎么写

- `name`：不含空格的唯一规则名。`enabled: false` 跳过该规则。
- `tables`：只能用不带数据库前缀的事件表名：`block`、`container`、`entity_container`、`item`、`entity_interaction`、`sign`、`chat`、`command`、`session`。
- `retain`：保留最近多久的数据，只匹配比截止时间更早的记录。格式为正整数加单位；例如 `12h`、`7d`、`4w`、`6mo`。`mo` 按 30 天计算，不是自然月。
- `actor-mode: non-player` 只匹配已知的 `#` 来源。`only` 只匹配 `actors` 中的名称；`all` 不按来源筛选。`exclude-actors` 从**本规则**的范围中排除例外，不能保护其他规则。
- `actors` 和 `exclude-actors` 中的名称不区分大小写；可写精确名或以 `*` 结尾的前缀，如 `"#hopper*"`。以 `#` 开头的值要加引号，否则 YAML 会把它当注释。
- `worlds` 填大小写完全一致的世界名；`[]` 表示不限世界。坏规则会单独跳过并记录警告，不会自动退化为全表删除。

## 调度、限流与 TimescaleDB

`time` 是 `timezone` 时区的每日触发时间，使用带引号的 24 小时制 `HH:mm`。`catchup-delay-seconds` 是错过当日计划后的补跑延迟，设为 `0` 不补跑。`batch-size` 限制逐行删除的单批行数，`batch-pause-ms` 是批间暂停毫秒数，`max-duration-minutes` 是单次运行的时间预算。

TimescaleDB 建议保持 `skip-compressed-chunks: true`：按来源或世界删行时不碰已压缩的冷块。若热窗太短，数据刚到删除年龄就可能已经压缩，之后会一直跳过。例如保留 `7d` 时可将顶层 `timescaledb-hot-window` 设为 `8d` 或更长，为错过计划和分批处理留出时间。**压缩不等于删除，调大热窗也不会自动清除已有冷数据。将 `skip-compressed-chunks` 改为 `false` 允许逐行处理冷块，可能触发昂贵的解压重写。**

仅无限制的 `all` 规则可整块删除 `chat`、`command`、`session`；其他表按批删除以保护活体实体及回滚状态。`/hp status` 统计已提交的逐行删除数，整块删除另外按块计数，不估算行数。清理期间写入日志继续，但查询、回滚、重载或其他维护操作可能提示忙；需要时先执行 `cleanup stop`。只读演练不独占查询。

## 管理命令

| 命令 | 用途 |
| --- | --- |
| `/hp cleanup status` | 查看计划、规则和最近运行结果 |
| `/hp cleanup dryrun non-player-blocks` | 只读检查指定规则的匹配范围，不删除记录 |
| `/hp cleanup run non-player-blocks` | 立即在后台执行指定规则，真正删除记录 |
| `/hp cleanup stop` | 请求停止当前任务；已提交的批次不会撤销 |

`enabled` 总开关只控制自动调度；手动 `run` 即使调度关闭也会真正删除数据。`dryrun` 和 `run` 省略规则名时针对所有启用的规则。管理权限为 `coreprotect.cleanup`，也兼容 `coreprotect.purge`。

迁移时若只想过滤旧的非真人方块历史，而不是删除源库数据，可用 `/hp migrate start prefix:co_ filter:none non-player-retain:7d`。此项只过滤 `block`，不改变其他表的保留策略。它按来源与年龄筛选历史，不重写 `entity_spawn` 等关联表；需要完整保留历史关联时请勿添加该参数。
