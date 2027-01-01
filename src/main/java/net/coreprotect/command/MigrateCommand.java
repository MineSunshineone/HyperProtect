package net.coreprotect.command;

import java.io.File;
import java.text.NumberFormat;
import java.util.Locale;

import org.bukkit.command.CommandSender;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.FilterMode;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.Options;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.ProgressSnapshot;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.OperationTiming;

/**
 * {@code /hp migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none]}
 *
 * <p>Streams legacy CoreProtect MySQL records into the active HyperProtect PostgreSQL / TimescaleDB
 * database with SHA-256 metadata deduplication, optional noise filtering, and checkpoint resume.
 */
public final class MigrateCommand {

    private static final String CHECKPOINT_FILENAME = "migrate-checkpoint.properties";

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

    private record MysqlSource(String host, String database) {}

    private static final class StartArgsState {
        String sourcePrefix = "co_";
        long minEpochSeconds = 0L;
        FilterMode filterMode = FilterMode.CLEAN;
    }

    private static void handleStart(CommandSender sender, String root, String[] args) {
        MysqlSource source = resolveValidatedMysqlSource(sender, root);
        if (source == null) {
            return;
        }

        StartArgsState parsedArgs = parseStartArgs(sender, root, args);
        if (parsedArgs == null) {
            return;
        }

        Options options = new Options(parsedArgs.sourcePrefix, parsedArgs.minEpochSeconds,
                parsedArgs.filterMode, 5_000, checkpointFile());
        OperationTiming.AsyncTimer timing = OperationTiming.handoff(sender, "/hp migrate");
        boolean started = false;
        try {
            started = MysqlToPostgresMigrator.startRelativeWindowAsync(options, Chat::console, timing::finish);
        }
        finally {
            if (!started) {
                timing.finish();
            }
        }
        if (!started) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- "
                    + Phrase.build(Phrase.MIGRATE_ALREADY_RUNNING));
            return;
        }
        sendStartedSummary(sender, root, source, parsedArgs);
    }

    private static MysqlSource resolveValidatedMysqlSource(CommandSender sender, String root) {
        if (ConfigHandler.databaseType == null || !ConfigHandler.databaseType.isPostgreSQL()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_REQUIRE_POSTGRES));
            return null;
        }
        if (ConfigHandler.databaseSnapshot().write() == null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_POOL_NOT_READY));
            return null;
        }
        if (MysqlToPostgresMigrator.isRunning()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- "
                    + Phrase.build(Phrase.MIGRATE_ALREADY_RUNNING_HINT, root));
            return null;
        }
        String mysqlHost = Config.getGlobal().MYSQL_HOST;
        String mysqlDb = Config.getGlobal().MYSQL_DATABASE;
        if (mysqlHost == null || mysqlHost.isBlank() || mysqlDb == null || mysqlDb.isBlank()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_MISSING_MYSQL_CONFIG));
            return null;
        }
        return new MysqlSource(mysqlHost, mysqlDb);
    }

    private static StartArgsState parseStartArgs(CommandSender sender, String root, String[] args) {
        StartArgsState state = new StartArgsState();
        for (int i = 2; i < args.length; i++) {
            String raw = args[i];
            if (raw == null || raw.isBlank()) {
                continue;
            }
            if (!applyStartArgument(sender, root, raw, state)) {
                return null;
            }
        }
        return state;
    }

    private static boolean applyStartArgument(CommandSender sender, String root, String raw, StartArgsState state) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("prefix:") || lower.startsWith("p:")) {
            return applyPrefixArg(sender, raw, state);
        }
        if (lower.startsWith("t:") || lower.startsWith("time:")) {
            return applyTimeArg(sender, raw, state);
        }
        if (lower.startsWith("filter:") || lower.startsWith("f:")) {
            return applyFilterArg(sender, lower, state);
        }
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                + Phrase.build(Phrase.MIGRATE_UNKNOWN_PARAM, raw));
        sendUsage(sender, root);
        return false;
    }

    private static boolean applyPrefixArg(CommandSender sender, String raw, StartArgsState state) {
        String val = raw.substring(raw.indexOf(':') + 1).trim();
        try {
            state.sourcePrefix = TablePrefix.of(val).raw();
            return true;
        }
        catch (IllegalArgumentException e) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_INVALID_PREFIX, val));
            return false;
        }
    }

    private static boolean applyTimeArg(CommandSender sender, String raw, StartArgsState state) {
        long[] range = TimeParser.parseTime(new String[] { "migrate", raw });
        if (range == null || range.length == 0 || range[0] <= 0L) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                    + Phrase.build(Phrase.MIGRATE_INVALID_TIME, raw));
            return false;
        }
        state.minEpochSeconds = range[0];
        return true;
    }

    private static boolean applyFilterArg(CommandSender sender, String lower, StartArgsState state) {
        String mode = lower.substring(lower.indexOf(':') + 1).trim();
        if ("none".equals(mode) || "all".equals(mode)) {
            state.filterMode = FilterMode.NONE;
            return true;
        }
        if ("clean".equals(mode)) {
            state.filterMode = FilterMode.CLEAN;
            return true;
        }
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- "
                + Phrase.build(Phrase.MIGRATE_INVALID_FILTER));
        return false;
    }

    private static void sendStartedSummary(CommandSender sender, String root, MysqlSource source, StartArgsState state) {
        String rangeText = state.minEpochSeconds > 0L
                ? Phrase.build(Phrase.MIGRATE_RANGE_SINCE, Long.toString(Math.max(0, System.currentTimeMillis() / 1000L - state.minEpochSeconds)))
                : Phrase.build(Phrase.MIGRATE_RANGE_ALL);
        String filterText = state.filterMode == FilterMode.CLEAN
                ? Phrase.build(Phrase.MIGRATE_FILTER_CLEAN)
                : Phrase.build(Phrase.MIGRATE_FILTER_NONE);
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.GREEN + "- "
                + Phrase.build(Phrase.MIGRATE_STARTED));
        Chat.sendMessage(sender, Color.GREY + Phrase.build(Phrase.MIGRATE_STARTED_SOURCE,
                Color.WHITE + source.host() + "/" + source.database() + Color.GREY,
                Color.WHITE + state.sourcePrefix + Color.GREY,
                Color.WHITE + rangeText));
        Chat.sendMessage(sender, Color.GREY + Phrase.build(Phrase.MIGRATE_STARTED_FILTER,
                Color.WHITE + filterText + Color.GREY,
                Color.AQUA + root + " migrate status"));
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
        Chat.sendMessage(sender, Color.AQUA + root + " migrate start " + Color.GREY + "[prefix:co_] [t:90d] [filter:clean|none]");
        Chat.sendMessage(sender, Color.GREY + "  " + Phrase.build(Phrase.MIGRATE_USAGE_START_DESC));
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
