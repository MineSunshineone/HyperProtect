package top.minesunshineone.hyperprotect.cleanup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.services.CoreProtectRuntime;
import java.util.logging.Logger;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;

/** One daemon owns the timer and the JDBC work. The server thread only submits or signals. */
public final class CleanupService {
    private static final Logger LOG = Logger.getLogger("HyperProtect");
    private static ScheduledThreadPoolExecutor executor;
    private static ScheduledFuture<?> timer;
    private static CleanupSettings settings = CleanupSettings.DISABLED;
    private static ZonedDateTime next;
    private static LocalDate lastScheduled;
    private static Path marker;
    private static Job active;
    private static List<String> last = List.of();
    private static long generation;

    private CleanupService() {}

    public static synchronized void start() {
        if (executor != null) return;
        marker = Path.of(ConfigHandler.path, "scheduled-cleanup.date");
        lastScheduled = null;
        last = List.of();
        ConfigHandler.autoPurgeRowsPurged.set(0L);
        if (Files.exists(marker)) {
            try {
                lastScheduled = LocalDate.parse(Files.readString(marker).strip());
            } catch (Exception ex) {
                // A damaged marker is not a reason to repeat destructive work today.
                lastScheduled = LocalDate.now(Config.getGlobal().SCHEDULED_CLEANUP.timezone());
                LOG.warning("无法读取 " + marker + "，跳过今天的自动补跑：" + ex.getMessage());
            }
        }
        executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "HyperProtect-ScheduledCleanup");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        reload();
    }

    public static synchronized void reload() {
        if (executor == null) return;
        settings = Config.getGlobal().SCHEDULED_CLEANUP;
        if (active != null) active.cancel();
        schedule(true);
        if (next != null) {
            LOG.info("scheduled-cleanup 下次执行：" + next);
            if (ConfigHandler.databaseType.isTimescaleDB()) LOG.info(hotWindow());
        }
    }

    static ZonedDateTime nextRun(Instant instant, CleanupSettings s, LocalDate lastDate, boolean catchup) {
        ZonedDateTime now = instant.atZone(s.timezone());
        LocalDate date = now.toLocalDate();
        ZonedDateTime today = date.atTime(s.time()).atZone(s.timezone());
        ZonedDateTime tomorrow = date.plusDays(1).atTime(s.time()).atZone(s.timezone());
        if (!date.equals(lastDate)) {
            if (!now.isAfter(today)) return today;
            if (catchup && s.catchupDelaySeconds() > 0) {
                ZonedDateTime delayed = now.plusSeconds(s.catchupDelaySeconds());
                if (delayed.toLocalDate().equals(date)) return delayed;
            }
        }
        return tomorrow;
    }

    private static void schedule(boolean catchup) {
        long version = ++generation;
        if (timer != null) timer.cancel(false);
        timer = null;
        next = null;
        if (!settings.enabled() || settings.rules().isEmpty()) return;
        Instant now = Instant.now();
        next = nextRun(now, settings, lastScheduled, catchup);
        timer = executor.schedule(() -> tick(version), Math.max(1, Duration.between(now, next).toMillis() + 1), TimeUnit.MILLISECONDS);
    }

    private static synchronized void tick(long version) {
        if (executor == null || version != generation) return;
        LocalDate date = LocalDate.now(settings.timezone());
        // A delayed timer (machine suspended or a manual run in progress) must not claim a different day.
        if (date.equals(next.toLocalDate()) && !date.equals(lastScheduled)) {
            lastScheduled = date;
            try {
                Path tmp = marker.resolveSibling(marker.getFileName() + ".tmp");
                Files.writeString(tmp, date.toString());
                Files.move(tmp, marker, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                String result = submit(null, false, LOG::info);
                LOG.info(result);
                if (active == null) last = List.of(date + " " + result);
            } catch (IOException ex) {
                last = List.of("写入运行日期失败，未执行自动清理：" + ex.getMessage());
                LOG.warning(last.getFirst());
            }
        }
        schedule(false);
    }

    public static synchronized String submit(String name, boolean dryRun, java.util.function.Consumer<String> feedback) {
        if (executor == null) return "清理服务尚未启动或正在关闭。";
        if (active != null) return "清理任务正在运行。";
        List<CleanupRule> rules = settings.rules().stream().filter(r -> name == null || r.name().equalsIgnoreCase(name)).toList();
        if (rules.isEmpty()) return "没有匹配的已启用清理规则。";
        if (!MaintenanceGate.tryAcquire("cleanup")) return "已有维护任务（purge、迁移或清理），本次跳过。";
        Job job = new Job(settings, rules, dryRun, feedback);
        active = job;
        try {
            executor.execute(job);
        } catch (RuntimeException | Error ex) {
            active = null;
            MaintenanceGate.release("cleanup");
            throw ex;
        }
        return dryRun ? "已提交只读演练。" : "已提交后台清理。";
    }

    public static synchronized String stop() {
        if (active == null) return "当前没有清理任务。";
        active.cancel();
        return "已请求停止，当前批次结束后退出。";
    }

    public static void shutdown() {
        ScheduledThreadPoolExecutor pool;
        synchronized (CleanupService.class) {
            if (executor == null) return;
            pool = executor;
            executor = null;
            generation++;
            if (timer != null) timer.cancel(false);
            next = null;
            if (active != null) active.cancel();
            pool.shutdown(); // let queued jobs release their claim, even when cancelled before the first batch
        }
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) LOG.info("等待清理事务结束；数据库关闭流程将等待后台维护锁释放。");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String hotWindow() {
        int seconds = Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS;
        return "timescaledb-hot-window=" + (seconds > 0 ? seconds + "s" : "auto") + "；跳过压缩块=" + settings.skipCompressedChunks()
                + "。按来源或世界清理时，建议热窗略长于保留期（如 7d 配 8d）。";
    }

    public static synchronized List<String> status() {
        List<String> lines = new ArrayList<>();
        lines.add("自动清理：" + (settings.enabled() ? "开启" : "关闭") + "；下次：" + (next == null ? "无" : next)
                + "；任务：" + (active == null ? "空闲" : "运行中"));
        for (CleanupRule r : settings.rules()) {
            lines.add(r.name() + "：" + r.tables() + " 保留 " + r.retain() + " 来源=" + r.actorMode() + r.actors()
                    + " 例外=" + r.excludeActors() + " 世界=" + (r.worlds().isEmpty() ? "全部" : r.worlds()));
        }
        if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isTimescaleDB()) lines.add(hotWindow());
        lines.addAll(last.isEmpty() ? List.of("尚无运行结果。") : last);
        return lines;
    }

    private static final class Job implements Runnable, CleanupEngine.Control {
        private static final int MAX_RECONNECTS_PER_RULE = 2;
        private static final long RECONNECT_PAUSE_MS = 2_000L;
        final CleanupSettings config;
        final List<CleanupRule> rules;
        final boolean dry;
        final java.util.function.Consumer<String> feedback;
        final long start = System.nanoTime();
        final long budget;
        volatile boolean cancelled;
        long rows;
        long compressed;
        long busy;

        Job(CleanupSettings config, List<CleanupRule> rules, boolean dry, java.util.function.Consumer<String> feedback) {
            this.config = config;
            this.rules = rules;
            this.dry = dry;
            this.feedback = feedback;
            budget = TimeUnit.MINUTES.toNanos(config.maxDurationMinutes());
        }

        synchronized void cancel() { cancelled = true; notifyAll(); }

        public void check() throws InterruptedException {
            if (cancelled || Thread.currentThread().isInterrupted() || ConfigHandler.shutdownDrainRunning) throw new InterruptedException("收到停止请求");
            if (System.nanoTime() - start >= budget) throw new InterruptedException("达到本次时间上限");
            if (!ConfigHandler.serverRunning || ConfigHandler.converterRunning || ConfigHandler.migrationRunning
                    || Consumer.isPersistenceHalted() || Database.isRelationalLockLost()) {
                throw new InterruptedException("数据库不可写或正在维护");
            }
        }

        public synchronized void pause(long millis) throws InterruptedException {
            check();
            TimeUnit.NANOSECONDS.timedWait(this, Math.min(TimeUnit.MILLISECONDS.toNanos(millis), budget - (System.nanoTime() - start)));
            check();
        }

        @Override
        public void verifyWrite() throws InterruptedException {
            check();
            Database.revalidateRelationalDatabaseLock();
        }

        public void skippedCompressed(long count) { compressed += count; }

        public void skippedBusy(long count) { busy += count; }

        public void committed(long count) {
            rows += count;
            ConfigHandler.autoPurgeRowsPurged.addAndGet(count);
        }

        public void run() {
            List<String> report = new ArrayList<>();
            int attempted = 0;
            boolean claimed = false;
            CoreProtectRuntime.DatabaseReadLease read = null;
            try {
                check();
                if (dry) {
                    read = CoreProtectRuntime.active().tryAcquireDatabaseRead();
                    if (read == null) throw new IllegalStateException("数据库正在维护，本次跳过演练");
                } else {
                    var claim = Consumer.claimBackgroundPurge(false);
                    claimed = claim == Consumer.OperationStartResult.STARTED;
                    if (!claimed) throw new IllegalStateException("数据库忙，本次跳过：" + claim);
                    verifyWrite();
                }
                // A reload may have won the race between submission and the consumer claim.
                if (!config.equals(Config.getGlobal().SCHEDULED_CLEANUP)) throw new InterruptedException("配置已改变");
                DatabaseType type = ConfigHandler.databaseType;
                String prefix = ConfigHandler.prefix;
                // The cleanup may sleep for minutes. Use a dedicated maintenance connection on PostgreSQL
                // (or a dedicated lock connection on MySQL) so we never monopolize the pooled sessions.
                Connection c = openConnection(type);
                try {
                    if (dry && type != null && type.isTimescaleDB()) report.add(hotWindow());
                    long now = Instant.now().getEpochSecond();
                    for (CleanupRule rule : rules) {
                        check();
                        attempted++;
                        compressed = 0;
                        busy = 0;
                        long since = System.nanoTime();
                        long before = rows;
                        long cutoff = now - rule.retain().getSeconds();
                        int reconnects = 0;
                        String outcome;
                        for (;;) {
                            try {
                                outcome = CleanupEngine.run(c, prefix, type, config, rule, cutoff, dry, this);
                                break;
                            } catch (Exception ex) {
                                if (reconnects < MAX_RECONNECTS_PER_RULE && CleanupEngine.isConnectionFailure(ex)) {
                                    reconnects++;
                                    LOG.warning("scheduled-cleanup 连接中断（" + rule.name() + "，第 " + reconnects + "/"
                                            + MAX_RECONNECTS_PER_RULE + " 次重连）：" + ex.getMessage());
                                    closeQuietly(c);
                                    c = null;
                                    pause(RECONNECT_PAUSE_MS);
                                    c = openConnection(type);
                                    continue;
                                }
                                String busyNote = busy > 0 ? "；遇锁跳过 " + busy : "";
                                report.add(rule.name() + "：已提交 " + (rows - before) + " 行，耗时 " + elapsed(since)
                                        + "；已跳过压缩块 " + compressed + busyNote + "；中止：" + ex.getMessage());
                                throw ex;
                            }
                        }
                        String reconnectNote = reconnects > 0 ? "（重连 " + reconnects + " 次，累计提交 " + (rows - before) + " 行）" : "";
                        report.add(outcome + reconnectNote + "；耗时 " + elapsed(since));
                    }
                } finally {
                    closeQuietly(c);
                }
            } catch (Exception ex) {
                report.add("任务未完成：" + ex.getMessage());
                for (var rule : rules.subList(attempted, rules.size())) report.add(rule.name() + "：未执行");
            } finally {
                try {
                    if (claimed) Consumer.releaseBackgroundPurge();
                    if (read != null) read.close();
                } finally {
                    synchronized (CleanupService.class) {
                        last = List.copyOf(report);
                        active = null;
                        MaintenanceGate.release("cleanup");
                    }
                }
            }
            report.forEach(feedback);
        }

        private Connection openConnection(DatabaseType type) throws Exception {
            Connection c = (type != null && type.isPostgreSQL())
                    ? Database.openMaintenanceConnection(false)
                    : Database.openRelationalLockConnection();
            if (c == null) throw new IllegalStateException("无法取得数据库连接");
            c.setNetworkTimeout(Runnable::run, 30_000); // bound a stalled JDBC batch during shutdown
            if (dry) c.setReadOnly(true);
            return c;
        }

        private static void closeQuietly(Connection c) {
            if (c == null) return;
            try { c.close(); } catch (Exception ignored) {}
        }

        private static String elapsed(long since) {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since) + "ms";
        }
    }
}
