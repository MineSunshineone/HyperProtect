package net.coreprotect.command;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.RollbackStateParser;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.command.parser.UserParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.ContainerRollback;
import net.coreprotect.database.Database;
import net.coreprotect.database.lookup.PlayerLookup;
import net.coreprotect.database.rollback.Rollback;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.model.rollback.SavedOrigin;
import net.coreprotect.model.rollback.SavedRollbackEntry;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.OperationTiming;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;

public class RollbackRestoreCommand {
    private static final Set<String> RESTORE_SUBCOMMANDS = Set.of("restore", "rs", "re");
    private static final Set<String> LOOKUP_ONLY_FLAGS = Set.of("#count", "#sum", "#summary", "count", "sum");
    private static final Set<Integer> SUPPORTED_ROLLBACK_ACTIONS = Set.of(
            LookupActions.BLOCK_BREAK,
            LookupActions.BLOCK_PLACE,
            LookupActions.ENTITY_KILL,
            LookupActions.ENTITY_SPAWN,
            LookupActions.CONTAINER,
            LookupActions.SIGN);

    private static final class RollbackParseContext {
        String[] args;
        Location location;
        List<String> argUuids;
        List<String> argUsers;
        Integer[] argRadius;
        int argNoisy;
        List<Integer> argAction;
        EntityActionFilter argEntityActionFilter;
        List<Object> argBlocks;
        Map<Object, Boolean> argExclude;
        List<String> argExcludeUsers;
        String timeDescription;
        long startTime;
        long endTime;
        int argWid;
        boolean worldedit;
        boolean forceglobal;
        int preview;
        int action;
        Integer resolvedContainerEntityId;
    }

    private static final class ResolvedExecutionWorld {
        final Location location;
        final boolean restrictWorld;

        ResolvedExecutionWorld(Location location, boolean restrictWorld) {
            this.location = location;
            this.restrictWorld = restrictWorld;
        }
    }

    public static void runCommand(CommandSender player, Command command, boolean permission, String[] args, Location argLocation, long forceStart, long forceEnd) {
        runCommand(player, command, permission, args, argLocation, forceStart, forceEnd, null);
    }

