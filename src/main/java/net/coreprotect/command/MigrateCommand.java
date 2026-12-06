package net.coreprotect.command;

import java.io.File;
import java.text.NumberFormat;
import java.time.Duration;
import java.util.Locale;

import org.bukkit.command.CommandSender;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.cleanup.CleanupSettings;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.FilterMode;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.Options;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.ProgressSnapshot;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

/**
 * {@code /hp migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none] [non-player-retain:30d]}
 *
 * <p>Streams legacy CoreProtect MySQL records into the active HyperProtect PostgreSQL / TimescaleDB
 * database with SHA-256 metadata deduplication, optional noise filtering, and checkpoint resume.
 * {@code non-player-retain} additionally limits non-player ({@code #}) block records to a recent window;
 * existing parameters keep their original meaning.
 */
public final class MigrateCommand {

    private static final String CHECKPOINT_FILENAME = "migrate-checkpoint.properties";
    static final String NON_PLAYER_RETAIN_KEY = "non-player-retain:";

    private MigrateCommand() {
    }

    public static void runCommand(CommandSender sender, String label, boolean permission, String[] args) {
        if (!permission) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String root = "/" + (label == null || label.isBlank() ? "hp" : label);
        if (args == null || args.length < 2) {
            sendUsage(sender, root);
            return;
        }

        String action = args[1].toLowerCase(Locale.ROOT);
        switch (action) {
            case "status":
                sendStatus(sender);
                return;
            case "stop":
                if (!MysqlToPostgresMigrator.isRunning()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 当前没有运行中的迁移任务。");
                }
                else {
                    MysqlToPostgresMigrator.requestStop();
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 已请求暂停迁移，当前批次写完后将保存断点并退出。");
                }
                return;
            case "reset":
                if (MysqlToPostgresMigrator.isRunning()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 请先执行 " + root + " migrate stop 暂停迁移后再重置断点。");
                    return;
                }
                File cp = checkpointFile();
                if (cp.exists() && cp.delete()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 已清除迁移断点记录。");
                }
                else {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 没有需要清除的断点记录。");
                }
                return;
            case "start":
                handleStart(sender, root, args);
                return;
            default:
                sendUsage(sender, root);
        }
    }

    private static void handleStart(CommandSender sender, String root, String[] args) {
        if (ConfigHandler.databaseType == null || !ConfigHandler.databaseType.isPostgreSQL()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED
                    + "- 目标数据库必须是 PostgreSQL 或 TimescaleDB（请先在 config.yml 配置 database-type: timescaledb 或 postgresql 并配置好 mysql-* 源库信息）。");
            return;
        }
        if (ConfigHandler.hikariDataSource == null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 目标数据库连接池尚未就绪。");
            return;
        }
        if (MysqlToPostgresMigrator.isRunning()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- 迁移任务已在后台运行，输入 " + root + " migrate status 查看进度。");
            return;
        }
        String mysqlHost = Config.getGlobal().MYSQL_HOST;
        String mysqlDb = Config.getGlobal().MYSQL_DATABASE;
        if (mysqlHost == null || mysqlHost.isBlank() || mysqlDb == null || mysqlDb.isBlank()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 请先在 config.yml 中填写旧版 COI 的 mysql-host / mysql-database / mysql-username / mysql-password。");
            return;
        }

        StartArgs parsed = parseStartArgs(args);
        if (parsed.error() != null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- " + parsed.error());
            if (parsed.showUsage()) {
                sendUsage(sender, root);
            }
            return;
        }

