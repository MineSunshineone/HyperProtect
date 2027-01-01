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

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.command.parser.WorldParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.Database;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.RelationalDatabaseLock;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.OperationTiming;
import net.coreprotect.utility.VersionUtils;
import net.coreprotect.utility.WorldUtils;

import top.minesunshineone.hyperprotect.database.PurgeLease;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;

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
                // Best-effort cancellation during shutdown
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

    private static final class PurgeArgScanState {
        boolean listContinuation;
        String emptyList;
        boolean hasRadius;
        boolean hasWorld;
        String coordinateArgument;
        String timeRangeArgument;
        String unsupportedToken;
    }

    private static final class ParsedPurgeInputs {
        Location location;
        Integer[] argRadius;
        List<Integer> argAction;
        List<Object> argBlocks;
        Map<Object, Boolean> argExclude;
        List<String> argExcludeUsers;
        long startTime;
        long endTime;
        int argWid;
    }

    private static final class ResolvedPurgeTargets {
        final StringBuilder restrict = new StringBuilder();
        final StringBuilder exclude = new StringBuilder();
        final List<Integer> includeBlockIds = new ArrayList<>();
        final List<Integer> includeEntityIds = new ArrayList<>();
        final List<Integer> excludeEntityIds = new ArrayList<>();
        boolean hasBlock;
        boolean entity;
        int restrictCount;
    }

    private static final class PurgeRunState {
        PurgeLease lease;
        String retainedPrefix;
        Connection connection;
        boolean consumerPaused;
        boolean maintenanceLocked;
        boolean resumePersistence = true;
        boolean handoffStarted;
        boolean purgeStarted;
        boolean deletesCompleted;
        long removed;
    }

    static String findUnsupportedPurgeArgument(String[] args) {
        if (args == null || args.length <= 1) {
            return null;
        }
        PurgeArgScanState state = new PurgeArgScanState();
        for (int i = 1; i < args.length; i++) {
            String token = args[i] == null ? "" : args[i].trim();
            if (token.isEmpty() || isPurgeFlagToken(token)) {
                continue;
            }
            int nextIndex = scanPurgeArgumentToken(args, i, token, state);
            if (state.unsupportedToken != null) {
                return state.unsupportedToken;
            }
            i = nextIndex;
        }
        return validateCompletedPurgeScan(args, state);
    }

    private static boolean isPurgeFlagToken(String token) {
        String argument = token.toLowerCase(Locale.ROOT);
        return argument.equals("#optimize") || argument.equals("#preview");
    }

    private static String stripIncludeOrExcludePrefix(String materialArgument) {
        String listValues = MaterialParser.stripIncludePrefix(materialArgument);
        return listValues != null ? listValues : MaterialParser.stripExcludePrefix(materialArgument);
    }

    private static boolean tryConsumePurgeListToken(String token, String materialArgument, PurgeArgScanState state) {
        String listValues = stripIncludeOrExcludePrefix(materialArgument);
        if (listValues != null) {
            if (state.emptyList != null) {
                state.unsupportedToken = state.emptyList;
                return true;
            }
            state.listContinuation = listValues.isBlank() || listValues.endsWith(",");
            state.emptyList = hasListValue(listValues) ? null : token;
            return true;
        }
        if (!state.listContinuation || !isListValue(materialArgument)) {
            return false;
        }
        if (materialArgument.isBlank()) {
            state.unsupportedToken = state.emptyList == null ? token : state.emptyList;
            return true;
        }
        state.listContinuation = materialArgument.endsWith(",");
        if (hasListValue(materialArgument)) {
            state.emptyList = null;
        }
        return true;
    }

    private static int scanPurgeArgumentToken(String[] args, int index, String token, PurgeArgScanState state) {
        String materialArgument = ParserUtils.normalize(token);
        if (tryConsumePurgeListToken(token, materialArgument, state)) {
            return index;
        }
        // The radius, world and action parsers read a key such as r: or a: even inside a list
        state.listContinuation = false;
        String argument = token.toLowerCase(Locale.ROOT);
        int valueStart = argument.indexOf(':') + 1;
        if (hasEscapedCharacters(token) || valueStart == 0) {
            state.unsupportedToken = token;
            return index;
        }
        String prefix = argument.substring(0, valueStart);
        String value = argument.substring(valueStart);
        if (value.isEmpty() && index + 1 < args.length) {
            String nextArg = args[++index];
            value = (nextArg == null ? "" : nextArg.trim()).toLowerCase(Locale.ROOT);
            if (!isValidSeparatedPurgeValue(value)) {
                state.unsupportedToken = token;
                return index;
            }
        }
        if (value.isEmpty() || !acceptPurgeKeyValue(prefix, value, token, state)) {
            state.unsupportedToken = token;
        }
        return index;
    }

    private static boolean isValidSeparatedPurgeValue(String value) {
        if (hasEscapedCharacters(value)) {
            return false;
        }
        return value.startsWith("#") || value.indexOf(':') < 0;
    }

    private static boolean acceptPurgeKeyValue(String prefix, String value, String token, PurgeArgScanState state) {
        switch (prefix) {
            case "a:":
            case "action:":
                return CommandParser.parseAction(new String[] { "purge", prefix + value })
                        .equals(Collections.singletonList(LookupActions.ENTITY_KILL));
            case "t:":
            case "time:":
                if (!TimeParser.isValidDuration(value)) {
                    return false;
                }
                state.timeRangeArgument = token;
                return true;
            case "r:":
            case "radius:":
                return acceptPurgeRadiusValue(value, state);
            default:
                return acceptPurgeCoordinateValue(prefix, value, token, state);
        }
    }

    private static boolean acceptPurgeRadiusValue(String value, PurgeArgScanState state) {
        if (value.equals("#")) {
            return false;
        }
        boolean global = WorldParser.isGlobalKeyword(value);
        boolean world = global || value.startsWith("#");
        boolean numeric = global || !world;
        if ((world && state.hasWorld) || (numeric && state.hasRadius)) {
            return false;
        }
        state.hasWorld |= world;
        state.hasRadius |= numeric;
        return true;
    }

    private static boolean acceptPurgeCoordinateValue(String prefix, String value, String token, PurgeArgScanState state) {
        if (LocationParser.stripCoordinatePrefix(prefix) == null || !LocationParser.isValidBlockCoordinates(value)) {
            return false;
        }
        state.coordinateArgument = token;
        return true;
    }

    private static String validateCompletedPurgeScan(String[] args, PurgeArgScanState state) {
        if (state.coordinateArgument != null
                && (!state.hasRadius || LocationParser.parseRadius(args, null, new Location(null, 0, 0, 0)) == null)) {
            return state.coordinateArgument;
        }
        if (state.timeRangeArgument != null && isInvalidPurgeTimeRange(args)) {
            return state.timeRangeArgument;
        }
        // An empty list would silently purge without that include or exclude restriction
        return state.emptyList;
    }

    private static boolean isInvalidPurgeTimeRange(String[] args) {
        long[] time = TimeParser.parsePurgeTime(args);
        return time[0] == time[1] || Math.max(time[0], time[1]) >= System.currentTimeMillis() / 1000L;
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
        if (!checkPurgePreconditions(player, safeLabel, permission, args)) {
            return;
        }
        ParsedPurgeInputs inputs = parsePurgeInputs(player, args);
        if (inputs == null) {
            return;
        }
        if (!validatePurgeArgumentsAndWorld(player, safeLabel, args, inputs)) {
            return;
        }
        ResolvedPurgeTargets targets = resolvePurgeTargets(player, safeLabel, inputs);
        if (targets == null) {
            return;
        }
        boolean killsOnly = inputs.argAction.contains(LookupActions.ENTITY_KILL);
        dispatchPurgeExecution(player, args, inputs, targets, killsOnly);
    }

    private static boolean checkPurgePreconditions(CommandSender player, String safeLabel, boolean permission, String[] args) {
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        if (ConfigHandler.purgeRunning || Consumer.isBackgroundPurgeRunning()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return false;
        }
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return false;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            return false;
        }
        if (CommandThrottle.isThrottled(player, CommandThrottle.LOOKUP_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return false;
        }
        if (args == null || args.length <= 1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_TIME, "/" + safeLabel)));
            return false;
        }
        String unsupportedArgument = findUnsupportedPurgeArgument(args);
        if (unsupportedArgument != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, unsupportedArgument));
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, "/" + safeLabel + " help purge"));
            return false;
        }
        return true;
    }

    private static ParsedPurgeInputs parsePurgeInputs(CommandSender player, String[] args) {
        ParsedPurgeInputs inputs = new ParsedPurgeInputs();
        inputs.location = CommandParser.parseLocation(player, args);
        Location fallbackLocation = inputs.location != null ? inputs.location : new Location(null, 0, 0, 0);
        inputs.argRadius = LocationParser.parseRadius(args, player, fallbackLocation);
        inputs.argAction = CommandParser.parseAction(args);
        inputs.argBlocks = CommandParser.parseRestricted(player, args, inputs.argAction);
        inputs.argExclude = CommandParser.parseExcluded(player, args, inputs.argAction);
        inputs.argExcludeUsers = CommandParser.parseExcludedUsers(player, args);
        long[] argTime = TimeParser.parsePurgeTime(args);
        inputs.startTime = argTime[0];
        inputs.endTime = argTime[1];
        inputs.argWid = CommandParser.parseWorld(args, false, false);
        if (inputs.argBlocks == null || inputs.argExclude == null || inputs.argExcludeUsers == null) {
            return null;
        }
        return inputs;
    }

    private static boolean validatePurgeArgumentsAndWorld(CommandSender player, String safeLabel, String[] args, ParsedPurgeInputs inputs) {
        String emptyListToken = findEmptyParsedListToken(args, inputs);
        if (emptyListToken != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, emptyListToken));
            return false;
        }
        if (inputs.startTime == 0L && inputs.endTime == 0L) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_TIME, "/" + safeLabel)));
            return false;
        }
        if (CommandParser.parseWorldEdit(args)) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
            return false;
        }
        if (!validatePurgeRadiusAndWorld(player, args, inputs)) {
            return false;
        }
        return validatePurgeMinimumTimeAndActions(player, inputs);
    }

    private static String findEmptyParsedListToken(String[] args, ParsedPurgeInputs inputs) {
        boolean emptyExcludes = inputs.argExclude.isEmpty() && inputs.argExcludeUsers.isEmpty();
        for (String raw : args) {
            String argument = ParserUtils.normalize(raw);
            if (inputs.argBlocks.isEmpty() && MaterialParser.stripIncludePrefix(argument) != null) {
                return raw;
            }
            if (emptyExcludes && MaterialParser.stripExcludePrefix(argument) != null) {
                return raw;
            }
        }
        return null;
    }

    private static boolean validatePurgeRadiusAndWorld(CommandSender player, String[] args, ParsedPurgeInputs inputs) {
        if (inputs.argRadius != null) {
            if (inputs.argRadius[0] == -1) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
                return false;
            }
            int maxRadius = Config.getGlobal().MAX_RADIUS;
            if (maxRadius > 0 && inputs.argRadius[0] > maxRadius) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MAXIMUM_PURGE_RADIUS, Integer.toString(maxRadius)));
                return false;
            }
            if (inputs.location == null || inputs.location.getWorld() == null) {
                Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
                return false;
            }
        }
        if (inputs.argWid == -1) {
            String worldName = CommandParser.parseWorldName(args, false);
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, worldName)).build());
            return false;
        }
        return true;
    }

    private static boolean validatePurgeMinimumTimeAndActions(CommandSender player, ParsedPurgeInputs inputs) {
        if (player instanceof Player && inputs.endTime < 2592000) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_MINIMUM_TIME, "30", Selector.FIRST)); // 30 days
            return false;
        }
        if (inputs.endTime < 86400) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_MINIMUM_TIME, "24", Selector.SECOND)); // 24 hours
            return false;
        }
        for (int action : inputs.argAction) {
            if (action != LookupActions.ENTITY_KILL) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
                return false;
            }
        }
        return true;
    }

    private static ResolvedPurgeTargets resolvePurgeTargets(CommandSender player, String safeLabel, ParsedPurgeInputs inputs) {
        ResolvedPurgeTargets targets = new ResolvedPurgeTargets();
        if (!inputs.argBlocks.isEmpty() && !collectPurgeIncludeTargets(player, inputs.argBlocks, targets)) {
            return null;
        }
        if (!collectPurgeExcludeTargets(player, inputs.argExclude, inputs.argExcludeUsers, targets)) {
            return null;
        }
        boolean killsOnly = inputs.argAction.contains(LookupActions.ENTITY_KILL);
        if (!validatePurgeTargetCombination(player, safeLabel, inputs.argRadius, killsOnly, targets)) {
            return null;
        }
        return targets;
    }

    private static boolean collectPurgeIncludeTargets(CommandSender player, List<Object> argBlocks, ResolvedPurgeTargets targets) {
        for (Object restrictTarget : argBlocks) {
            if (!appendIncludedTarget(player, restrictTarget, targets)) {
                return false;
            }
        }
        if (targets.includeBlockIds.isEmpty() && targets.includeEntityIds.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "i:" + targets.restrict));
            return false;
        }
        return true;
    }

    private static boolean appendIncludedTarget(CommandSender player, Object restrictTarget, ResolvedPurgeTargets targets) {
        String targetName = "";
        if (restrictTarget instanceof Material material) {
            appendIncludedMaterial(material, targets);
            targetName = material.name().toLowerCase(Locale.ROOT);
        }
        else if (restrictTarget instanceof EntityType type) {
            targetName = type.name().toLowerCase(Locale.ROOT);
            List<Integer> ids = type == EntityType.PLAYER ? List.of(0) : EntityUtils.getEntityIds(type);
            if (ids.isEmpty()) {
                Chat.sendMessage(player, Phrase.build(Phrase.INVALID_PARAMETER, "i:" + targetName));
                return false;
            }
            targets.includeEntityIds.addAll(ids);
            targets.entity = true;
        }
        else if (restrictTarget instanceof String blockName) {
            int blockId = MaterialUtils.getBlockId(blockName, false);
            if (blockId >= 0) {
                targets.includeBlockIds.add(blockId);
            }
            targetName = blockName.toLowerCase(Locale.ROOT);
            targets.hasBlock = true;
        }
        if (targets.restrictCount > 0) {
            targets.restrict.append(", ");
        }
        targets.restrict.append(targetName);
        targets.restrictCount++;
        return true;
    }

    private static void appendIncludedMaterial(Material material, ResolvedPurgeTargets targets) {
        int blockId = MaterialUtils.getBlockId(material.name(), false);
        if (blockId >= 0) {
            targets.includeBlockIds.add(blockId);
        }
        int legacyId = BukkitAdapter.ADAPTER.getLegacyBlockId(material);
        if (legacyId > 0) {
            targets.includeBlockIds.add(legacyId);
        }
        targets.hasBlock = true;
    }

    private static boolean collectPurgeExcludeTargets(CommandSender player, Map<Object, Boolean> argExclude,
            List<String> argExcludeUsers, ResolvedPurgeTargets targets) {
        for (Object excludeTarget : argExclude.keySet()) {
            if (!(excludeTarget instanceof EntityType type)) {
                // Purge exclusions only support entity types (kills to keep).
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                        Phrase.INVALID_PARAMETER, "e:" + excludeTarget.toString().toLowerCase(Locale.ROOT)));
                return false;
            }
            String targetName = type.name().toLowerCase(Locale.ROOT);
            List<Integer> ids = type == EntityType.PLAYER ? List.of(0) : EntityUtils.getEntityIds(type);
            if (ids.isEmpty()) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + targetName));
                return false;
            }
            targets.excludeEntityIds.addAll(ids);
            if (targets.exclude.length() > 0) {
                targets.exclude.append(", ");
            }
            targets.exclude.append(targetName);
        }
        if (!argExclude.isEmpty() && targets.excludeEntityIds.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + targets.exclude));
            return false;
        }
        if (!argExcludeUsers.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "e:" + argExcludeUsers.get(0)));
            return false;
        }
        return true;
    }

    private static boolean validatePurgeTargetCombination(CommandSender player, String safeLabel, Integer[] argRadius,
            boolean killsOnly, ResolvedPurgeTargets targets) {
        // An exclusion alone must never turn “keep these mobs” into “delete everything else”.
        if (!targets.excludeEntityIds.isEmpty() && !targets.entity && !killsOnly) {
            Chat.sendMessage(player, Phrase.build(Phrase.USAGE_PURGE_ENTITY_FILTER));
            return false;
        }
        if (killsOnly && targets.hasBlock) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
            return false;
        }
        if (argRadius != null && !targets.hasBlock && !targets.entity && !killsOnly) {
            // A radius only limits block rows, so the purge must be restricted to them
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_PURGE_RADIUS, "/" + safeLabel)));
            return false;
        }
        return true;
    }

    private static void dispatchPurgeExecution(CommandSender player, String[] args, ParsedPurgeInputs inputs,
            ResolvedPurgeTargets targets, boolean killsOnly) {
        int purgeWorldId = inputs.argWid > 0 || inputs.argRadius == null
                ? inputs.argWid
                : WorldUtils.getWorldId(inputs.location.getWorld().getName());
        if (inputs.argRadius != null && purgeWorldId <= 0) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.INVALID_WORLD)).build());
            return;
        }
        boolean optimize = hasPurgeFlag(args, "#optimize");
        List<Integer> includeBlocks = List.copyOf(targets.includeBlockIds);
        List<Integer> includeEntities = List.copyOf(targets.includeEntityIds);
        List<Integer> excludeEntities = List.copyOf(targets.excludeEntityIds);
        long now = System.currentTimeMillis() / 1000L;
        PurgeFilter filter = new PurgeFilter(
                inputs.startTime > 0 ? now - inputs.startTime : 0,
                now - inputs.endTime,
                purgeWorldId,
                inputs.argRadius,
                includeBlocks,
                includeEntities,
                excludeEntities,
                killsOnly);
        if (optimize && (filter.isEventTargeted() || filter.worldId() > 0)) {
            Chat.sendMessage(player, Phrase.build(Phrase.INCOMPATIBLE_ACTION, "#optimize"));
            return;
        }
        if (hasPurgeFlag(args, "#preview")) {
            submitPurgePreview(player, filter, optimize, targets, killsOnly);
            return;
        }
        String worldName = resolvePurgeWorldDisplayName(args, inputs);
        String restrictKind = resolveRestrictSelector(targets.hasBlock, targets.entity);
        String restrictText = targets.restrict.toString();
        String excludeText = targets.exclude.toString();
        int restrictCount = targets.restrictCount;
        Runnable announce = () -> announcePurge(player, worldName, inputs.argRadius, restrictCount, restrictText, restrictKind, excludeEntities, excludeText);
        startPurgeWorkerThread(player, filter, optimize, announce);
    }

    private static boolean hasPurgeFlag(String[] args, String flag) {
        for (String arg : args) {
            if (arg != null && flag.equalsIgnoreCase(arg.trim())) {
                return true;
            }
        }
        return false;
    }

    private static String resolvePurgeWorldDisplayName(String[] args, ParsedPurgeInputs inputs) {
        if (inputs.argWid > 0) {
            return CommandParser.parseWorldName(args, false);
        }
        return inputs.argRadius != null ? inputs.location.getWorld().getName() : "#global";
    }

    private static String resolveRestrictSelector(boolean hasBlock, boolean entity) {
        if (hasBlock && entity) {
            return Selector.THIRD;
        }
        return entity ? Selector.SECOND : Selector.FIRST;
    }

    private static void submitPurgePreview(CommandSender player, PurgeFilter filter, boolean optimize,
            ResolvedPurgeTargets targets, boolean killsOnly) {
        if (optimize || (!targets.hasBlock && !targets.entity && !killsOnly)) {
            Chat.sendMessage(player, Phrase.build(Phrase.USAGE_PURGE_ENTITY_FILTER));
            return;
        }
        String prefix = ConfigHandler.prefix;
        var dialect = ConfigHandler.databaseType;
        String sql = "SELECT COUNT(*) FROM (SELECT 1 FROM " + prefix + "block WHERE "
                + filter.deleteCondition("block", prefix, dialect) + " LIMIT 1001) matched";
        OperationTiming.AsyncTimer previewTiming = OperationTiming.handoff(player, "/hp purge");
        if (!CommandExecutorPool.submitLookup(player, () -> runTimedPreview(player, sql, previewTiming))) {
            previewTiming.finish();
        }
    }

    private static void runTimedPreview(CommandSender player, String sql, OperationTiming.AsyncTimer previewTiming) {
        try {
            previewFilteredEvents(player, sql);
        }
        finally {
            previewTiming.finish();
        }
    }

    private static void startPurgeWorkerThread(CommandSender player, PurgeFilter filter, boolean optimize, Runnable announce) {
        OperationTiming.AsyncTimer purgeTiming = OperationTiming.handoff(player, "/hp purge");
        try {
            new Thread(() -> {
                try {
                    runPurge(player, filter, optimize, announce);
                }
                finally {
                    purgeTiming.finish();
                }
            }, "HyperProtect-Purge").start();
        }
        catch (RuntimeException | Error e) {
            purgeTiming.finish();
            throw e;
        }
    }

    private static void previewFilteredEvents(CommandSender player, String sql) {
        try (LookupThrottle.Claim claim = LookupThrottle.acquire(player, 100)) {
            if (claim == null) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
                return;
            }
            try (Connection connection = Database.getReadOnlyConnection()) {
                if (connection == null) {
                    Chat.sendMessage(player, Phrase.build(Phrase.DATABASE_BUSY));
                    return;
                }
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setQueryTimeout(10);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) throw new SQLException("Missing purge preview count");
                        int count = rows.getInt(1);
                        Chat.sendMessage(player, Phrase.build(Phrase.PURGE_PREVIEW_EVENTS, count > 1000 ? "1000+" : Integer.toString(count)));
                    }
                }
            }
        }
        catch (SQLException failure) {
            ErrorReporter.report(failure);
            Chat.sendMessage(player, Phrase.build(Phrase.PURGE_FAILED));
        }
    }

    static void runPurge(CommandSender player, PurgeFilter filter, boolean optimize, Runnable announce) {
        PurgeRunState state = new PurgeRunState();
        try {
            if (!preparePurgeExecution(player, filter, announce, state)) {
                return;
            }
            if (!executeLockedPurgeWork(player, filter, optimize, state)) {
                return;
            }
            completePurgeHandoff(state);
            EntitySpawnTracking.invalidateDatabaseVerification();
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_SUCCESS));
            sendPurgeRows(player, state.removed);
        }
        catch (Exception e) {
            handlePurgeException(player, state, e);
        }
        finally {
            cleanupPurgeExecution(state);
        }
    }

    private static boolean preparePurgeExecution(CommandSender player, PurgeFilter filter, Runnable announce, PurgeRunState state)
            throws InterruptedException, SQLException {
        requirePurgeNotCancelled();
        if (Consumer.isPersistenceHalted()) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        var selectedPool = ConfigHandler.databaseSnapshot().write();
        var selectedType = ConfigHandler.databaseType;
        state.retainedPrefix = ConfigHandler.prefix;
        state.lease = PurgeLease.acquire(selectedType, filter);
        Consumer.OperationStartResult startResult = state.lease.result();
        if (startResult != Consumer.OperationStartResult.STARTED) {
            Chat.sendGlobalMessage(player, Phrase.build(purgeLeaseFailurePhrase(startResult)));
            return false;
        }
        if (selectedPool != ConfigHandler.databaseSnapshot().write()
                || selectedType != ConfigHandler.databaseType
                || !state.retainedPrefix.equals(ConfigHandler.prefix)) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        activePurgeThread = Thread.currentThread();
        state.connection = openPurgeConnectionWithRetry(!state.lease.online());
        if (state.connection == null) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        requirePurgeNotCancelled();
        announce.run();
        return state.lease.online() || awaitConsumerPauseForExclusivePurge(player, state);
    }

    private static Phrase purgeLeaseFailurePhrase(Consumer.OperationStartResult startResult) {
        if (startResult == Consumer.OperationStartResult.PURGE_RUNNING) {
            return Phrase.PURGE_IN_PROGRESS;
        }
        if (startResult == Consumer.OperationStartResult.RELOAD_RUNNING) {
            return Phrase.DATABASE_BUSY;
        }
        return startResult == Consumer.OperationStartResult.PERSISTENCE_HALTED
                ? Phrase.DATABASE_PERSISTENCE_HALTED
                : Phrase.ROLLBACK_IN_PROGRESS;
    }

    private static Connection openPurgeConnectionWithRetry(boolean exclusive) throws InterruptedException {
        requirePurgeNotCancelled();
        for (int i = 0; i <= 5; i++) {
            requirePurgeNotCancelled();
            Connection connection = Database.openMaintenanceConnection(exclusive);
            if (connection != null) {
                return connection;
            }
            Thread.sleep(1000);
        }
        return null;
    }

    private static boolean awaitConsumerPauseForExclusivePurge(CommandSender player, PurgeRunState state)
            throws InterruptedException, SQLException {
        while (!Consumer.isPauseAcknowledged() && !Consumer.isPersistenceHalted()) {
            requirePurgeNotCancelled();
            if (!Consumer.isRunning()) {
                throw new SQLException("Consumer stopped before exclusive purge");
            }
            Thread.sleep(10);
        }
        if (Consumer.isPersistenceHalted()) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        Consumer.setMaintenancePaused(true);
        state.consumerPaused = true;
        return true;
    }

    private static boolean executeLockedPurgeWork(CommandSender player, PurgeFilter filter, boolean optimize, PurgeRunState state)
            throws Exception {
        requirePurgeNotCancelled();
        Connection connection = state.connection;
        try (AutoCloseable boundLock = Database.bindLockConnection(connection);
                RelationalDatabaseLock.LeaseScope leaseScope = Database.beginInProcessLeaseWork()) {
            Integer[] lastVersion = Patch.getDatabaseVersion(connection, true);
            boolean newVersion = VersionUtils.newVersion(lastVersion, VersionUtils.getInternalPluginVersion());
            if (newVersion && !ConfigHandler.EDITION_BRANCH.contains("-dev")) {
                Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_FAILED));
                return false;
            }
            state.purgeStarted = true;
            state.removed = executePrimaryPurgeDeletes(connection, player, filter, state.retainedPrefix, state.lease.online());
            state.removed += executePurgeOrphanCleanup(connection, filter, optimize, state.retainedPrefix);
            boolean pgDedupGcRan = runPostgresDedupGcIfNeeded(connection, optimize, state);
            state.deletesCompleted = true;
            runPurgeTableOptimization(connection, player, optimize, state.retainedPrefix, pgDedupGcRan);
            if (leaseScope != null) {
                leaseScope.close(connection);
            }
        }
        return true;
    }

    private static long executePrimaryPurgeDeletes(Connection connection, CommandSender player, PurgeFilter filter,
            String retainedPrefix, boolean onlinePostgresPurge) throws Exception {
        if (onlinePostgresPurge) {
            PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                    connection,
                    ConfigHandler.databaseType,
                    retainedPrefix,
                    filter,
                    PurgeCommand::requirePurgeNotCancelled);
            return summary.rowsDeleted() + summary.rollbackStateRowsDeleted() + summary.chunksOrPartitionsDropped();
        }
        if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL()) {
            return PostgresPurgeExecutor.executeScopedPurge(
                    connection,
                    ConfigHandler.databaseType,
                    retainedPrefix,
                    filter,
                    ConfigHandler.databaseTables,
                    PurgeCommand::requirePurgeNotCancelled);
        }
        return deleteRelationalRows(connection, player, filter);
    }

    private static long executePurgeOrphanCleanup(Connection connection, PurgeFilter filter, boolean optimize, String retainedPrefix)
            throws Exception {
        long removed = 0;
        if (optimize && ConfigHandler.databaseType != null) {
            if (ConfigHandler.databaseType.isMySQL()) {
                removed += sweepMySqlOrphans(connection, filter);
            }
            else if (ConfigHandler.databaseType.isPostgreSQL()) {
                removed += PostgresPurgeExecutor.sweepOrphanedEntities(
                        connection, retainedPrefix, filter, PurgeCommand::requirePurgeNotCancelled);
            }
        }
        // The orphan sweep cannot select by mob/material/radius. Leave unrelated tracking
        // records alone on a targeted purge; a subsequent retention purge can collect them.
        if (!filter.isEventTargeted()) {
            removed += deleteOrphanedEntityRows(connection, retainedPrefix, filter);
        }
        return removed;
    }

    private static boolean runPostgresDedupGcIfNeeded(Connection connection, boolean optimize, PurgeRunState state)
            throws Exception {
        if (!optimize || ConfigHandler.databaseType == null || !ConfigHandler.databaseType.isPostgreSQL()) {
            return false;
        }
        // Only dictionary GC needs to exclude consumer transactions and invalidate their caches.
        if (!state.consumerPaused) {
            Consumer.lockDatabaseMaintenanceInterruptibly();
        }
        try {
            state.removed += PostgresPurgeExecutor.gcOrphanedDedupMaps(
                    connection, ConfigHandler.databaseType, state.retainedPrefix, PurgeCommand::requirePurgeNotCancelled);
            return true;
        }
        finally {
            if (!state.consumerPaused) {
                Consumer.unlockDatabaseMaintenance();
            }
        }
    }

    private static void runPurgeTableOptimization(Connection connection, CommandSender player, boolean optimize,
            String retainedPrefix, boolean pgDedupGcRan) throws Exception {
        if (!optimize || ConfigHandler.databaseType == null) {
            return;
        }
        if (ConfigHandler.databaseType.isMySQL()) {
            optimizeMySqlTables(connection, player);
        }
        else if (ConfigHandler.databaseType.isPostgreSQL()) {
            optimizePostgresTables(connection, player, retainedPrefix, pgDedupGcRan);
        }
    }

    private static void completePurgeHandoff(PurgeRunState state) throws Exception {
        state.connection.close();
        state.connection = null;
        requirePurgeNotCancelled();
        if (state.lease.online()) {
            return;
        }
        try {
            Consumer.lockDatabaseMaintenanceInterruptibly();
            state.maintenanceLocked = true;
            if (!Database.awaitConnectionDrain(CONNECTION_DRAIN_TIMEOUT_MILLIS)) {
                throw new SQLException("Timed out waiting for active database connections before purge handoff");
            }
            requirePurgeNotCancelled();
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        }
        state.resumePersistence = false;
        state.handoffStarted = true;
        ConfigHandler.loadDatabase();
        state.handoffStarted = false;
        state.resumePersistence = true;
    }

    private static void handlePurgeException(CommandSender player, PurgeRunState state, Exception e) {
        boolean shutdownCancelled = shutdownCancellationRequested || e instanceof InterruptedException;
        boolean reloadRequired = false;
        if (state.handoffStarted) {
            Consumer.requireDatabaseReload();
            ConfigHandler.databaseReachable = false;
            reloadRequired = true;
        }
        if (shutdownCancelled) {
            Thread.currentThread().interrupt();
            return;
        }
        if (state.purgeStarted) {
            EntitySpawnTracking.invalidateDatabaseVerification();
        }
        if (state.deletesCompleted) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.PURGE_MAINTENANCE_FAILED));
            sendPurgeRows(player, state.removed);
        }
        else {
            Chat.sendGlobalMessage(player, Phrase.build(state.purgeStarted ? Phrase.PURGE_INCOMPLETE : Phrase.PURGE_FAILED));
        }
        if (reloadRequired) {
            Chat.sendGlobalMessage(player, Phrase.build(Phrase.RELOAD_FAILED));
        }
        ErrorReporter.report(e);
    }

    private static void cleanupPurgeExecution(PurgeRunState state) {
        if (state.connection != null) {
            try {
                state.connection.close();
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
        if (state.maintenanceLocked) {
            Consumer.unlockDatabaseMaintenance();
        }
        if (state.consumerPaused && state.resumePersistence && !Consumer.isPersistenceHalted()) {
            Consumer.setMaintenancePaused(false);
        }
        if (state.lease != null) {
            state.lease.close();
        }
        if (activePurgeThread == Thread.currentThread()) {
            activePurgeStatement = null;
            activePurgeThread = null;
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
        var pool = ConfigHandler.databaseSnapshot().write();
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