    public static void runCommand(CommandSender player, Command command, boolean permission, String[] args, Location argLocation, long forceStart, long forceEnd, List<Object> savedRollback) {
        // M1: Enforce permission BEFORE any argument parsing, world resolution, or maintenance state leaks.
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String[] safeArgs = args == null ? new String[0] : args;
        TimeParser.ParsedTime requestedTime = validateRollbackRawSyntax(player, safeArgs);
        if (requestedTime == null) {
            return;
        }
        RollbackParseContext ctx = parseRollbackContext(player, safeArgs, argLocation, requestedTime);
        if (ctx == null || !checkRollbackReadinessAndOptions(player, ctx)) {
            return;
        }
        if (!applyDefaultRollbackRadius(player, ctx, savedRollback)
                || !prepareRollbackScopeAndTargets(player, ctx, savedRollback)) {
            return;
        }
        if (ctx.startTime <= 0) {
            String selector = ctx.action == 0 ? Selector.SECOND : Selector.THIRD;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_TIME, selector));
            return;
        }
        submitRollbackTask(player, ctx, forceStart, forceEnd, savedRollback);
    }

    private static TimeParser.ParsedTime validateRollbackRawSyntax(CommandSender player, String[] args) {
        // H5: Reject oversized payloads and user-list bombs early.
        if (ParserUtils.isCommandLengthExceeded(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_TOO_LONG, Integer.toString(ParserUtils.MAX_COMMAND_TOTAL_LENGTH)));
            return null;
        }
        if (UserParser.exceedsUserLimit(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_LIMIT_EXCEEDED, Integer.toString(UserParser.MAX_USERS)));
            return null;
        }
        String invalidSyntaxArg = findInvalidRollbackSyntaxArgument(args);
        if (invalidSyntaxArg != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, invalidSyntaxArg));
            return null;
        }
        if (!CommandParser.validateCoordinates(player, args)) {
            return null;
        }
        TimeParser.ParsedTime requestedTime = TimeParser.parseDurationArguments(args);
        if (requestedTime.invalidArgument() != null) {
            sendInvalidRollbackTimeMessage(player, requestedTime);
            return null;
        }
        return requestedTime;
    }

    private static String findInvalidRollbackSyntaxArgument(String[] args) {
        String lookupOnlyFlag = findLookupOnlyFlag(args);
        if (lookupOnlyFlag != null) {
            return lookupOnlyFlag;
        }
        return CommandParser.findUnknownKeyValueArgument(args, false, false);
    }

    private static void sendInvalidRollbackTimeMessage(CommandSender player, TimeParser.ParsedTime requestedTime) {
        if (requestedTime.isInvalidTimeRange()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_TIME_RANGE, Phrase.build(Phrase.TIME_RANGE_EXAMPLE)));
            return;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, requestedTime.invalidArgument()));
    }

    private static RollbackParseContext parseRollbackContext(CommandSender player, String[] args, Location argLocation,
            TimeParser.ParsedTime requestedTime) {
        RollbackParseContext ctx = new RollbackParseContext();
        ctx.args = args;
        ctx.location = argLocation != null ? argLocation : CommandParser.parseLocation(player, args);
        ctx.argUuids = new ArrayList<>();
        ctx.argUsers = CommandParser.parseUsers(args);
        ctx.argRadius = CommandParser.parseRadius(args, player, ctx.location);
        ctx.argNoisy = CommandParser.parseNoisy(args);
        ActionParser.ParseResult actionResult = CommandParser.parseActions(args, false);
        ctx.argAction = actionResult.getActions();
        ctx.argEntityActionFilter = actionResult.getEntityActionFilter();
        ctx.argBlocks = CommandParser.parseRestricted(player, args, ctx.argAction);
        ctx.argExclude = CommandParser.parseExcluded(player, args, ctx.argAction);
        ctx.argExcludeUsers = CommandParser.parseExcludedUsers(player, args);
        ctx.timeDescription = requestedTime.description();
        long[] argTime = requestedTime.sortedSeconds();
        ctx.startTime = argTime[0];
        ctx.endTime = argTime[1];
        ctx.argWid = CommandParser.parseWorld(args, true, true);
        ctx.worldedit = CommandParser.parseWorldEdit(args);
        ctx.forceglobal = CommandParser.parseForceGlobal(args);
        ctx.preview = CommandParser.parsePreview(args);
        String corecommand = args.length > 0 && args[0] != null ? args[0].toLowerCase(Locale.ROOT) : "";
        ctx.action = RESTORE_SUBCOMMANDS.contains(corecommand) ? 1 : 0;

        if (ctx.argBlocks == null || ctx.argExclude == null || ctx.argExcludeUsers == null) {
            return null;
        }
        if (!CommandParser.validateTargetCombination(player, ctx.argBlocks, ctx.argExclude.keySet(), ctx.argAction, ctx.argEntityActionFilter, false)) {
            return null;
        }
        return ctx;
    }

    private static boolean checkRollbackReadinessAndOptions(CommandSender player, RollbackParseContext ctx) {
        if (!checkRollbackSystemAndWorldState(player, ctx)) {
            return false;
        }
        if (!checkRollbackPreviewAndActionFlags(player, ctx)) {
            return false;
        }
        return checkRollbackSelectionAndConcurrency(player, ctx);
    }

    private static boolean checkRollbackSystemAndWorldState(CommandSender player, RollbackParseContext ctx) {
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        if (ConfigHandler.purgeRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return false;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, true)) {
            return false;
        }
        if (ctx.argWid == -1) {
            String worldName = CommandParser.parseWorldName(ctx.args, true);
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.WORLD_NOT_FOUND, worldName));
            return false;
        }
        return true;
    }

    private static boolean checkRollbackPreviewAndActionFlags(CommandSender player, RollbackParseContext ctx) {
        if (ctx.preview > 0 && !(player instanceof Player)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PREVIEW_IN_GAME));
            return false;
        }
        if (ctx.preview > 0 && ctx.argAction.contains(LookupActions.SIGN)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
            return false;
        }
        if (ctx.argAction.contains(-1)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_ACTION));
            return false;
        }
        return true;
    }

    private static boolean checkRollbackSelectionAndConcurrency(CommandSender player, RollbackParseContext ctx) {
        if (ctx.worldedit && ctx.argRadius == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_SELECTION, "WorldEdit"));
            return false;
        }
        if (ctx.argRadius != null && ctx.argRadius[0] == -1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
            return false;
        }
        if (ConfigHandler.activeRollbacks.get(player.getName()) != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ROLLBACK_IN_PROGRESS));
            return false;
        }
        if (CommandThrottle.isThrottled(player, CommandThrottle.LOOKUP_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return false;
        }
        return true;
    }

    private static boolean applyDefaultRollbackRadius(CommandSender player, RollbackParseContext ctx, List<Object> savedRollback) {
        int defaultRadius = Config.getGlobal().DEFAULT_RADIUS;
        if (!shouldApplyDefaultRollbackRadius(player, ctx, defaultRadius, savedRollback)) {
            return true;
        }
        if (ctx.location == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
            return false;
        }
        int xmin = Util.clampCoordinate((long) ctx.location.getBlockX() - defaultRadius);
        int xmax = Util.clampCoordinate((long) ctx.location.getBlockX() + defaultRadius);
        int zmin = Util.clampCoordinate((long) ctx.location.getBlockZ() - defaultRadius);
        int zmax = Util.clampCoordinate((long) ctx.location.getBlockZ() + defaultRadius);
        ctx.argRadius = new Integer[] { defaultRadius, xmin, xmax, null, null, zmin, zmax, 0 };
        return true;
    }

    private static boolean shouldApplyDefaultRollbackRadius(CommandSender player, RollbackParseContext ctx,
            int defaultRadius, List<Object> savedRollback) {
        if (!(player instanceof Player || player instanceof BlockCommandSender)) {
            return false;
        }
        if (ctx.argRadius != null || defaultRadius <= 0 || ctx.forceglobal) {
            return false;
        }
        if (ctx.argAction.contains(LookupActions.ITEM) || ctx.argAction.contains(LookupActions.INSPECT_CONTAINER)) {
            return false;
        }
        return !isExactEntityContainerRollback(player, ctx.argUsers, savedRollback);
    }

    private static boolean isExactEntityContainerRollback(CommandSender player, List<String> argUsers, List<Object> savedRollback) {
        return argUsers.contains("#container")
                && (savedRollback != null || LookupCommand.resolveContainerEntityId(player.getName()) != null);
    }

    private static boolean prepareRollbackScopeAndTargets(CommandSender player, RollbackParseContext ctx, List<Object> savedRollback) {
        if (!validateRollbackUserAndRadiusPresence(player, ctx)) {
            return false;
        }
        if (!validateMaxRollbackRadius(player, ctx) || !validateRollbackActionCompatibility(player, ctx)) {
            return false;
        }
        if (!normalizeAndVerifyOnlineRollbackUsers(player, ctx)) {
            return false;
        }
        return resolveContainerRollbackTarget(player, ctx, savedRollback);
    }

    private static boolean validateRollbackUserAndRadiusPresence(CommandSender player, RollbackParseContext ctx) {
        if (ctx.argUsers.isEmpty() && (ctx.argWid > 0 || ctx.forceglobal) && ctx.argRadius == null) {
            String selector = ctx.action == 0 ? Selector.FIRST : Selector.SECOND;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ROLLBACK_USER, selector));
            return false;
        }
        if (!applyRollbackInventoryAndTntDefaults(player, ctx)) {
            return false;
        }
        boolean missingRadius = ctx.argRadius == null && (ctx.argUsers.isEmpty() || ctx.argUsers.contains("#global"));
        if (missingRadius) {
            String selector = ctx.action == 0 ? Selector.FIRST : Selector.SECOND;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ROLLBACK_RADIUS, selector));
            return false;
        }
        return true;
    }

    private static boolean applyRollbackInventoryAndTntDefaults(CommandSender player, RollbackParseContext ctx) {
        if (LookupActions.isInventoryLookup(ctx.argAction)) {
            if (ctx.argUsers.isEmpty() || ctx.argUsers.stream().anyMatch(user -> user != null && user.startsWith("#"))) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ACTION_USER));
                return false;
            }
            ctx.argExclude.put(Material.FIRE, false);
            ctx.argExclude.put(Material.WATER, false);
            ctx.argExclude.put(Material.FARMLAND, false);
            ctx.argExcludeUsers.add("#hopper");
            return true;
        }
        if (shouldExcludeTntByDefault(ctx)) {
            ctx.argExclude.put(Material.TNT, true);
        }
        return true;
    }

    private static boolean shouldExcludeTntByDefault(RollbackParseContext ctx) {
        if (ctx.argAction.contains(LookupActions.CONTAINER) || ctx.argAction.contains(LookupActions.SIGN)) {
            return false;
        }
        return Config.getGlobal().EXCLUDE_TNT
                && !ctx.argExclude.containsKey(Material.TNT)
                && !ctx.argBlocks.contains(Material.TNT);
    }

    private static boolean validateMaxRollbackRadius(CommandSender player, RollbackParseContext ctx) {
        Integer maxRadius = Config.getGlobal().MAX_RADIUS;
        if (ctx.argRadius != null && maxRadius > 0 && ctx.argRadius[0] > maxRadius) {
            String maxSelector = ctx.action == 0 ? Selector.SECOND : Selector.THIRD;
            String globalSelector = ctx.action == 0 ? Selector.FIRST : Selector.SECOND;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MAXIMUM_RADIUS, maxRadius.toString(), maxSelector));
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.GLOBAL_ROLLBACK, "r:#global", globalSelector));
            return false;
        }
        return true;
    }

    private static boolean validateRollbackActionCompatibility(CommandSender player, RollbackParseContext ctx) {
        if (ctx.argAction.isEmpty()) {
            return true;
        }
        if (ctx.argAction.contains(LookupActions.CONTAINER) && !validateContainerActionOptions(player, ctx)) {
            return false;
        }
        if (!isSupportedRollbackActionCombination(ctx.argAction)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ACTION_NOT_SUPPORTED));
            return false;
        }
        return true;
    }

    private static boolean validateContainerActionOptions(CommandSender player, RollbackParseContext ctx) {
        if (ctx.argUsers.contains("#global") || (ctx.argUsers.isEmpty() && ctx.argRadius == null)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ACTION_USER));
            return false;
        }
        if (ctx.preview > 0) {
            String selector = !ctx.argAction.contains(LookupActions.ITEM) ? Selector.FIRST : Selector.SECOND;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PREVIEW_TRANSACTION, selector));
            return false;
        }
        return true;
    }

    private static boolean isSupportedRollbackActionCombination(List<Integer> argAction) {
        if (argAction.contains(LookupActions.SESSION)) {
            return false;
        }
        if (argAction.contains(LookupActions.ITEM) && !argAction.contains(LookupActions.CONTAINER)) {
            return false;
        }
        for (Integer action : argAction) {
            if (action != null && SUPPORTED_ROLLBACK_ACTIONS.contains(action)) {
                return true;
            }
        }
        return false;
    }

    private static boolean normalizeAndVerifyOnlineRollbackUsers(CommandSender player, RollbackParseContext ctx) {
        if (ctx.argUsers.isEmpty()) {
            ctx.argUsers.add("#global");
        }
        boolean inventoryLookup = LookupActions.isInventoryLookup(ctx.argAction);
        for (int index = 0; index < ctx.argUsers.size(); index++) {
            String ruser = resolveExactPlayerName(ctx.argUsers.get(index));
            ctx.argUsers.set(index, ruser);
            if (inventoryLookup && !isOnlinePlayer(ruser)) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_OFFLINE, ruser));
                return false;
            }
        }
        return true;
    }

    private static String resolveExactPlayerName(String username) {
        if (Bukkit.getServer() == null) {
            return username;
        }
        Player exactMatch = Bukkit.getServer().getPlayerExact(username);
        return exactMatch != null ? exactMatch.getName() : username;
    }

    private static boolean isOnlinePlayer(String username) {
        Player onlineUser = Bukkit.getServer().getPlayer(username);
        return onlineUser != null && onlineUser.isOnline();
    }

    private static boolean resolveContainerRollbackTarget(CommandSender player, RollbackParseContext ctx, List<Object> savedRollback) {
        SavedRollbackEntry savedEntry = savedRollback != null ? ConfigHandler.savedRollbackStore().entryFor(player, savedRollback) : null;
        RollbackRowSnapshot preResolvedSnapshot = savedEntry != null ? savedEntry.snapshot() : null;
        ctx.resolvedContainerEntityId = savedEntry != null ? savedEntry.containerEntityId() : null;
        if (!ctx.argUsers.contains("#container")) {
            return true;
        }
        if (ctx.argAction.contains(LookupActions.ITEM)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_USERNAME, "#container"));
            return false;
        }
        if (savedRollback != null) {
            return resolveSavedContainerRollbackTarget(player, ctx, preResolvedSnapshot);
        }
        return resolveLiveContainerRollbackTarget(player, ctx);
    }

    private static boolean resolveSavedContainerRollbackTarget(CommandSender player, RollbackParseContext ctx,
            RollbackRowSnapshot preResolvedSnapshot) {
        if (ctx.preview > 0) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PREVIEW_TRANSACTION, Selector.FIRST));
            return false;
        }
        reconcileSavedContainerEntityId(ctx, preResolvedSnapshot);
        boolean requiresSavedLocation = preResolvedSnapshot == null
                ? ctx.resolvedContainerEntityId == null
                : (!preResolvedSnapshot.isEmpty() && preResolvedSnapshot.containerRowIds().length > 0);
        if (requiresSavedLocation && ctx.location == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_CONTAINER));
            return false;
        }
        ctx.argAction.add(LookupActions.INSPECT_CONTAINER);
        ctx.argRadius = null;
        ctx.argWid = 0;
        return true;
    }

    private static void reconcileSavedContainerEntityId(RollbackParseContext ctx, RollbackRowSnapshot preResolvedSnapshot) {
        if (preResolvedSnapshot == null) {
            return;
        }
        if (preResolvedSnapshot.entityContainerRowIds().length > 0 && preResolvedSnapshot.containerRowIds().length == 0) {
            if (ctx.resolvedContainerEntityId == null) {
                ctx.resolvedContainerEntityId = 0;
            }
        }
        else if (preResolvedSnapshot.containerRowIds().length > 0) {
            ctx.resolvedContainerEntityId = null;
        }
    }

    private static boolean resolveLiveContainerRollbackTarget(CommandSender player, RollbackParseContext ctx) {
        StandardLookupRequest.Scope container = LookupCommand.containerScope(player.getName());
        if (container == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_CONTAINER));
            return false;
        }
        if (ctx.preview > 0) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PREVIEW_TRANSACTION, Selector.FIRST));
            return false;
        }
        String containerWorldName = WorldUtils.getWorldName(container.worldId);
        World containerWorld = Bukkit.getServer().getWorld(containerWorldName);
        if (containerWorld == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.WORLD_NOT_FOUND, containerWorldName));
            return false;
        }
        ctx.argAction.add(LookupActions.INSPECT_CONTAINER);
        ctx.argRadius = null;
        ctx.argWid = 0;
        Location containerLocation = container.location();
        if (containerLocation == null) {
            containerLocation = new Location(containerWorld, container.x, container.y, container.z);
        }
        else {
            containerLocation.setWorld(containerWorld);
        }
        ctx.location = containerLocation;
        ctx.resolvedContainerEntityId = LookupCommand.resolveContainerEntityId(player.getName());
        return true;
    }

    private static void submitRollbackTask(CommandSender player, RollbackParseContext ctx, long forceStart, long forceEnd,
            List<Object> savedRollback) {
        long unixtimestamp = System.currentTimeMillis() / 1000L;
        long timeStart = forceStart > 0 ? forceStart : (unixtimestamp - ctx.startTime);
        long timeEnd = forceStart > 0 ? forceEnd : resolveComputedEndTime(unixtimestamp, ctx.endTime, ctx.preview);
        Runnable release = null;
        OperationTiming.AsyncTimer timing = null;
        boolean submitted = false;
        try {
            SavedOrigin operationOrigin = SavedOrigin.capture(player, ConfigHandler.savedRollbackStore().generation());
            LookupThrottle.Claim claim = LookupThrottle.acquire(player, 100);
            if (claim == null) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
                return;
            }
            release = claim::close;
            String name = player.getName();
            Consumer.OperationStartResult startResult = Consumer.claimRollback(name, ctx.preview == 0);
            if (startResult != Consumer.OperationStartResult.STARTED) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(rollbackClaimFailurePhrase(startResult)));
                return;
            }
            release = createIdempotentRollbackReleaser(name, Consumer.consumeRollbackClaim(name), claim);
            timing = OperationTiming.handoff(player, ctx.action == 0 ? "/hp rollback" : "/hp restore");
            RollbackExecutionTask task = new RollbackExecutionTask(
                    player, ctx, timeStart, timeEnd, savedRollback, operationOrigin, release, timing);
            submitted = CommandExecutorPool.submitRollback(player, task);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        finally {
            if (!submitted && release != null) {
                finishRollbackTask(release, timing);
            }
        }
    }

    private static void finishRollbackTask(Runnable release, OperationTiming.AsyncTimer timing) {
        try {
            release.run();
        }
        finally {
            if (timing != null) {
                timing.finish();
            }
        }
    }

    private static long resolveComputedEndTime(long unixtimestamp, long endTime, int preview) {
        if (endTime > 0) {
            return unixtimestamp - endTime;
        }
        return preview == 1 ? unixtimestamp : 0;
    }

    private static Phrase rollbackClaimFailurePhrase(Consumer.OperationStartResult startResult) {
        if (startResult == Consumer.OperationStartResult.PURGE_RUNNING) {
            return Phrase.PURGE_IN_PROGRESS;
        }
        if (startResult == Consumer.OperationStartResult.PERSISTENCE_HALTED) {
            return Phrase.DATABASE_PERSISTENCE_HALTED;
        }
        return startResult == Consumer.OperationStartResult.RELOAD_RUNNING
                ? Phrase.DATABASE_BUSY
                : Phrase.ROLLBACK_IN_PROGRESS;
    }

    private static Runnable createIdempotentRollbackReleaser(String name, Consumer.RollbackClaim rollbackClaim,
            LookupThrottle.Claim throttleClaim) {
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            try {
                if (rollbackClaim != null) {
                    rollbackClaim.release();
                }
                else {
                    Consumer.releaseRollback(name);
                }
            }
            finally {
                throttleClaim.close();
            }
        };
    }

    private static final class RollbackExecutionTask implements Runnable {
        private final CommandSender player;
        private final RollbackParseContext ctx;
        private final long timeStart;
        private final long timeEnd;
        private final List<Object> savedRollback;
        private final SavedOrigin operationOrigin;
        private final Runnable releaseRollback;
        private final OperationTiming.AsyncTimer timing;

        RollbackExecutionTask(CommandSender player, RollbackParseContext ctx, long timeStart, long timeEnd,
                List<Object> savedRollback, SavedOrigin operationOrigin, Runnable releaseRollback, OperationTiming.AsyncTimer timing) {
            this.player = player;
            this.ctx = ctx;
            this.timeStart = timeStart;
            this.timeEnd = timeEnd;
            this.savedRollback = savedRollback;
            this.operationOrigin = operationOrigin;
            this.releaseRollback = releaseRollback;
            this.timing = timing;
        }

        @Override
        public void run() {
            try {
                execute();
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                finishRollbackTask(this.releaseRollback, this.timing);
            }
        }

        private void execute() throws Exception {
            RollbackRowSnapshot replaySnapshot = this.savedRollback != null
                    ? ConfigHandler.savedRollbackStore().snapshotFor(this.player, this.savedRollback)
                    : null;
            if (!awaitAndValidateReplayOrigin(replaySnapshot)) {
                return;
            }
            try (Connection connection = Database.openMaintenanceConnection(false);
                    Statement statement = connection == null ? null : connection.createStatement()) {
                if (connection == null) {
                    Chat.sendMessage(this.player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
                    return;
                }
                configureRollbackQueryTimeout(statement);
                executeConnectedRollback(connection, statement, replaySnapshot);
            }
        }

        private boolean awaitAndValidateReplayOrigin(RollbackRowSnapshot replaySnapshot) {
            if (this.savedRollback == null) {
                return true;
            }
            if (!isSavedOriginCurrent()) {
                return false;
            }
            if (replaySnapshot != null && !replaySnapshot.isEmpty()) {
                boolean published = Consumer.awaitPendingRollbackPublications(5_000L, () -> !isSavedOriginCurrent());
                if (!isSavedOriginCurrent()) {
                    return false;
                }
                if (!published) {
                    Chat.sendMessage(this.player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
                    return false;
                }
            }
            return true;
        }

        private boolean isSavedOriginCurrent() {
            return this.operationOrigin.isCurrent(this.player, ConfigHandler.savedRollbackStore())
                    && ConfigHandler.savedRollbackStore().isOriginCurrent(this.player, this.savedRollback);
        }

        private void executeConnectedRollback(Connection connection, Statement statement, RollbackRowSnapshot replaySnapshot)
                throws Exception {
            String badUser;
            try {
                badUser = findInvalidRollbackDatabaseUser(connection);
            }
            catch (SQLException failure) {
                Database.reportDatabaseFailure(failure);
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
                return;
            }
            if (badUser != null) {
                Chat.sendMessage(this.player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_NOT_FOUND, badUser));
                return;
            }
            ResolvedExecutionWorld resolvedWorld = resolveExecutionWorld();
            if (resolvedWorld == null) {
                return;
            }
            String userLabel = formatRollbackUserLabel(resolvedWorld);
            BooleanSupplier admission = prepareRollbackAdmission(userLabel);
            RollbackRowSnapshot.Builder snapshotBuilder = this.ctx.preview == 0 ? RollbackRowSnapshot.builder() : null;
            Runnable releaseBeforeCompletion = () -> rememberAndReleaseRollback(snapshotBuilder);
            dispatchDatabaseRollback(statement, resolvedWorld, admission, replaySnapshot, snapshotBuilder, releaseBeforeCompletion);
        }

        private String findInvalidRollbackDatabaseUser(Connection connection) throws Exception {
            String missingTarget = findMissingTargetUser(connection, this.ctx.argUsers);
            if (missingTarget != null) {
                return missingTarget;
            }
            return PlayerLookup.findInvalidExcludedUser(connection, this.ctx.argExcludeUsers);
        }

        private ResolvedExecutionWorld resolveExecutionWorld() {
            boolean restrictWorld = this.ctx.argRadius != null && this.ctx.location != null;
            Location location = this.ctx.location;
            if (this.ctx.argWid > 0) {
                restrictWorld = true;
                String worldName = WorldUtils.getWorldName(this.ctx.argWid);
                World world = Bukkit.getServer().getWorld(worldName);
                if (world == null) {
                    Chat.sendMessage(this.player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.WORLD_NOT_FOUND, worldName));
                    return null;
                }
                location = new Location(world, 0, 0, 0);
            }
            return new ResolvedExecutionWorld(location, restrictWorld);
        }

        private String formatRollbackUserLabel(ResolvedExecutionWorld resolvedWorld) {
            StringBuilder users = new StringBuilder();
            for (String value : this.ctx.argUsers) {
                String displayValue = "#global".equalsIgnoreCase(value) ? value : LocalizedNames.formatActorPlain(value);
                if (users.length() > 0) {
                    users.append(", ");
                }
                users.append(displayValue);
            }
            String userLabel = users.toString();
            if ("#global".equals(userLabel) && resolvedWorld.restrictWorld) {
                // chat output only, don't pass into any functions
                Location location = resolvedWorld.location;
                String worldLabel = (location != null && location.getWorld() != null)
                        ? location.getWorld().getName()
                        : WorldUtils.getWorldName(this.ctx.argWid);
                return "#" + worldLabel;
            }
            return userLabel;
        }

        private BooleanSupplier prepareRollbackAdmission(String userLabel) {
            if (this.savedRollback == null) {
                sendStarted(this.player, userLabel, this.ctx.preview, this.ctx.action);
                return null;
            }
            return () -> admitSavedRollback(userLabel);
        }

        private boolean admitSavedRollback(String userLabel) {
            if (!this.operationOrigin.isCurrent(this.player, ConfigHandler.savedRollbackStore())
                    || !consumeSavedRollback(this.player, this.savedRollback)) {
                Chat.sendMessage(this.player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.ROLLBACK_ABORTED));
                return false;
            }
            sendStarted(this.player, userLabel, this.ctx.preview, this.ctx.action);
            return true;
        }

        private void rememberAndReleaseRollback(RollbackRowSnapshot.Builder snapshotBuilder) {
            try {
                if (this.ctx.preview < 2) {
                    List<Object> list = new ArrayList<>();
                    list.add(this.timeStart);
                    list.add(this.timeEnd);
                    list.add(this.ctx.args);
                    list.add(this.ctx.location);
                    RollbackRowSnapshot capturedSnapshot = snapshotBuilder != null ? snapshotBuilder.build() : null;
                    SavedRollbackEntry entry = new SavedRollbackEntry(
                            list, this.operationOrigin, this.ctx.preview == 1, capturedSnapshot, this.ctx.resolvedContainerEntityId);
                    ConfigHandler.savedRollbackStore().rememberIfCurrent(this.player, entry, ConfigHandler.lastRollback);
                }
            }
            finally {
                this.releaseRollback.run();
            }
        }

        private void dispatchDatabaseRollback(Statement statement, ResolvedExecutionWorld resolvedWorld,
                BooleanSupplier admission, RollbackRowSnapshot replaySnapshot,
                RollbackRowSnapshot.Builder snapshotBuilder, Runnable releaseBeforeCompletion) {
            boolean verbose = this.ctx.argNoisy == 1;
            if (shouldUseContainerRollback(this.ctx.argAction, replaySnapshot, this.ctx.resolvedContainerEntityId, resolvedWorld.location)) {
                ContainerRollback.performContainerRollbackRestore(
                        statement, this.player, this.ctx.argUuids, this.ctx.argUsers, this.ctx.timeDescription,
                        this.ctx.argBlocks, this.ctx.argExclude, this.ctx.argExcludeUsers, this.ctx.argAction,
                        resolvedWorld.location, this.ctx.argRadius, this.timeStart, this.timeEnd,
                        resolvedWorld.restrictWorld, false, verbose, this.ctx.action,
                        admission, replaySnapshot, snapshotBuilder, releaseBeforeCompletion);
                return;
            }
            Rollback.performRollbackRestore(
                    statement, this.player, this.ctx.argUuids, this.ctx.argUsers, this.ctx.timeDescription,
                    this.ctx.argBlocks, this.ctx.argExclude, this.ctx.argExcludeUsers, this.ctx.argAction,
                    this.ctx.argEntityActionFilter, resolvedWorld.location, this.ctx.argRadius,
                    this.timeStart, this.timeEnd, resolvedWorld.restrictWorld, false, verbose,
                    this.ctx.action, this.ctx.preview, admission, replaySnapshot, snapshotBuilder, releaseBeforeCompletion);
        }
    }

    private static void configureRollbackQueryTimeout(Statement statement) {
        if (statement == null) {
            return;
        }
        try {
            statement.setQueryTimeout(300);
        }
        catch (Exception ignored) {
            // Some JDBC drivers do not support query timeouts
        }
    }

    private static String findMissingTargetUser(Connection connection, List<String> rollbackUsers) throws Exception {
        if (rollbackUsers.isEmpty()) {
            return "";
        }
        for (String check : rollbackUsers) {
            if (!check.equals("#global") && !check.equals("#container") && !PlayerLookup.playerExists(connection, check)) {
                return check;
            }
        }
        return null;
    }

    private static void sendStarted(CommandSender sender, String users, int preview, int action) {
        String prefix = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- ";
        if (preview == 2) {
            Chat.sendMessage(sender, prefix + Phrase.build(Phrase.PREVIEW_CANCELLING));
        }
        else {
            String selector = preview == 1 ? Selector.THIRD : action == 0 ? Selector.FIRST : Selector.SECOND;
            Chat.sendMessage(sender, prefix + Phrase.build(Phrase.ROLLBACK_STARTED, users, selector));
        }
    }

    private static boolean shouldUseContainerRollback(List<Integer> actionList, RollbackRowSnapshot replaySnapshot, Integer savedContainerEntityId, Location location) {
        if (!actionList.contains(LookupActions.INSPECT_CONTAINER)) {
            return false;
        }
        if (replaySnapshot != null) {
            if (replaySnapshot.isEmpty()) {
                return location != null && location.getWorld() != null && savedContainerEntityId == null;
            }
            if (replaySnapshot.entityContainerRowIds().length > 0 && replaySnapshot.containerRowIds().length == 0) {
                return false;
            }
            if (replaySnapshot.containerRowIds().length > 0) {
                return true;
            }
        }
        return savedContainerEntityId == null;
    }

    private static boolean consumeSavedRollback(CommandSender sender, List<Object> savedRollback) {
        return ConfigHandler.savedRollbackStore().consumeIfCurrent(sender, savedRollback, ConfigHandler.lastRollback);
    }

    private static String findLookupOnlyFlag(String[] args) {
        if (args == null) {
            return null;
        }
        for (int index = 1; index < args.length; index++) {
            String raw = args[index];
            String argument = ParserUtils.normalize(raw);
            if (LOOKUP_ONLY_FLAGS.contains(argument) || RollbackStateParser.isModifier(argument)) {
                return raw.trim();
            }
        }
        return null;
    }
}