        Options options = new Options(parsed.sourcePrefix(), parsed.minEpochSeconds(), parsed.filterMode(), 5_000,
                checkpointFile(), parsed.nonPlayerRetainSeconds());
        MysqlToPostgresMigrator.StartResult result = MysqlToPostgresMigrator.tryStartAsync(options, Chat::console);
        switch (result) {
            case STARTED:
                break;
            case ALREADY_RUNNING:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- 迁移任务已在运行中。");
                return;
            case MAINTENANCE_BUSY:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW
                        + "- 当前有其他维护任务（如数据清理）正在运行，迁移未启动。请等待其结束后再执行 " + root + " migrate start。");
                return;
            default:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 迁移任务启动失败："
                        + MysqlToPostgresMigrator.snapshot().lastError());
                return;
        }
        String rangeText = parsed.minEpochSeconds() > 0L ? "限定起始时间戳 >= " + parsed.minEpochSeconds() : "全部历史";
        String filterText = parsed.filterMode() == FilterMode.CLEAN ? "clean（跳过漏斗/树叶/水流/聊天等噪音）" : "none（不启用 clean 过滤）";
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.GREEN + "- 已在后台启动 MySQL → PostgreSQL 迁移任务：");
        Chat.sendMessage(sender, Color.GREY + "  源库: " + Color.WHITE + mysqlHost + "/" + mysqlDb + " (前缀 " + parsed.sourcePrefix() + ")  "
                + Color.GREY + "范围: " + Color.WHITE + rangeText);
        Chat.sendMessage(sender, Color.GREY + "  过滤: " + Color.WHITE + filterText + "  "
                + Color.GREY + "查看进度: " + Color.AQUA + root + " migrate status");
        if (parsed.nonPlayerRetainSeconds() > 0L) {
            Chat.sendMessage(sender, Color.GREY + "  block 表非玩家记录: " + Color.WHITE + "仅保留最近 " + parsed.nonPlayerRetainText()
                    + Color.GREY + "（# 开头的非玩家来源，断点续传沿用首次启动时的截止时间）");
        }
    }

    /** Parsed {@code migrate start} arguments; {@code error != null} means the command must not start. */
    record StartArgs(
            String sourcePrefix,
            long minEpochSeconds,
            FilterMode filterMode,
            long nonPlayerRetainSeconds,
            String nonPlayerRetainText,
            String error,
            boolean showUsage) {

        static StartArgs failure(String error, boolean showUsage) {
            return new StartArgs(null, 0L, null, 0L, null, error, showUsage);
        }
    }

    static StartArgs parseStartArgs(String[] args) {
        String sourcePrefix = "co_";
        long minEpochSeconds = 0L;
        FilterMode filterMode = FilterMode.CLEAN;
        long nonPlayerRetainSeconds = 0L;
        String nonPlayerRetainText = null;

        for (int i = 2; args != null && i < args.length; i++) {
            String raw = args[i];
            if (raw == null || raw.isBlank()) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            if (lower.startsWith(NON_PLAYER_RETAIN_KEY)) {
                String val = raw.substring(NON_PLAYER_RETAIN_KEY.length()).trim();
                Duration retain;
                try {
                    retain = CleanupSettings.parseRetention(val);
                }
                catch (IllegalArgumentException e) {
                    return StartArgs.failure("无法识别的 non-player-retain：" + val
                            + (e.getMessage() == null ? "" : "（" + e.getMessage() + "）") + "（示例：non-player-retain:30d）", false);
                }
                nonPlayerRetainSeconds = retain.getSeconds();
                nonPlayerRetainText = val;
            }
            else if (lower.startsWith("prefix:") || lower.startsWith("p:")) {
                String val = raw.substring(raw.indexOf(':') + 1).trim();
                try {
                    sourcePrefix = TablePrefix.of(val).raw();
                }
                catch (IllegalArgumentException e) {
                    return StartArgs.failure("无效的源表前缀：" + val, false);
                }
            }
            else if (lower.startsWith("t:") || lower.startsWith("time:")) {
                long duration = TimeParser.parseDurationSeconds(raw.substring(raw.indexOf(':') + 1));
                if (duration <= 0L) {
                    return StartArgs.failure("无法识别的时间范围：" + raw + "（示例：t:90d、t:180d）", false);
                }
                minEpochSeconds = Math.max(0L, java.time.Instant.now().getEpochSecond() - duration);
            }
            else if (lower.startsWith("filter:") || lower.startsWith("f:")) {
                String mode = lower.substring(lower.indexOf(':') + 1).trim();
                if ("none".equals(mode) || "all".equals(mode)) {
                    filterMode = FilterMode.NONE;
                }
                else if ("clean".equals(mode)) {
                    filterMode = FilterMode.CLEAN;
                }
                else {
                    return StartArgs.failure("filter 仅支持 clean 或 none。", false);
                }
            }
            else {
                return StartArgs.failure("未知参数：" + raw, true);
            }
        }
        return new StartArgs(sourcePrefix, minEpochSeconds, filterMode, nonPlayerRetainSeconds, nonPlayerRetainText, null, false);
    }

    private static void sendStatus(CommandSender sender) {
        ProgressSnapshot snap = MysqlToPostgresMigrator.snapshot();
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.ROOT);
        String state;
        if (snap.running()) {
            state = snap.cancelled() ? Color.YELLOW + "正在暂停..." : Color.GREEN + "运行中";
        }
        else if (snap.lastError() != null) {
            state = Color.RED + "失败（" + snap.lastError() + "）";
        }
        else if (snap.completed()) {
            state = Color.GREEN + "已完成";
        }
        else if (snap.cancelled()) {
            state = Color.YELLOW + "已暂停（可断点续传）";
        }
        else {
            state = Color.GREY + "未启动";
        }
        Chat.sendMessage(sender, Color.DARK_AQUA + "迁移状态  " + state
                + (snap.currentTable() != null && !snap.currentTable().isEmpty() ? Color.GREY + "  当前表 " + Color.WHITE + snap.currentTable() : ""));
        if (snap.migratedRows() > 0L || snap.skippedRows() > 0L || snap.running()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "迁移进度  "
                    + Color.GREY + "已迁 " + Color.WHITE + nf.format(snap.migratedRows())
                    + Color.GREY + "  过滤 " + Color.WHITE + nf.format(snap.skippedRows())
                    + Color.GREY + "  速率 " + Color.WHITE + nf.format(snap.rowsPerSecond()) + "/s");
        }
    }

    private static void sendUsage(CommandSender sender, String root) {
        Chat.sendMessage(sender, Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect 旧版 COI MySQL 迁移" + Color.WHITE + " -----");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate start " + Color.GREY + "[prefix:co_] [t:90d] [filter:clean|none] [non-player-retain:30d]");
        Chat.sendMessage(sender, Color.GREY + "  从 config.yml 的 mysql-* 源库流式迁移到当前 PostgreSQL/TimescaleDB（支持断点续传与 NBT 去重）");
        Chat.sendMessage(sender, Color.GREY + "  non-player-retain: 仅跳过 block 表中早于保留期的 # 来源记录；不影响其他表（续传须沿用同一保留期）");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate status " + Color.GREY + "- 查看迁移实时进度");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate stop   " + Color.GREY + "- 安全暂停并保存断点");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate reset  " + Color.GREY + "- 清除断点从头开始");
    }

    private static File checkpointFile() {
        CoreProtect instance = CoreProtect.getInstance();
        if (instance != null && instance.getDataFolder() != null) {
            return new File(instance.getDataFolder(), CHECKPOINT_FILENAME);
        }
        return new File(CHECKPOINT_FILENAME);
    }
}
