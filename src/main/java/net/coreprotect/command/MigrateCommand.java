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
import net.coreprotect.utility.OperationTiming;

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
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                            + Phrase.build(Phrase.MIGRATE_NOT_RUNNING));
                }
                else {
                    MysqlToPostgresMigrator.requestStop();
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                            + Phrase.build(Phrase.MIGRATE_STOP_REQUESTED));
                }
                return;
            case "reset":
                if (MysqlToPostgresMigrator.isRunning()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                            + Phrase.build(Phrase.MIGRATE_RESET_RUNNING, root));
                    return;
                }
                File cp = checkpointFile();
                if (cp.exists() && cp.delete()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                            + Phrase.build(Phrase.MIGRATE_CHECKPOINT_CLEARED));
                }
                else {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                            + Phrase.build(Phrase.MIGRATE_CHECKPOINT_MISSING));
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
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_REQUIRE_POSTGRES));
            return;
        }
        if (ConfigHandler.hikariDataSource == null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_POOL_NOT_READY));
            return;
        }
        if (MysqlToPostgresMigrator.isRunning()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- "
                    + Phrase.build(Phrase.MIGRATE_ALREADY_RUNNING_HINT, root));
            return;
        }
        String mysqlHost = Config.getGlobal().MYSQL_HOST;
        String mysqlDb = Config.getGlobal().MYSQL_DATABASE;
        if (mysqlHost == null || mysqlHost.isBlank() || mysqlDb == null || mysqlDb.isBlank()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_MISSING_MYSQL_CONFIG));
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
        OperationTiming.AsyncTimer timing = OperationTiming.handoff(sender, "/hp migrate");
        MysqlToPostgresMigrator.StartResult result = MysqlToPostgresMigrator.StartResult.FAILED;
        try {
            result = MysqlToPostgresMigrator.tryStartRelativeWindowAsync(options, Chat::console, timing::finish);
        }
        finally {
            if (result != MysqlToPostgresMigrator.StartResult.STARTED) {
                timing.finish();
            }
        }
        switch (result) {
            case STARTED:
                break;
            case ALREADY_RUNNING:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- "
                        + Phrase.build(Phrase.MIGRATE_ALREADY_RUNNING));
                return;
            case MAINTENANCE_BUSY:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW
                        + "- Another maintenance task (such as cleanup) is running. Wait for it to finish before running " + root + " migrate start.");
                return;
            default:
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- Migration failed to start: "
                        + MysqlToPostgresMigrator.snapshot().lastError());
                return;
        }
        String rangeText = parsed.minEpochSeconds() > 0L
                ? Phrase.build(Phrase.MIGRATE_RANGE_SINCE, Long.toString(Math.max(0, System.currentTimeMillis() / 1000L - parsed.minEpochSeconds())))
                : Phrase.build(Phrase.MIGRATE_RANGE_ALL);
        String filterText = parsed.filterMode() == FilterMode.CLEAN
                ? Phrase.build(Phrase.MIGRATE_FILTER_CLEAN)
                : Phrase.build(Phrase.MIGRATE_FILTER_NONE);
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.GREEN + "- "
                + Phrase.build(Phrase.MIGRATE_STARTED));
        Chat.sendMessage(sender, Color.GREY + Phrase.build(Phrase.MIGRATE_STARTED_SOURCE,
                Color.WHITE + mysqlHost + "/" + mysqlDb + Color.GREY,
                Color.WHITE + parsed.sourcePrefix() + Color.GREY,
                Color.WHITE + rangeText));
        Chat.sendMessage(sender, Color.GREY + Phrase.build(Phrase.MIGRATE_STARTED_FILTER,
                Color.WHITE + filterText + Color.GREY,
                Color.AQUA + root + " migrate status"));
        if (parsed.nonPlayerRetainSeconds() > 0L) {
            Chat.sendMessage(sender, Color.GREY + "  Non-player block retention: " + Color.WHITE + parsed.nonPlayerRetainText()
                    + Color.GREY + " (# actors only; cutoff is pinned in the checkpoint across resumes)");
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
                    return StartArgs.failure(Phrase.build(Phrase.MIGRATE_INVALID_PREFIX, val), false);
                }
            }
            else if (lower.startsWith("t:") || lower.startsWith("time:")) {
                long[] range = TimeParser.parseTime(new String[] { "migrate", raw });
                if (range == null || range.length == 0 || range[0] <= 0L) {
                    return StartArgs.failure(Phrase.build(Phrase.MIGRATE_INVALID_TIME, raw), false);
                }
                minEpochSeconds = range[0];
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
                    return StartArgs.failure(Phrase.build(Phrase.MIGRATE_INVALID_FILTER), false);
                }
            }
            else {
                return StartArgs.failure(Phrase.build(Phrase.MIGRATE_UNKNOWN_PARAM, raw), true);
            }
        }
        return new StartArgs(sourcePrefix, minEpochSeconds, filterMode, nonPlayerRetainSeconds, nonPlayerRetainText, null, false);
    }

    private static void sendStatus(CommandSender sender) {
        ProgressSnapshot snap = MysqlToPostgresMigrator.snapshot();
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.ROOT);
        String state;
        if (snap.running()) {
            state = snap.cancelled()
                    ? Color.YELLOW + Phrase.build(Phrase.MIGRATE_STATE_STOPPING)
                    : Color.GREEN + Phrase.build(Phrase.MIGRATE_STATE_RUNNING);
        }
        else if (snap.lastError() != null) {
            state = Color.RED + Phrase.build(Phrase.MIGRATE_STATE_FAILED, snap.lastError());
        }
        else if (snap.completed()) {
            state = Color.GREEN + Phrase.build(Phrase.MIGRATE_STATE_COMPLETED);
        }
        else if (snap.cancelled()) {
            state = Color.YELLOW + Phrase.build(Phrase.MIGRATE_STATE_PAUSED);
        }
        else {
            state = Color.GREY + Phrase.build(Phrase.MIGRATE_STATE_NOT_STARTED);
        }
        String tablePart = (snap.currentTable() != null && !snap.currentTable().isEmpty())
                ? Color.GREY + Phrase.build(Phrase.MIGRATE_STATUS_TABLE, Color.WHITE + snap.currentTable())
                : "";
        Chat.sendMessage(sender, Color.DARK_AQUA + Phrase.build(Phrase.MIGRATE_STATUS_LINE, state, tablePart));
        if (snap.migratedRows() > 0L || snap.skippedRows() > 0L || snap.running()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + Phrase.build(Phrase.MIGRATE_PROGRESS_LINE,
                    Color.WHITE + nf.format(snap.migratedRows()) + Color.GREY,
                    Color.WHITE + nf.format(snap.skippedRows()) + Color.GREY,
                    Color.WHITE + nf.format(snap.rowsPerSecond())));
        }
    }

    private static void sendUsage(CommandSender sender, String root) {
        Chat.sendMessage(sender, Color.WHITE + "----- " + Color.DARK_AQUA
                + Phrase.build(Phrase.MIGRATE_USAGE_HEADER)
                + Color.WHITE + " -----");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate start " + Color.GREY + "[prefix:co_] [t:90d] [filter:clean|none] [non-player-retain:30d]");
        Chat.sendMessage(sender, Color.GREY + "  " + Phrase.build(Phrase.MIGRATE_USAGE_START_DESC));
        Chat.sendMessage(sender, Color.GREY + "  non-player-retain: skip # block records older than the retention window (other tables unaffected)");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate status " + Color.GREY + "- " + Phrase.build(Phrase.MIGRATE_USAGE_STATUS_DESC));
        Chat.sendMessage(sender, Color.AQUA + root + " migrate stop   " + Color.GREY + "- " + Phrase.build(Phrase.MIGRATE_USAGE_STOP_DESC));
        Chat.sendMessage(sender, Color.AQUA + root + " migrate reset  " + Color.GREY + "- " + Phrase.build(Phrase.MIGRATE_USAGE_RESET_DESC));
    }

    private static File checkpointFile() {
        CoreProtect instance = CoreProtect.getInstance();
        if (instance != null && instance.getDataFolder() != null) {
            return new File(instance.getDataFolder(), CHECKPOINT_FILENAME);
        }
        return new File(CHECKPOINT_FILENAME);
    }
}
