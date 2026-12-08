package net.coreprotect.command;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.command.parser.WorldParser;
import net.coreprotect.command.ui.PurgeUi;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiDeliveryMode;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.Database;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.RelationalDatabaseLock;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.VersionUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public class PurgeCommand {

    private static final long CONNECTION_DRAIN_TIMEOUT_MILLIS = 60000L;
    private static final int MYSQL_ONLINE_DELETE_BATCH_SIZE = 10_000;
    private static volatile Thread activePurgeThread;
    private static volatile Statement activePurgeStatement;
    private static volatile boolean shutdownCancellationRequested;

    public static void resetShutdownCancellation() {
        shutdownCancellationRequested = false;
    }

    public static void cancelForShutdown() {
        shutdownCancellationRequested = true;
        Statement statement = activePurgeStatement;
        if (statement != null) {
            try {
                statement.cancel();
            }
            catch (Exception ignored) {
            }
        }

        Thread thread = activePurgeThread;
        if (thread != null) {
            thread.interrupt();
        }
    }

    public static boolean isPurgeWorkerRunning() {
        Thread thread = activePurgeThread;
        return thread != null && thread.isAlive();
    }

    private static void requirePurgeNotCancelled() throws InterruptedException {
        if (shutdownCancellationRequested || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Purge interrupted during shutdown");
        }
    }

    private static PreparedStatement preparePurgeStatement(Connection connection, String query) throws SQLException, InterruptedException {
        requirePurgeNotCancelled();
        return registerPurgeStatement(connection.prepareStatement(query));
    }

    private static Statement createPurgeStatement(Connection connection) throws SQLException, InterruptedException {
        requirePurgeNotCancelled();
        return registerPurgeStatement(connection.createStatement());
    }

    private static <T extends Statement> T registerPurgeStatement(T statement) throws InterruptedException {
        activePurgeStatement = statement;
        try {
            requirePurgeNotCancelled();
            return statement;
        }
        catch (InterruptedException interrupted) {
            try {
                statement.close();
            }
            catch (SQLException closeFailure) {
                interrupted.addSuppressed(closeFailure);
            }
            finally {
                activePurgeStatement = null;
            }
            throw interrupted;
        }
    }

    private static void executePurgeStatement(Connection connection, String query) throws SQLException, InterruptedException {
        try (PreparedStatement statement = preparePurgeStatement(connection, query)) {
            statement.execute();
        }
    }

    private static long executePurgeUpdate(Connection connection, String query) throws SQLException, InterruptedException {
        try (PreparedStatement statement = preparePurgeStatement(connection, query)) {
            return statement.executeUpdate();
        }
        finally {
            activePurgeStatement = null;
        }
    }

    static long countPurgeRows(Connection connection, String table) throws SQLException, InterruptedException {
        try (PreparedStatement statement = preparePurgeStatement(connection, "SELECT COUNT(*) AS count FROM " + table);
                ResultSet results = statement.executeQuery()) {
            return results.next() ? results.getLong("count") : 0;
        }
    }

    private static void reportPurgeFailure(Exception exception) throws Exception {
        if (shutdownCancellationRequested || Thread.currentThread().isInterrupted()) {
            throw exception;
        }
        ErrorReporter.report(exception);
    }

    static String findUnsupportedPurgeArgument(String[] args) {
        if (args == null || args.length <= 1) {
            return null;
        }
        boolean listContinuation = false;
        String emptyList = null; // an include or exclude argument that has no value yet
        boolean hasRadius = false;
        boolean hasWorld = false;
        String coordinateArgument = null;
        String timeRangeArgument = null;
        for (int i = 1; i < args.length; i++) {
            String token = args[i] == null ? "" : args[i].trim();
            if (token.length() == 0) {
                continue;
            }
            String argument = token.toLowerCase(Locale.ROOT);

            if (argument.equals("#optimize")) {
                continue;
            }

            String materialArgument = ParserUtils.normalize(token);
            String listValues = MaterialParser.stripIncludePrefix(materialArgument);
            if (listValues == null) {
                listValues = MaterialParser.stripExcludePrefix(materialArgument);
            }

            if (listValues != null) {
                if (emptyList != null) {
                    return emptyList;
                }
                listContinuation = listValues.isBlank() || listValues.endsWith(",");
                emptyList = hasListValue(listValues) ? null : token;
                continue;
            }

            if (listContinuation && isListValue(materialArgument)) {
                if (materialArgument.isBlank()) {
                    return emptyList == null ? token : emptyList;
                }
                listContinuation = materialArgument.endsWith(",");
                if (hasListValue(materialArgument)) {
                    emptyList = null;
                }
                continue;
            }
            // The radius, world and action parsers read a key such as r: or a: even inside a list
            listContinuation = false;
            if (hasEscapedCharacters(token)) {
                return token;
            }

            int valueStart = argument.indexOf(':') + 1;
            if (valueStart == 0) {
                return token;
            }

            String prefix = argument.substring(0, valueStart);
            String value = argument.substring(valueStart);
            if (value.isEmpty() && i + 1 < args.length) {
                String nextArg = args[++i];
                value = (nextArg == null ? "" : nextArg.trim()).toLowerCase(Locale.ROOT);
                if (hasEscapedCharacters(value) || !value.startsWith("#") && value.indexOf(':') >= 0) {
                    return token;
                }
            }
            if (value.isEmpty()) {
                return token;
            }

            switch (prefix) {
                case "a:":
                case "action:":
                    if (!CommandParser.parseAction(new String[] { "purge", prefix + value }).equals(Collections.singletonList(LookupActions.ENTITY_KILL))) {
                        return token;
                    }
                    break;
                case "t:":
                case "time:":
                    if (!TimeParser.isValidDuration(value)) {
                        return token;
                    }
                    timeRangeArgument = token;
                    break;
                case "r:":
                case "radius:":
                    boolean global = WorldParser.isGlobalKeyword(value);
                    boolean world = global || value.startsWith("#");
                    boolean numeric = global || !world;
                    if (value.equals("#") || world && hasWorld || numeric && hasRadius) {
                        return token;
                    }
                    hasWorld |= world;
                    hasRadius |= numeric;
                    break;
                default:
                    if (LocationParser.stripCoordinatePrefix(prefix) == null || !LocationParser.isValidBlockCoordinates(value)) {
                        return token;
                    }
                    coordinateArgument = token;
                    break;
            }
        }

        if (coordinateArgument != null && (!hasRadius || LocationParser.parseRadius(args, null, new Location(null, 0, 0, 0)) == null)) {
            return coordinateArgument;
        }
        if (timeRangeArgument != null) {
            long[] time = TimeParser.parsePurgeTime(args);
            if (time[0] == time[1] || Math.max(time[0], time[1]) >= System.currentTimeMillis() / 1000L) {
                return timeRangeArgument;
            }
        }

        // An empty list would silently purge without that include or exclude restriction
        return emptyList;
    }

    private static boolean hasListValue(String values) {
        return !values.replace(",", "").isBlank();
    }

    private static boolean hasEscapedCharacters(String value) {
        return value.indexOf('\\') >= 0 || value.indexOf('\'') >= 0;
    }

    private static boolean isListValue(String argument) {
        int separator = argument.indexOf(':');
        return separator < 0 || argument.substring(0, separator).equals("minecraft");
    }

    protected static void runCommand(final CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(final CommandSender player, String label, boolean permission, String[] args) {
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        if (args == null) {
            args = new String[0];
        }
        CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
        args = flagResult.args;
        UiFlag activeFlag = UiContext.current();
        if (activeFlag == UiFlag.DEFAULT && flagResult.flag != UiFlag.DEFAULT) {
            activeFlag = flagResult.flag;
        }

        try (UiContext.Scope ignored = UiContext.push(activeFlag)) {
            if (!permission) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
                return;
            }
            if (args.length <= 1 && player instanceof Player && UiDeliveryMode.resolve(player, activeFlag, false) == UiDeliveryMode.DIALOG) {
                if (PurgeUi.open((Player) player, safeLabel, null)) {
                    return;
                }
            }

            PreparedPurge prepared = validateAndPrepare(player, safeLabel, permission, args, null);
            if (prepared == null) {
                return;
            }

            if (player instanceof Player && UiDeliveryMode.resolve(player, activeFlag, false) == UiDeliveryMode.DIALOG) {
                if (!PurgeUi.openConfirmation((Player) player, safeLabel, prepared, null)) {
                    if (((Player) player).isOnline()) {
                        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_FAILED));
                    }
                }
                return;
            }

            executePreparedPurge(player, prepared, activeFlag);
        }
    }

    public static PreparedPurge validateAndPrepare(CommandSender player, String label, boolean permission, String[] args, java.util.function.Consumer<String> errorSink) {
        boolean useDefaultChat = errorSink == null;
        java.util.function.Consumer<String> sink = useDefaultChat ? (msg -> Chat.sendMessage(player, msg)) : errorSink;
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        if (args == null) {
            args = new String[0];
        }
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return null;
        }
        if (ConfigHandler.purgeRunning || isPurgeWorkerRunning()) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return null;
        }
        if (!permission) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return null;
        }
        boolean ready = useDefaultChat
                ? CoreProtectRuntime.checkCommandReadiness(player, false)
                : CoreProtectRuntime.checkCommandReadiness(player, false, sink);
        if (!ready) {
            return null;
        }
        if (args.length <= 1) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_TIME, "/" + safeLabel)));
            return null;
        }
        String unsupportedArgument = findUnsupportedPurgeArgument(args);
        if (unsupportedArgument != null) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, unsupportedArgument));
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, "/" + safeLabel + " help purge"));
            return null;
        }

        Location location = CommandParser.parseLocation(player, args);
        final Integer[] argRadius = LocationParser.parseRadius(args, player, location != null ? location : new Location(null, 0, 0, 0));
        final List<Integer> argAction = CommandParser.parseAction(args);
        final List<Object> argBlocks = useDefaultChat
                ? CommandParser.parseRestricted(player, args, argAction)
                : CommandParser.parseRestricted(player, args, argAction, sink);
        final Map<Object, Boolean> argExclude = useDefaultChat
                ? CommandParser.parseExcluded(player, args, argAction)
                : CommandParser.parseExcluded(player, args, argAction, sink);
        final List<String> argExcludeUsers = CommandParser.parseExcludedUsers(player, args);
        final long[] argTime = TimeParser.parsePurgeTime(args);
        final int argWid = CommandParser.parseWorld(args, false, false);
        final List<Integer> supportedActions = List.of(LookupActions.ENTITY_KILL);
        long startTime = argTime[0];
        long endTime = argTime[1];

        if (argBlocks == null || argExclude == null || argExcludeUsers == null) {
            return null;
        }
        for (String raw : args) {
            String argument = ParserUtils.normalize(raw);
            if ((argBlocks.isEmpty() && MaterialParser.stripIncludePrefix(argument) != null)
                    || (argExclude.isEmpty() && argExcludeUsers.isEmpty() && MaterialParser.stripExcludePrefix(argument) != null)) {
                sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, raw));
                return null;
            }
        }
        if (startTime == 0L && endTime == 0L) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_TIME, "/" + safeLabel)));
            return null;
        }
        if (CommandParser.parseWorldEdit(args)) {
            sink.accept(new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
            return null;
        }
        if (argRadius != null && argRadius[0] == -1) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
            return null;
        }
        int maxRadius = Config.getGlobal().MAX_RADIUS;
        if (argRadius != null && maxRadius > 0 && argRadius[0] > maxRadius) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MAXIMUM_PURGE_RADIUS, Integer.toString(maxRadius)));
            return null;
        }
        if (argRadius != null && (location == null || location.getWorld() == null)) {
            sink.accept(new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
            return null;
        }
        if (argWid == -1) {
            String worldName = CommandParser.parseWorldName(args, false);
            sink.accept(new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, worldName)).build());
            return null;
        }
        if (player instanceof Player && endTime < 2592000) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_MINIMUM_TIME, "30", Selector.FIRST)); // 30 days
            return null;
        }
        else if (endTime < 86400) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_MINIMUM_TIME, "24", Selector.SECOND)); // 24 hours
            return null;
        }
        for (int action : argAction) {
            if (!supportedActions.contains(action)) {
                sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
                return null;
            }
        }

        StringBuilder restrict = new StringBuilder();
        List<Integer> includeBlockIds = new ArrayList<>();
        List<Integer> includeEntityIds = new ArrayList<>();
        boolean hasBlock = false;
        boolean entity = false;
        int restrictCount = 0;

        if (argBlocks.size() > 0) {
            for (Object restrictTarget : argBlocks) {
                String targetName = "";

                if (restrictTarget instanceof Material) {
                    targetName = ((Material) restrictTarget).name();
                    int blockId = MaterialUtils.getBlockId(targetName, false);
                    if (blockId >= 0) {
                        includeBlockIds.add(blockId);
                    }

                    /* Include legacy IDs */
                    int legacyId = BukkitAdapter.ADAPTER.getLegacyBlockId((Material) restrictTarget);
                    if (legacyId > 0) {
                        includeBlockIds.add(legacyId);
                    }

                    targetName = ((Material) restrictTarget).name().toLowerCase(Locale.ROOT);
                    hasBlock = true;
                }
                else if (restrictTarget instanceof EntityType) {
                    EntityType type = (EntityType) restrictTarget;
                    targetName = type.name().toLowerCase(Locale.ROOT);
                    includeEntityIds.addAll(EntityUtils.getEntityIds(type));
                    entity = true;
                }
                else if (restrictTarget instanceof String) {
                    int blockId = MaterialUtils.getBlockId((String) restrictTarget, false);
                    if (blockId >= 0) {
                        includeBlockIds.add(blockId);
                    }

                    targetName = ((String) restrictTarget).toLowerCase(Locale.ROOT);
                    hasBlock = true;
                }

                if (restrictCount == 0) {
                    restrict.append(targetName);
                }
                else {
                    restrict.append(", ").append(targetName);
                }

                restrictCount++;
            }
            if (includeBlockIds.isEmpty() && includeEntityIds.isEmpty()) {
                sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "i:" + restrict));
                return null;
            }
        }

        List<Integer> excludeEntityIds = new ArrayList<>();
        StringBuilder exclude = new StringBuilder();
        for (Object excludeTarget : argExclude.keySet()) {
            if (!(excludeTarget instanceof EntityType)) {
                // Purge exclusions only support entity types (kills to keep).
                sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + excludeTarget.toString().toLowerCase(Locale.ROOT)));
                return null;
            }
            EntityType type = (EntityType) excludeTarget;
            String targetName = type.name().toLowerCase(Locale.ROOT);
            List<Integer> ids = EntityUtils.getEntityIds(type);
            if (ids.isEmpty() && ConfigHandler.databaseType.isMySQL() && !Config.getGlobal().DATABASE_LOCK) {
                sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + targetName));
                return null;
            }
            excludeEntityIds.addAll(ids);
            exclude.append(exclude.length() == 0 ? "" : ", ").append(targetName);
        }
        if (!argExclude.isEmpty() && excludeEntityIds.isEmpty()) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + exclude));
            return null;
        }
        if (!argExcludeUsers.isEmpty()) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + argExcludeUsers.get(0)));
            return null;
        }

        boolean killsOnly = argAction.contains(LookupActions.ENTITY_KILL);
        boolean excludeWithoutKills = !excludeEntityIds.isEmpty() && hasBlock && !entity; // a block restriction keeps every kill
        if ((killsOnly && hasBlock) || excludeWithoutKills) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
            return null;
        }
        if (argRadius != null && !hasBlock && !entity && !killsOnly) {
            // A radius only limits block rows, so the purge must be restricted to them
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_RADIUS, "/" + safeLabel)));
            return null;
        }

        boolean optimizeCheck = false;
        for (String arg : args) {
            if (arg != null && arg.trim().equalsIgnoreCase("#optimize")) {
                optimizeCheck = true;
                break;
            }
        }

        final int purgeWorldId = argWid > 0 || argRadius == null ? argWid : WorldUtils.getWorldId(location.getWorld().getName());
        if (argRadius != null && purgeWorldId <= 0) {
            sink.accept(new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
            return null;
        }
        if (Consumer.isDatabaseReloadRunning()) {
            sink.accept(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
            return null;
        }
        String restrictSelector = Selector.FIRST; // block
        if (hasBlock && entity) {
            restrictSelector = Selector.THIRD; // target
        }
        else if (entity) {
            restrictSelector = Selector.SECOND; // entity
        }

        String worldName = argWid > 0 ? CommandParser.parseWorldName(args, false)
                : argRadius != null ? location.getWorld().getName() : "#global";
        String timeDescription = TimeParser.parseTimeString(args);

        return new PreparedPurge(
                args.clone(),
                startTime,
                endTime,
                purgeWorldId,
                argRadius,
                List.copyOf(includeBlockIds),
                List.copyOf(includeEntityIds),
                List.copyOf(excludeEntityIds),
                killsOnly,
                optimizeCheck,
                worldName,
                restrictCount,
                restrict.toString(),
                restrictSelector,
                exclude.toString(),
                timeDescription);
    }

    public static void executePreparedPurge(CommandSender player, PreparedPurge prepared, UiFlag flag) {
        if (prepared == null) {
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        PurgeFilter filter = new PurgeFilter(
                prepared.startTime > 0 ? now - prepared.startTime : 0,
                now - prepared.endTime,
                prepared.purgeWorldId,
                prepared.radius,
                prepared.includeBlockIds,
                prepared.includeEntityIds,
                prepared.excludeEntityIds,
                prepared.killsOnly);
        Runnable announce = () -> announcePurge(player, prepared.worldName, prepared.radius, prepared.restrictCount,
                prepared.restrictTargets, prepared.restrictKind, prepared.excludeEntityIds, prepared.excludeTargets);
        UiFlag capturedFlag = flag != null ? flag : UiContext.current();
        boolean deliverUiCompletion = player instanceof Player && UiDeliveryMode.resolve(player, capturedFlag, false) == UiDeliveryMode.DIALOG;
        Util.SenderConnection senderConnection = deliverUiCompletion ? Util.captureSenderConnection((Player) player) : null;
        new Thread(() -> {
            try (UiContext.Scope ignored = UiContext.push(capturedFlag)) {
                PurgeOutcome outcome = runPurgeWithOutcome(player, filter, prepared.optimize, announce);
                if (deliverUiCompletion && outcome != null && senderConnection != null) {
                    CoreProtect plugin = CoreProtect.getInstance();
                    if (plugin != null && plugin.isEnabled()) {
                        Player targetPlayer = (Player) player;
                        Scheduler.executeEntityTask(plugin, targetPlayer, () -> {
                            if (!senderConnection.isConnected()) {
                                return;
                            }
                            try (UiContext.Scope uiScope = UiContext.push(capturedFlag)) {
                                PurgeUi.showStatusCard(targetPlayer, "co", Phrase.build(Phrase.UI_TITLE_PURGE_COMPLETE), outcome.success, outcome.lines);
                            }
                        }, null);
                    }
                }
            }
        }).start();
    }

    public static final class PreparedPurge {
        private final String[] args;
        private final long startTime;
        private final long endTime;
        private final int purgeWorldId;
        private final Integer[] radius;
        private final List<Integer> includeBlockIds;
        private final List<Integer> includeEntityIds;
        private final List<Integer> excludeEntityIds;
        private final boolean killsOnly;
        private final boolean optimize;
        private final String worldName;
        private final int restrictCount;
        private final String restrictTargets;
        private final String restrictKind;
        private final String excludeTargets;
        private final String timeDescription;

        private PreparedPurge(String[] args, long startTime, long endTime, int purgeWorldId, Integer[] radius,
                List<Integer> includeBlockIds, List<Integer> includeEntityIds, List<Integer> excludeEntityIds,
                boolean killsOnly, boolean optimize, String worldName, int restrictCount, String restrictTargets,
                String restrictKind, String excludeTargets, String timeDescription) {
            this.args = args;
            this.startTime = startTime;
            this.endTime = endTime;
            this.purgeWorldId = purgeWorldId;
            this.radius = radius == null ? null : radius.clone();
            this.includeBlockIds = includeBlockIds;
            this.includeEntityIds = includeEntityIds;
            this.excludeEntityIds = excludeEntityIds;
            this.killsOnly = killsOnly;
            this.optimize = optimize;
            this.worldName = worldName == null ? "#global" : worldName;
            this.restrictCount = restrictCount;
            this.restrictTargets = restrictTargets == null ? "" : restrictTargets;
            this.restrictKind = restrictKind;
            this.excludeTargets = excludeTargets == null ? "" : excludeTargets;
            this.timeDescription = timeDescription == null ? "" : timeDescription;
        }

        public String[] args() {
            return args.clone();
        }

        public Integer[] radius() {
            return radius == null ? null : radius.clone();
        }

        public boolean killsOnly() {
            return killsOnly;
        }

        public boolean optimize() {
            return optimize;
        }

        public String worldName() {
            return worldName;
        }

        public int restrictCount() {
            return restrictCount;
        }

        public String restrictTargets() {
            return restrictTargets;
        }

        public String excludeTargets() {
            return excludeTargets;
        }

        public String timeDescription() {
            return timeDescription;
        }
    }

    private static final class PurgeOutcome {
        final boolean success;
        final List<String> lines;

        PurgeOutcome(boolean success, List<String> lines) {
            this.success = success;
            this.lines = lines;
        }
    }

    static void runPurge(CommandSender player, PurgeFilter filter, boolean optimize, Runnable announce) {
        runPurgeWithOutcome(player, filter, optimize, announce);
    }

    private static PurgeOutcome runPurgeWithOutcome(CommandSender player, PurgeFilter filter, boolean optimize, Runnable announce) {
        boolean purgeClaimed = false;
        boolean consumerPaused = false;
        boolean maintenanceLocked = false;
        boolean resumePersistence = true;
        boolean handoffStarted = false;
        boolean purgeStarted = false;
        boolean deletesCompleted = false;
        long removed = 0;
        Connection connection = null;
        try {
            requirePurgeNotCancelled();
            if (Consumer.isPersistenceHalted()) {
                String msg = Phrase.build(Phrase.DATABASE_BUSY);
                Chat.sendGlobalMessage(player, msg);
                return new PurgeOutcome(false, List.of(msg));
            }
            for (int i = 0; i <= 5; i++) {
                requirePurgeNotCancelled();
                connection = Database.openMaintenanceConnection(false);
                if (connection != null) {
                    break;
                }
                Thread.sleep(1000);
            }

            if (connection == null) {
                String msg = Phrase.build(Phrase.DATABASE_BUSY);
                Chat.sendGlobalMessage(player, msg);
                return new PurgeOutcome(false, List.of(msg));
            }

            requirePurgeNotCancelled();
            Consumer.OperationStartResult startResult = Consumer.claimPurge();
            if (startResult != Consumer.OperationStartResult.STARTED) {
                Phrase phrase = startResult == Consumer.OperationStartResult.PURGE_RUNNING ? Phrase.PURGE_IN_PROGRESS
                        : startResult == Consumer.OperationStartResult.RELOAD_RUNNING ? Phrase.DATABASE_BUSY
                                : startResult == Consumer.OperationStartResult.PERSISTENCE_HALTED ? Phrase.DATABASE_PERSISTENCE_HALTED : Phrase.ROLLBACK_IN_PROGRESS;
                String msg = Phrase.build(phrase);
                Chat.sendGlobalMessage(player, msg);
                return new PurgeOutcome(false, List.of(msg));
            }
            purgeClaimed = true;
            activePurgeThread = Thread.currentThread();
            requirePurgeNotCancelled();

            announce.run();

            boolean onlinePostgresPurge = ConfigHandler.databaseType != null
                    && ConfigHandler.databaseType.isPostgreSQL()
                    && PostgresPurgeExecutor.canRunOnline(filter);

            if (!onlinePostgresPurge) {
                while (!Consumer.isPauseAcknowledged() && !Consumer.isPersistenceHalted()) {
                    Thread.sleep(1);
                }
                if (Consumer.isPersistenceHalted()) {
                    String msg = Phrase.build(Phrase.DATABASE_BUSY);
                    Chat.sendGlobalMessage(player, msg);
                    return new PurgeOutcome(false, List.of(msg));
                }
                Consumer.setMaintenancePaused(true);
                consumerPaused = true;
            }
            requirePurgeNotCancelled();
            String retainedPrefix = ConfigHandler.prefix;

            try (AutoCloseable boundLock = Database.bindLockConnection(connection);
                    RelationalDatabaseLock.LeaseScope leaseScope = Database.beginInProcessLeaseWork()) {
                Integer[] lastVersion = Patch.getDatabaseVersion(connection, true);
                boolean newVersion = VersionUtils.newVersion(lastVersion, VersionUtils.getInternalPluginVersion());
                if (newVersion && !ConfigHandler.EDITION_BRANCH.contains("-dev")) {
                    String msg = Phrase.build(Phrase.PURGE_FAILED);
                    Chat.sendGlobalMessage(player, msg);
                    return new PurgeOutcome(false, List.of(msg));
                }

                purgeStarted = true;
                if (onlinePostgresPurge) {
                    PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                            connection,
                            ConfigHandler.databaseType,
                            retainedPrefix,
                            filter,
                            PurgeCommand::requirePurgeNotCancelled);
                    removed = summary.rowsDeleted() + summary.rollbackStateRowsDeleted() + summary.chunksOrPartitionsDropped();
                }
                else if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL()) {
                    removed = PostgresPurgeExecutor.executeScopedPurge(
                            connection,
                            ConfigHandler.databaseType,
                            retainedPrefix,
                            filter,
                            ConfigHandler.databaseTables,
                            PurgeCommand::requirePurgeNotCancelled);
                }
                else {
                    removed = deleteRelationalRows(connection, player, filter);
                }

                if (optimize && ConfigHandler.databaseType != null) {
                    if (ConfigHandler.databaseType.isMySQL()) {
                        removed += sweepMySqlOrphans(connection, filter);
                    }
                    else if (ConfigHandler.databaseType.isPostgreSQL()) {
                        removed += PostgresPurgeExecutor.sweepOrphanedEntities(
                                connection, retainedPrefix, filter, PurgeCommand::requirePurgeNotCancelled);
                    }
                }
                removed += deleteOrphanedEntityRows(connection, retainedPrefix, filter);
                boolean pgDedupGcRan = false;
                if (optimize && ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL() && consumerPaused) {
                    removed += PostgresPurgeExecutor.gcOrphanedDedupMaps(
                            connection, ConfigHandler.databaseType, retainedPrefix, PurgeCommand::requirePurgeNotCancelled);
                    pgDedupGcRan = true;
                }
                deletesCompleted = true;
                if (optimize && ConfigHandler.databaseType != null) {
                    if (ConfigHandler.databaseType.isMySQL()) {
                        optimizeMySqlTables(connection, player);
                    }
                    else if (ConfigHandler.databaseType.isPostgreSQL()) {
                        optimizePostgresTables(connection, player, retainedPrefix, pgDedupGcRan);
                    }
                }

                if (leaseScope != null) {
                    leaseScope.close(connection);
                }
            }

            connection.close();
            connection = null;
            requirePurgeNotCancelled();

            if (!onlinePostgresPurge) {
                try {
                    Consumer.lockDatabaseMaintenanceInterruptibly();
                    maintenanceLocked = true;
                    if (!Database.awaitConnectionDrain(CONNECTION_DRAIN_TIMEOUT_MILLIS)) {
                        throw new SQLException("Timed out waiting for active database connections before purge handoff");
                    }
                    requirePurgeNotCancelled();
                }
                catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw exception;
                }

                resumePersistence = false;
                handoffStarted = true;
                ConfigHandler.loadDatabase();
                handoffStarted = false;
                resumePersistence = true;
            }
            EntitySpawnTracking.invalidateDatabaseVerification();

            String successMsg = Phrase.build(Phrase.PURGE_SUCCESS);
            String rowsMsg = Phrase.build(Phrase.PURGE_ROWS, NumberFormat.getInstance().format(removed), removed == 1 ? Selector.FIRST : Selector.SECOND);
            Chat.sendGlobalMessage(player, successMsg);
            sendPurgeRows(player, removed);
            return new PurgeOutcome(true, List.of(successMsg, rowsMsg));
        }
        catch (Exception e) {
            boolean shutdownCancelled = shutdownCancellationRequested || e instanceof InterruptedException;
            boolean reloadRequired = false;
            if (handoffStarted) {
                Consumer.requireDatabaseReload();
                ConfigHandler.databaseReachable = false;
                reloadRequired = true;
            }
            if (shutdownCancelled) {
                Thread.currentThread().interrupt();
                return null;
            }
            else {
                List<String> failureLines = new ArrayList<>();
                if (purgeStarted) {
                    EntitySpawnTracking.invalidateDatabaseVerification();
                }
                if (deletesCompleted) {
                    String msg = Phrase.build(Phrase.PURGE_MAINTENANCE_FAILED);
                    Chat.sendGlobalMessage(player, msg);
                    sendPurgeRows(player, removed);
                    failureLines.add(msg);
                    failureLines.add(Phrase.build(Phrase.PURGE_ROWS, NumberFormat.getInstance().format(removed), removed == 1 ? Selector.FIRST : Selector.SECOND));
                }
                else {
                    String msg = Phrase.build(purgeStarted ? Phrase.PURGE_INCOMPLETE : Phrase.PURGE_FAILED);
                    Chat.sendGlobalMessage(player, msg);
                    failureLines.add(msg);
                }
                if (reloadRequired) {
                    String reloadMsg = Phrase.build(Phrase.RELOAD_FAILED);
                    Chat.sendGlobalMessage(player, reloadMsg);
                    failureLines.add(reloadMsg);
                }
                ErrorReporter.report(e);
                return new PurgeOutcome(false, failureLines);
            }
        }
        finally {
            if (connection != null) {
                try {
                    connection.close();
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
            if (maintenanceLocked) {
                Consumer.unlockDatabaseMaintenance();
            }
            if (consumerPaused && resumePersistence && !Consumer.isPersistenceHalted()) {
                Consumer.setMaintenancePaused(false);
            }
            if (purgeClaimed) {
                Consumer.releasePurge();
            }
            if (activePurgeThread == Thread.currentThread()) {
                activePurgeStatement = null;
                activePurgeThread = null;
            }
        }
    }

    private static void sendPurgeRows(CommandSender player, long removed) {
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_ROWS, NumberFormat.getInstance().format(removed), removed == 1 ? Selector.FIRST : Selector.SECOND));
    }

    private static void announcePurge(CommandSender player, String worldName, Integer[] radius, int restrictCount,
            String restrictTargets, String restrictKind, List<Integer> excludeEntityIds, String excludeTargets) {
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_STARTED, worldName));
        if (radius != null) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.ROLLBACK_RADIUS, radius[0].toString(), radius[0] == 1 ? Selector.FIRST : Selector.SECOND));
        }
        if (restrictCount > 0) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.ROLLBACK_INCLUDE, restrictTargets, Selector.FIRST, restrictKind,
                    restrictCount == 1 ? Selector.FIRST : Selector.SECOND));
        }
        if (!excludeEntityIds.isEmpty()) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.ROLLBACK_INCLUDE, excludeTargets, Selector.SECOND, Selector.SECOND,
                    excludeEntityIds.size() == 1 ? Selector.FIRST : Selector.SECOND));
        }
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_NOTICE_1));
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_NOTICE_2));
    }

    static long deleteRelationalRows(Connection connection, CommandSender player, PurgeFilter purgeFilter) throws SQLException, InterruptedException {
        long removed = 0;
        for (String table : ConfigHandler.databaseTables) {
            requirePurgeNotCancelled();
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_PROCESSING, formatPurgeTableName(table)));
            String purgeCondition = purgeFilter.deleteCondition(table, ConfigHandler.prefix, ConfigHandler.databaseType);
            if (purgeCondition == null) {
                continue;
            }
            String query = "DELETE FROM " + ConfigHandler.prefix + table + " WHERE " + purgeCondition;
            if (table.equals("block") && purgeFilter.removesKills() && !purgeFilter.purgesEntitiesByTime()) {
                String entityQuery = purgeFilter.deleteEntitiesOfPurgedKills(ConfigHandler.databaseType, ConfigHandler.prefix);
                if (ConfigHandler.databaseType.isMySQL()) {
                    removed += deleteMySqlKillRows(connection, entityQuery, query);
                    Database.renewRelationalLockOnConnection(connection);
                    continue;
                }
                removed += executePurgeUpdate(connection, entityQuery);
            }
            if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isMySQL()) {
                removed += executeBatchedMySqlDelete(connection, ConfigHandler.prefix + table, purgeCondition);
            }
            else {
                removed += executePurgeUpdate(connection, query);
            }
            Database.renewRelationalLockOnConnection(connection);
        }
        return removed;
    }

    /**
     * Online batched MySQL deletion ({@code DELETE ... LIMIT 10000}) to avoid long InnoDB gap/undo locks.
     */
    static long executeBatchedMySqlDelete(Connection connection, String fullTable, String condition) throws SQLException, InterruptedException {
        String batchedQuery = "DELETE FROM " + fullTable + " WHERE " + condition + " LIMIT " + MYSQL_ONLINE_DELETE_BATCH_SIZE;
        long totalRemoved = 0L;
        for (;;) {
            requirePurgeNotCancelled();
            long batchRemoved = executePurgeUpdate(connection, batchedQuery);
            totalRemoved += batchRemoved;
            Database.renewRelationalLockOnConnection(connection);
            if (batchRemoved < MYSQL_ONLINE_DELETE_BATCH_SIZE) {
                break;
            }
        }
        return totalRemoved;
    }

    private static long deleteMySqlKillRows(Connection connection, String entityQuery, String blockQuery) throws SQLException, InterruptedException {
        boolean restoredAfterRollback = false;
        try {
            connection.setAutoCommit(false);
            long removed;
            try {
                removed = executePurgeUpdate(connection, entityQuery) + executePurgeUpdate(connection, blockQuery);
                requirePurgeNotCancelled();
                connection.commit();
            }
            catch (SQLException | InterruptedException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                    connection.setAutoCommit(true);
                    restoredAfterRollback = true;
                }
                catch (SQLException | RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
            connection.setAutoCommit(true);
            return removed;
        }
        catch (SQLException | InterruptedException | RuntimeException | Error failure) {
            if (!restoredAfterRollback) {
                evictMySqlPurgeConnection(connection, failure);
            }
            throw failure;
        }
    }

    private static void evictMySqlPurgeConnection(Connection connection, Throwable failure) {
        var pool = ConfigHandler.hikariDataSource;
        if (pool != null) {
            try {
                pool.evictConnection(connection);
            }
            catch (RuntimeException evictionFailure) {
                failure.addSuppressed(evictionFailure);
            }
        }
    }

    private static long sweepMySqlOrphans(Connection connection, PurgeFilter purgeFilter) throws SQLException, InterruptedException {
        try {
            for (String sweepQuery : PurgeFilter.mysqlOrphanSweepSetup(ConfigHandler.prefix)) {
                executePurgeStatement(connection, sweepQuery);
            }
            long removed = executePurgeUpdate(connection, purgeFilter.mysqlOrphanSweepDelete(ConfigHandler.prefix));
            executePurgeStatement(connection, PurgeFilter.mysqlOrphanSweepTeardown(ConfigHandler.prefix));
            return removed;
        }
        catch (SQLException | InterruptedException | RuntimeException | Error failure) {
            evictMySqlPurgeConnection(connection, failure);
            throw failure;
        }
    }

    public static long deleteOrphanedEntityRows(Connection connection, String retainedPrefix, PurgeFilter filter) throws Exception {
        long cutoff = filter.endTime();
        long startTime = filter.startTime();
        boolean isPostgres = ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL();
        int batchSize = PostgresPurgeExecutor.DEFAULT_DELETE_BATCH_SIZE;

        if (isPostgres) {
            executeKeysetBatchedPurgeCte(connection, buildPostgresKillNullSql(retainedPrefix, filter, batchSize), batchSize);
            executeKeysetBatchedPurgeCte(connection, buildPostgresBlockNullSql(retainedPrefix, filter, batchSize), batchSize);
            requirePurgeNotCancelled();
            return executeKeysetBatchedPurgeCte(connection, buildPostgresUnreferencedSpawnDeleteSql(retainedPrefix, filter, batchSize), batchSize);
        }

        String query;
        requirePurgeNotCancelled();
        query = "UPDATE " + retainedPrefix + "entity_spawn SET kill_rowid=NULL WHERE time < " + cutoff
                + " AND kill_rowid IS NOT NULL AND NOT EXISTS (SELECT 1 FROM " + retainedPrefix + "entity WHERE "
                + retainedPrefix + "entity.rowid=" + retainedPrefix + "entity_spawn.kill_rowid)";
        executePurgeUpdate(connection, query);

        requirePurgeNotCancelled();
        String blockTimeBound = "time < " + cutoff + (startTime > 0L ? " AND time >= " + startTime : "");
        query = "UPDATE " + retainedPrefix + "entity_spawn SET block_rowid=NULL WHERE " + blockTimeBound
                + " AND block_rowid IS NOT NULL AND NOT EXISTS (SELECT 1 FROM " + retainedPrefix + "block WHERE "
                + retainedPrefix + "block.rowid=" + retainedPrefix + "entity_spawn.block_rowid)";
        executePurgeUpdate(connection, query);

        requirePurgeNotCancelled();
        query = "DELETE FROM " + retainedPrefix + "entity_spawn WHERE " + filter.unreferencedSpawnCondition(retainedPrefix);
        return executePurgeUpdate(connection, query);
    }

    static String buildPostgresKillNullSql(String retainedPrefix, PurgeFilter filter, int batchSize) {
        long cutoff = filter.endTime();
        int worldId = filter.worldId();
        StringBuilder candWhere = new StringBuilder("es.rowid > ? AND es.time < ").append(cutoff);
        if (worldId > 0) {
            candWhere.append(" AND es.wid = ").append(worldId);
        }
        candWhere.append(" AND es.kill_rowid IS NOT NULL");
        return "WITH cand AS MATERIALIZED ("
                + "SELECT es.rowid, es.kill_rowid FROM " + retainedPrefix + "entity_spawn es "
                + "WHERE " + candWhere + " ORDER BY es.rowid ASC LIMIT " + batchSize
                + "), upd AS ("
                + "UPDATE " + retainedPrefix + "entity_spawn target SET kill_rowid = NULL "
                + "FROM cand c WHERE target.rowid = c.rowid AND target.kill_rowid = c.kill_rowid "
                + "AND NOT EXISTS (SELECT 1 FROM " + retainedPrefix + "entity e WHERE e.rowid = c.kill_rowid) "
                + "RETURNING target.rowid"
                + ") SELECT COUNT(*), COALESCE(MAX(rowid), 0), (SELECT COUNT(*) FROM upd) FROM cand";
    }

    static String buildPostgresBlockNullSql(String retainedPrefix, PurgeFilter filter, int batchSize) {
        long cutoff = filter.endTime();
        long startTime = filter.startTime();
        int worldId = filter.worldId();
        StringBuilder candWhere = new StringBuilder("es.rowid > ? AND es.time < ").append(cutoff);
        if (startTime > 0L) {
            candWhere.append(" AND es.time >= ").append(startTime);
        }
        if (worldId > 0) {
            candWhere.append(" AND es.wid = ").append(worldId);
        }
        candWhere.append(" AND es.block_rowid IS NOT NULL");
        // Scope candidates by tracking time, but verify the referenced event by its ID.
        return "WITH cand AS MATERIALIZED ("
                + "SELECT es.rowid, es.block_rowid FROM " + retainedPrefix + "entity_spawn es "
                + "WHERE " + candWhere + " ORDER BY es.rowid ASC LIMIT " + batchSize
                + "), upd AS ("
                + "UPDATE " + retainedPrefix + "entity_spawn target SET block_rowid = NULL "
                + "FROM cand c WHERE target.rowid = c.rowid AND target.block_rowid = c.block_rowid "
                + "AND NOT EXISTS (SELECT 1 FROM " + retainedPrefix + "block e "
                + "WHERE e.rowid = c.block_rowid AND e.action = " + LookupActions.ENTITY_SPAWN
                + ") "
                + "RETURNING target.rowid"
                + ") SELECT COUNT(*), COALESCE(MAX(rowid), 0), (SELECT COUNT(*) FROM upd) FROM cand";
    }

    static String buildPostgresUnreferencedSpawnDeleteSql(String retainedPrefix, PurgeFilter filter, int batchSize) {
        return "WITH cand AS MATERIALIZED ("
                + "SELECT es.rowid FROM " + retainedPrefix + "entity_spawn es "
                + "WHERE es.rowid > ? AND " + filter.unreferencedSpawnBaseCondition("es.")
                + " ORDER BY es.rowid ASC LIMIT " + batchSize
                + "), del AS ("
                + "DELETE FROM " + retainedPrefix + "entity_spawn target USING cand c "
                + "WHERE target.rowid = c.rowid AND " + filter.unreferencedSpawnBaseCondition("target.")
                + " AND " + filter.unreferencedSpawnNotExists(retainedPrefix, "c")
                + " RETURNING target.rowid"
                + ") SELECT COUNT(*), COALESCE(MAX(rowid), 0), (SELECT COUNT(*) FROM del) FROM cand";
    }

    private static long executeKeysetBatchedPurgeCte(Connection connection, String sql, int batchSize) throws SQLException, InterruptedException {
        long totalAffected = 0L;
        int lastRowId = 0;
        try (PreparedStatement ps = preparePurgeStatement(connection, sql)) {
            for (;;) {
                requirePurgeNotCancelled();
                ps.setInt(1, lastRowId);
                long candCount;
                int maxRowId;
                long affected;
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs == null || !rs.next()) {
                        break;
                    }
                    candCount = rs.getLong(1);
                    maxRowId = rs.getInt(2);
                    affected = rs.getLong(3);
                }
                totalAffected += affected;
                Database.renewRelationalLockOnConnection(connection);
                if (candCount < batchSize || maxRowId <= lastRowId) {
                    break;
                }
                lastRowId = maxRowId;
            }
        }
        finally {
            activePurgeStatement = null;
        }
        return totalAffected;
    }

    private static String formatPurgeTableName(String table) {
        return switch (table) {
            case "block" -> Phrase.build(Phrase.PURGE_TABLE_BLOCK);
            case "container" -> Phrase.build(Phrase.PURGE_TABLE_CONTAINER);
            case "item" -> Phrase.build(Phrase.PURGE_TABLE_ITEM);
            case "entity_container" -> Phrase.build(Phrase.PURGE_TABLE_ENTITY_CONTAINER);
            case "entity_interaction" -> Phrase.build(Phrase.PURGE_TABLE_ENTITY_INTERACTION);
            case "entity" -> Phrase.build(Phrase.PURGE_TABLE_ENTITY);
            case "entity_spawn" -> Phrase.build(Phrase.PURGE_TABLE_ENTITY_SPAWN);
            case "chat" -> Phrase.build(Phrase.PURGE_TABLE_CHAT);
            case "command" -> Phrase.build(Phrase.PURGE_TABLE_COMMAND);
            case "session" -> Phrase.build(Phrase.PURGE_TABLE_SESSION);
            case "sign" -> Phrase.build(Phrase.PURGE_TABLE_SIGN);
            case "skull" -> Phrase.build(Phrase.PURGE_TABLE_SKULL);
            case "username_log" -> Phrase.build(Phrase.PURGE_TABLE_USERNAME_LOG);
            default -> table.replace('_', ' ');
        };
    }

    private static void optimizeMySqlTables(Connection connection, CommandSender player) throws Exception {
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_OPTIMIZING));
        for (String table : ConfigHandler.databaseTables) {
            requirePurgeNotCancelled();
            String query = "OPTIMIZE LOCAL TABLE " + ConfigHandler.prefix + table;
            executePurgeStatement(connection, query);
            Database.renewRelationalLockOnConnection(connection);
        }
    }

    static void optimizePostgresTables(Connection connection, CommandSender player, String retainedPrefix, boolean includeDedupTables) throws Exception {
        Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_OPTIMIZING));
        PostgresPurgeExecutor.vacuumAnalyzeMutableTables(
                connection,
                retainedPrefix,
                includeDedupTables,
                PurgeCommand::requirePurgeNotCancelled,
                () -> Database.renewRelationalLockOnConnection(connection));
    }
}
