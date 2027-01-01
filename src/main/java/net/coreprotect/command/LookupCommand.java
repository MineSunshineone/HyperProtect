package net.coreprotect.command;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.command.lookup.BlockLookupThread;
import net.coreprotect.command.lookup.ChestTransactionLookupThread;
import net.coreprotect.command.lookup.EntityInteractionLookupThread;
import net.coreprotect.command.lookup.LookupWorker;
import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.command.parser.MessageFilterParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.RollbackStateParser;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.command.parser.UserParser;
import net.coreprotect.command.parser.WorldParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupOutputMode;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.lookup.PageRequest;
import net.coreprotect.model.lookup.RowAmountRange;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public class LookupCommand {
    private static final String PAGE_PREFIX = "page:";
    private static final Map<Integer, String> LOOKUP_ACTION_PERMISSIONS = Map.of(
            LookupActions.INTERACTION, "coreprotect.lookup.click",
            LookupActions.ENTITY_KILL, "coreprotect.lookup.kill",
            LookupActions.ENTITY_SPAWN, "coreprotect.lookup.spawn",
            LookupActions.CHAT, "coreprotect.lookup.chat",
            LookupActions.COMMAND, "coreprotect.lookup.command",
            LookupActions.SESSION, "coreprotect.lookup.session",
            LookupActions.USERNAME, "coreprotect.lookup.username",
            LookupActions.SIGN, "coreprotect.lookup.sign");
    private static final Set<Integer> TEXT_OR_SESSION_ACTIONS = Set.of(
            LookupActions.CHAT,
            LookupActions.COMMAND,
            LookupActions.SESSION,
            LookupActions.USERNAME,
            LookupActions.SIGN);
    private static final Set<Integer> ROLLBACK_STATE_INCOMPATIBLE_ACTIONS = Set.of(
            LookupActions.CHAT,
            LookupActions.COMMAND,
            LookupActions.SESSION,
            LookupActions.USERNAME);
    private static final Set<Integer> CONTAINER_USER_INCOMPATIBLE_ACTIONS = Set.of(
            LookupActions.CHAT,
            LookupActions.COMMAND,
            LookupActions.SESSION,
            LookupActions.USERNAME,
            LookupActions.SIGN,
            LookupActions.ITEM);

    private static final class LookupParseContext {
        String[] args;
        int rawArgCount;
        MessageFilterParser.ParseResult messageFilterResult;
        List<String> argFilters;
        RowAmountRange amountRange;
        TimeParser.ParsedTime requestedTime;
        String worldFilterName;
        int argWid;
        String pendingWorldName;
        Location location;
        List<String> argUsers;
        Integer[] argRadius;
        List<Integer> argAction;
        EntityActionFilter argEntityActionFilter;
        List<Object> argBlocks;
        Map<Object, Boolean> argExclude;
        List<String> argExcludeUsers;
        long startTime;
        long endTime;
        PageRequest filteredPage;
        LookupOutputMode outputMode;
        LookupRollbackState rollbackState;
        boolean worldedit;
        boolean forceglobal;
        boolean pageLookup;
        boolean nearCommand;
        boolean customNearScope;
        boolean implicitNearBlocks;
        int rows;
        int requestedPage;
    }

    private static final class LookupCoordinates {
        int x;
        int y;
        int z;
        int wid;
    }

    protected static void runPage(CommandSender player, Command command, String label, boolean permission, String[] subArgs) {
        String[] safeSubArgs = subArgs == null ? new String[0] : subArgs;
        String[] fullArgs = new String[safeSubArgs.length + 1];
        fullArgs[0] = "page";
        System.arraycopy(safeSubArgs, 0, fullArgs, 1, safeSubArgs.length);
        runCommand(player, command, label, permission, fullArgs);
    }

    public static void runCommand(CommandSender player, Command command, boolean permission, String[] args) {
        runCommand(player, command, resolveLabel(null, command), permission, args);
    }

    public static void runCommand(CommandSender player, Command command, String label, boolean permission, String[] args) {
        String safeLabel = resolveLabel(label, command);
        if (args == null || args.length == 0) {
            handleEmptyLookupArgs(player, safeLabel, permission);
            return;
        }
        int resultc = args.length;
        if (handlePagination(player, command, safeLabel, permission, args)) {
            return;
        }
        // M1 & M3: Strictly enforce permission BEFORE any argument parsing, world lookup, or maintenance check.
        // Inspect permission only allows paginating an existing inspect session (handled in handlePagination above).
        if (!permission) {
            sendNoPermission(player);
            return;
        }
        LookupParseContext ctx = parseLookupContext(player, safeLabel, args, resultc);
        if (ctx == null) {
            return;
        }
        if (!validateLookupExecution(player, safeLabel, ctx)) {
            return;
        }
        dispatchParsedLookup(player, command, safeLabel, permission, ctx);
    }

    private static void handleEmptyLookupArgs(CommandSender player, String safeLabel, boolean permission) {
        if (!permission) {
            sendNoPermission(player);
            return;
        }
        sendLookupUsage(player, safeLabel);
    }

    private static LookupParseContext parseLookupContext(CommandSender player, String safeLabel, String[] rawArgs, int resultc) {
        if (!checkLookupPayloadBounds(player, rawArgs)) {
            return null;
        }
        LookupParseContext ctx = new LookupParseContext();
        ctx.rawArgCount = resultc;
        ctx.messageFilterResult = CommandParser.parseMessageFilters(rawArgs);
        ctx.argFilters = ctx.messageFilterResult.getFilters();
        if (!extractCountRangeArgs(player, ctx.messageFilterResult.getArguments(), ctx)) {
            return null;
        }
        if (!validateLookupRawSyntaxAndTime(player, ctx)) {
            return null;
        }
        resolveLookupWorldFilter(ctx);
        if (!populateParsedLookupFields(player, safeLabel, ctx)) {
            return null;
        }
        return ctx;
    }

    private static boolean checkLookupPayloadBounds(CommandSender player, String[] args) {
        // H5: Reject oversized command payloads and user-list bombs early.
        if (ParserUtils.isCommandLengthExceeded(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_TOO_LONG, Integer.toString(ParserUtils.MAX_COMMAND_TOTAL_LENGTH)));
            return false;
        }
        if (UserParser.exceedsUserLimit(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_LIMIT_EXCEEDED, Integer.toString(UserParser.MAX_USERS)));
            return false;
        }
        return true;
    }

    private static boolean extractCountRangeArgs(CommandSender player, String[] filterStrippedArgs, LookupParseContext ctx) {
        List<String> remaining = new ArrayList<>();
        for (String arg : filterStrippedArgs) {
            String token = ParserUtils.normalize(arg);
            // The existing c:x,z and c:x,y,z coordinate syntax remains unchanged.
            if (isCountRangeToken(token)) {
                if (!applyCountRangeToken(player, arg, token, ctx)) {
                    return false;
                }
            }
            else {
                remaining.add(arg);
            }
        }
        ctx.args = remaining.toArray(String[]::new);
        return true;
    }

    private static boolean isCountRangeToken(String token) {
        return token.startsWith("count:") || (token.startsWith("c:") && token.length() > 2 && !token.contains(","));
    }

    private static boolean applyCountRangeToken(CommandSender player, String rawArg, String token, LookupParseContext ctx) {
        try {
            if (ctx.amountRange != null) {
                throw new IllegalArgumentException("Duplicate count range");
            }
            ctx.amountRange = RowAmountRange.parse(token.substring(token.indexOf(':') + 1));
            return true;
        }
        catch (IllegalArgumentException invalid) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, rawArg));
            return false;
        }
    }

    private static boolean validateLookupRawSyntaxAndTime(CommandSender player, LookupParseContext ctx) {
        String unknownArgument = CommandParser.findUnknownKeyValueArgument(ctx.args, true, true);
        if (unknownArgument != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, unknownArgument));
            return false;
        }
        if (!CommandParser.validateCoordinates(player, ctx.args)) {
            return false;
        }
        ctx.requestedTime = TimeParser.parseDurationArguments(ctx.args);
        if (ctx.requestedTime.invalidArgument() != null) {
            sendInvalidLookupTime(player, ctx.requestedTime);
            return false;
        }
        return true;
    }

    private static void sendInvalidLookupTime(CommandSender player, TimeParser.ParsedTime requestedTime) {
        if (requestedTime.isInvalidTimeRange()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_TIME_RANGE, Phrase.build(Phrase.TIME_RANGE_EXAMPLE)));
            return;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, requestedTime.invalidArgument()));
    }

    private static void resolveLookupWorldFilter(LookupParseContext ctx) {
        ctx.worldFilterName = WorldParser.parseWorldFilterName(ctx.args, true);
        if (isNullOrEmpty(ctx.worldFilterName)) {
            return;
        }
        ctx.argWid = ConfigHandler.worlds.getOrDefault(ctx.worldFilterName, -1);
        if (ctx.argWid <= 0 && isRuntimeReadyForWorldMatch()) {
            ctx.argWid = WorldUtils.matchWorld("#" + ctx.worldFilterName);
            if (ctx.argWid <= 0) {
                ctx.pendingWorldName = ctx.worldFilterName;
            }
        }
    }

    private static boolean isRuntimeReadyForWorldMatch() {
        return !CoreProtectRuntime.hasBoundActiveRuntime() || CoreProtectRuntime.active().isReadyForCommand();
    }

    private static boolean populateParsedLookupFields(CommandSender player, String safeLabel, LookupParseContext ctx) {
        ctx.location = LocationParser.parseLocation(player, ctx.args, ctx.argWid);
        ctx.argUsers = CommandParser.parseUsers(ctx.args);
        ctx.argRadius = CommandParser.parseRadius(ctx.args, player, ctx.location);
        ActionParser.ParseResult actionResult = CommandParser.parseActions(ctx.args, true);
        String incompatibleAction = actionResult.getIncompatibleAction();
        if (incompatibleAction != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "a:" + incompatibleAction));
            return false;
        }
        ctx.argAction = actionResult.getActions();
        ctx.argEntityActionFilter = actionResult.getEntityActionFilter();
        ctx.argBlocks = CommandParser.parseRestricted(player, ctx.args, ctx.argAction);
        ctx.argExclude = CommandParser.parseExcluded(player, ctx.args, ctx.argAction);
        ctx.argExcludeUsers = CommandParser.parseExcludedUsers(player, ctx.args);
        long[] argTime = ctx.requestedTime.sortedSeconds();
        ctx.startTime = argTime[0];
        ctx.endTime = argTime[1];
        ctx.filteredPage = extractFilteredLookupPage(ctx.args);
        if (ctx.filteredPage == null) {
            sendPageUsage(player, safeLabel);
            return false;
        }
        RollbackStateParser.ParseResult rollbackStateResult = populateLookupModifiers(ctx);
        return validatePostParseTargets(player, ctx, rollbackStateResult);
    }

    private static PageRequest extractFilteredLookupPage(String[] args) {
        List<String> subArgs = args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList();
        return PageRequest.extractFilteredPage(subArgs);
    }

    private static RollbackStateParser.ParseResult populateLookupModifiers(LookupParseContext ctx) {
        ctx.outputMode = resolveLookupOutputMode(ctx.args);
        RollbackStateParser.ParseResult rollbackStateResult = CommandParser.parseRollbackState(ctx.args);
        ctx.rollbackState = rollbackStateResult.getState();
        ctx.worldedit = CommandParser.parseWorldEdit(ctx.args);
        ctx.forceglobal = ctx.worldFilterName != null || CommandParser.parseForceGlobal(ctx.args);
        ctx.pageLookup = isTextOrSessionLookup(ctx.argAction);
        return rollbackStateResult;
    }

    private static LookupOutputMode resolveLookupOutputMode(String[] args) {
        if (CommandParser.parseSummary(args)) {
            return LookupOutputMode.SUMMARY;
        }
        return CommandParser.parseCount(args) ? LookupOutputMode.COUNT : LookupOutputMode.DETAIL;
    }

    private static boolean validatePostParseTargets(CommandSender player, LookupParseContext ctx, RollbackStateParser.ParseResult rollbackStateResult) {
        if (ctx.argBlocks == null || ctx.argExclude == null || ctx.argExcludeUsers == null) {
            return false;
        }
        if (rollbackStateResult.isConflicting()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "#rolledback + #restored"));
            return false;
        }
        if (!CommandParser.validateTargetCombination(player, ctx.argBlocks, ctx.argExclude.keySet(), ctx.argAction, ctx.argEntityActionFilter, true)) {
            return false;
        }
        if ("".equals(ctx.worldFilterName)) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, ctx.worldFilterName)).build());
            return false;
        }
        return true;
    }

    private static boolean validateLookupExecution(CommandSender player, String safeLabel, LookupParseContext ctx) {
        if (!validateLookupReadinessAndFilters(player, safeLabel, ctx)) {
            return false;
        }
        if (!resolveNearAndActionPermissions(player, ctx)) {
            return false;
        }
        return validateLookupConstraintsAndRows(player, ctx);
    }

    private static boolean validateLookupReadinessAndFilters(CommandSender player, String safeLabel, LookupParseContext ctx) {
        if (!checkMaintenance(player)) {
            return false;
        }
        if (ctx.rawArgCount < 2) {
            sendLookupUsage(player, safeLabel);
            return false;
        }
        if (ctx.argAction.contains(-1)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_ACTION));
            return false;
        }
        if (ctx.rollbackState != LookupRollbackState.ANY && hasAnyAction(ctx.argAction, ROLLBACK_STATE_INCOMPATIBLE_ACTIONS)) {
            String flag = ctx.rollbackState == LookupRollbackState.ROLLED_BACK ? "#rolledback" : "#restored";
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, flag));
            return false;
        }
        if (ctx.messageFilterResult.isSpecified() && !validateLookupMessageFilters(player, ctx)) {
            return false;
        }
        return validateRadiusAndThrottle(player, ctx);
    }

    private static boolean validateLookupMessageFilters(CommandSender player, LookupParseContext ctx) {
        if (ctx.messageFilterResult.exceedsFilterLimit()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.FILTER_LIMIT_EXCEEDED,
                    Integer.toString(MessageFilterParser.MAX_FILTER_COUNT),
                    Integer.toString(MessageFilterParser.MAX_FILTER_LENGTH)));
            return false;
        }
        if (ctx.messageFilterResult.hasInvalidLength()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.MESSAGE_FILTER_TOO_SHORT,
                    Integer.toString(MessageFilterParser.MINIMUM_FILTER_CODE_POINTS)));
            return false;
        }
        if (!isMessageOrSignOnlyAction(ctx.argAction)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "f:<filter>"));
            return false;
        }
        return true;
    }

    private static boolean isMessageOrSignOnlyAction(List<Integer> argAction) {
        if (argAction.isEmpty()) {
            return false;
        }
        boolean messageLookup = argAction.stream().allMatch(action -> action == LookupActions.CHAT || action == LookupActions.COMMAND);
        boolean signLookup = argAction.stream().allMatch(action -> action == LookupActions.SIGN);
        return messageLookup || signLookup;
    }

    private static boolean validateRadiusAndThrottle(CommandSender player, LookupParseContext ctx) {
        if (ctx.worldedit && ctx.argRadius == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_SELECTION, "WorldEdit"));
            return false;
        }
        if (ctx.argRadius != null && ctx.argRadius[0] == -1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
            return false;
        }
        return checkLookupThrottle(player);
    }

    private static boolean resolveNearAndActionPermissions(CommandSender player, LookupParseContext ctx) {
        ctx.nearCommand = ctx.args[0].equalsIgnoreCase("near");
        if (ctx.nearCommand && !player.hasPermission("coreprotect.lookup.near")) {
            sendNoPermission(player);
            return false;
        }
        boolean hasContainer = ctx.argUsers.contains("#container");
        ctx.customNearScope = ctx.nearCommand && isCustomNearScope(ctx, hasContainer);
        if (ctx.customNearScope && !player.hasPermission("coreprotect.lookup")) {
            sendNoPermission(player);
            return false;
        }
        boolean boundedNear = ctx.nearCommand && !ctx.customNearScope;
        if (!applyDefaultRestrictedBlockActions(player, ctx, hasContainer, boundedNear)) {
            return false;
        }
        if (!hasPermittedLookupActions(player, ctx, hasContainer)) {
            sendNoPermission(player);
            return false;
        }
        if (requiresPlayerWorldForNear(ctx, hasContainer)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_PLAYERS));
            return false;
        }
        return true;
    }

    private static boolean isCustomNearScope(LookupParseContext ctx, boolean hasContainer) {
        if (hasCoordinateFlag(ctx.args) || hasContainer || ctx.worldFilterName != null || ctx.worldedit || ctx.forceglobal) {
            return true;
        }
        return ctx.argRadius == null || !isExactNearDefaultRadius(ctx.location, ctx.argRadius);
    }

    private static boolean applyDefaultRestrictedBlockActions(CommandSender player, LookupParseContext ctx,
            boolean hasContainer, boolean boundedNear) {
        // An empty action list is a multi-table query, not a block-only query. Keep the
        // default useful for restricted senders without passing that wildcard to SQL.
        if (hasContainer || !ctx.argAction.isEmpty() || hasDefaultLookupPermissions(player)) {
            return true;
        }
        if (!player.hasPermission("coreprotect.lookup.block") && (!boundedNear || player.isPermissionSet("coreprotect.lookup.block"))) {
            sendNoPermission(player);
            return false;
        }
        ctx.implicitNearBlocks = boundedNear;
        ctx.argAction.add(LookupActions.BLOCK_BREAK);
        ctx.argAction.add(LookupActions.BLOCK_PLACE);
        return true;
    }

    private static boolean hasPermittedLookupActions(CommandSender player, LookupParseContext ctx, boolean hasContainer) {
        if (hasContainer && ctx.argAction.isEmpty()) {
            return player.hasPermission("coreprotect.lookup.block");
        }
        return hasResolvedActionPermissions(player, ctx.argAction, ctx.implicitNearBlocks);
    }

    private static boolean requiresPlayerWorldForNear(LookupParseContext ctx, boolean hasContainer) {
        return ctx.nearCommand && !hasContainer && (ctx.location == null || ctx.location.getWorld() == null);
    }

    private static boolean validateLookupConstraintsAndRows(CommandSender player, LookupParseContext ctx) {
        if (ctx.pageLookup && !validatePageLookupConstraints(player, ctx)) {
            return false;
        }
        if (ctx.amountRange != null && (ctx.pageLookup || ctx.nearCommand)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "count:"));
            return false;
        }
        if (isMissingLookupTime(ctx)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_TIME, Selector.FIRST));
            return false;
        }
        if (LookupActions.isInventoryLookup(ctx.argAction) && !applyLookupInventoryExclusions(player, ctx)) {
            return false;
        }
        int parseRows = ctx.filteredPage.rows;
        int defaultRows = ctx.outputMode == LookupOutputMode.SUMMARY
                ? 8
                : defaultLookupRows(player, ctx.location, ctx.worldFilterName, ctx.argWid, ctx.pendingWorldName);
        ctx.rows = limitRows(player, parseRows > 0 ? parseRows : defaultRows);
        ctx.requestedPage = ctx.filteredPage.page;
        if (exceedsDirectOffsetLimit(ctx.requestedPage, ctx.rows)) {
            sendOffsetLimitMessage(player, ctx.rows);
            return false;
        }
        return true;
    }

    private static boolean validatePageLookupConstraints(CommandSender player, LookupParseContext ctx) {
        if (ctx.argAction.contains(LookupActions.USERNAME) && (ctx.argRadius != null || ctx.worldFilterName != null || ctx.worldedit)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "r:"));
            return false;
        }
        if (!ctx.argBlocks.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "i:"));
            return false;
        }
        if (!ctx.argExclude.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "e:"));
            return false;
        }
        return true;
    }

    private static boolean isMissingLookupTime(LookupParseContext ctx) {
        if (ctx.startTime > 0 || ctx.argRadius != null || ctx.pageLookup) {
            return false;
        }
        return !ctx.argBlocks.isEmpty() || !ctx.argUsers.isEmpty() || ctx.amountRange != null;
    }

    private static boolean applyLookupInventoryExclusions(CommandSender player, LookupParseContext ctx) {
        if (ctx.argUsers.isEmpty()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ACTION_USER));
            return false;
        }
        ctx.argExclude.put(Material.FIRE, false);
        ctx.argExclude.put(Material.WATER, false);
        ctx.argExclude.put(Material.FARMLAND, false);
        ctx.argExcludeUsers.add("#hopper");
        return true;
    }

    private static void dispatchParsedLookup(CommandSender player, Command command, String safeLabel, boolean permission, LookupParseContext ctx) {
        boolean globalWithoutRadius = ctx.argUsers.contains("#global") && ctx.argRadius == null;
        if (globalWithoutRadius || !hasExecutableLookupTarget(ctx)) {
            sendMissingLookupParameter(player, safeLabel, ctx);
            return;
        }
        if (!validateMaxLookupRadius(player, ctx.argRadius)) {
            return;
        }
        if (ctx.argUsers.isEmpty()) {
            ctx.argUsers.add("#global");
        }
        if (!normalizeAndValidateLookupUsers(player, safeLabel, ctx)) {
            return;
        }
        LookupCoordinates coords = resolveLookupCoordinates(player, ctx);
        if (coords == null) {
            return;
        }
        launchStandardLookupRequest(player, command, permission, ctx, coords);
    }

    private static boolean hasExecutableLookupTarget(LookupParseContext ctx) {
        return ctx.pageLookup || ctx.amountRange != null || !ctx.argBlocks.isEmpty() || !ctx.argUsers.isEmpty() || ctx.argRadius != null;
    }

    private static boolean validateMaxLookupRadius(CommandSender player, Integer[] argRadius) {
        Integer maxRadius = Config.getGlobal().MAX_RADIUS;
        if (argRadius != null && maxRadius > 0 && argRadius[0] > maxRadius) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MAXIMUM_RADIUS, maxRadius.toString(), Selector.FIRST));
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.GLOBAL_LOOKUP));
            return false;
        }
        return true;
    }

    private static boolean normalizeAndValidateLookupUsers(CommandSender player, String safeLabel, LookupParseContext ctx) {
        boolean inventoryLookup = LookupActions.isInventoryLookup(ctx.argAction);
        for (int index = 0; index < ctx.argUsers.size(); index++) {
            String ruser = normalizeExactOnlineName(ctx.argUsers.get(index));
            ctx.argUsers.set(index, ruser);
            if (inventoryLookup && ruser.startsWith("#")) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_USERNAME, ruser));
                return false;
            }
        }
        if (ctx.argUsers.size() == 1 && ctx.argUsers.contains("#global") && ctx.argAction.contains(LookupActions.USERNAME)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(
                    Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_LOOKUP_USERNAME, "/" + safeLabel)));
            return false;
        }
        return true;
    }

    private static String normalizeExactOnlineName(String username) {
        if (Bukkit.getServer() == null) {
            return username;
        }
        Player exactMatch = Bukkit.getServer().getPlayerExact(username);
        return exactMatch != null ? exactMatch.getName() : username;
    }

    private static LookupCoordinates resolveLookupCoordinates(CommandSender player, LookupParseContext ctx) {
        LookupCoordinates coords = new LookupCoordinates();
        if (ctx.location != null) {
            coords.x = ctx.location.getBlockX();
            coords.z = ctx.location.getBlockZ();
            if (ctx.location.getWorld() != null && ctx.pendingWorldName == null) {
                coords.wid = WorldUtils.getWorldId(ctx.location.getWorld().getName());
            }
        }
        if (ctx.argUsers.contains("#container") && !applyContainerLookupScope(player, ctx, coords)) {
            return null;
        }
        return coords;
    }

    private static boolean applyContainerLookupScope(CommandSender player, LookupParseContext ctx, LookupCoordinates coords) {
        if (hasAnyAction(ctx.argAction, CONTAINER_USER_INCOMPATIBLE_ACTIONS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_USERNAME, "#container"));
            return false;
        }
        StandardLookupRequest.Scope container = containerScope(player.getName());
        if (container == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_CONTAINER));
            return false;
        }
        if (!player.hasPermission("coreprotect.lookup.container")) {
            sendNoPermission(player);
            return false;
        }
        coords.x = container.x;
        coords.y = container.y;
        coords.z = container.z;
        coords.wid = container.worldId;
        Location containerLocation = container.location();
        ctx.location = containerLocation != null ? containerLocation : new Location(null, coords.x, coords.y, coords.z);
        ctx.argAction.add(LookupActions.INSPECT_CONTAINER);
        ctx.argRadius = null;
        ctx.argWid = 0;
        ctx.pendingWorldName = null;
        return true;
    }

    private static void launchStandardLookupRequest(CommandSender player, Command command, boolean permission,
            LookupParseContext ctx, LookupCoordinates coords) {
        try {
            long now = System.currentTimeMillis() / 1000L;
            long timeStart = ctx.startTime > 0 ? now - ctx.startTime : 0;
            long timeEnd = ctx.endTime > 0 ? now - ctx.endTime : 0;
            List<Object> blocks = ctx.argBlocks;
            if (ctx.amountRange != null) {
                blocks = new ArrayList<>(blocks);
                blocks.add(ctx.amountRange);
            }
            StandardLookupRequest.Filters filters = new StandardLookupRequest.Filters(
                    ctx.argUsers, blocks, ctx.argExclude, ctx.argExcludeUsers,
                    ctx.argAction, ctx.argEntityActionFilter, ctx.argFilters, ctx.implicitNearBlocks);
            StandardLookupRequest.Scope scope = new StandardLookupRequest.Scope(
                    ctx.location, coords.x, coords.y, coords.z, coords.wid,
                    ctx.argWid, ctx.pendingWorldName, timeStart, timeEnd, ctx.argRadius);
            StandardLookupRequest.Origin origin = resolveLookupOrigin(ctx.nearCommand, permission);
            boolean requiresLookupPermission = origin == StandardLookupRequest.Origin.LOOKUP || ctx.customNearScope;
            startStandardLookup(player, command, new StandardLookupRequest(
                    filters, scope, ctx.requestedPage, ctx.rows, ctx.outputMode, ctx.rollbackState, origin, requiresLookupPermission), null);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static StandardLookupRequest.Origin resolveLookupOrigin(boolean nearCommand, boolean permission) {
        if (nearCommand) {
            return StandardLookupRequest.Origin.NEAR;
        }
        return permission ? StandardLookupRequest.Origin.LOOKUP : StandardLookupRequest.Origin.INSPECT;
    }

    private static void sendMissingLookupParameter(CommandSender player, String safeLabel, LookupParseContext ctx) {
        if (ctx.argUsers.isEmpty() && ctx.argBlocks.isEmpty()) {
            if (ctx.argWid > 0 || ctx.forceglobal) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_USER, Selector.FIRST));
                return;
            }
            if (ctx.argRadius == null) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_USER, Selector.SECOND));
                return;
            }
        }
        sendLookupUsage(player, safeLabel);
    }

    private static boolean hasAnyAction(List<Integer> actions, Set<Integer> candidates) {
        for (Integer action : actions) {
            if (action != null && candidates.contains(action)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTextOrSessionLookup(List<Integer> actions) {
        return hasAnyAction(actions, TEXT_OR_SESSION_ACTIONS);
    }

    private static boolean hasDefaultLookupPermissions(CommandSender player) {
        return player.hasPermission("coreprotect.lookup.block") && player.hasPermission("coreprotect.lookup.container")
                && player.hasPermission("coreprotect.lookup.item") && player.hasPermission("coreprotect.lookup.click")
                && player.hasPermission("coreprotect.lookup.kill") && player.hasPermission("coreprotect.lookup.spawn");
    }

    static boolean hasResolvedActionPermissions(CommandSender sender, List<Integer> actions, boolean implicitNearBlocks) {
        if (sender == null || actions == null) return false;
        if (actions.isEmpty()) return hasDefaultLookupPermissions(sender);
        if (implicitNearBlocks && !sender.isPermissionSet("coreprotect.lookup.block") && actions.size() == 2
                && actions.contains(LookupActions.BLOCK_BREAK) && actions.contains(LookupActions.BLOCK_PLACE)) return true;
        return hasLookupActionPermissions(sender, actions);
    }

    private static boolean hasLookupActionPermissions(CommandSender player, List<Integer> actions) {
        boolean inspectedContainer = actions.contains(LookupActions.INSPECT_CONTAINER);
        if (requiresBlockLookupPermission(actions, inspectedContainer) && !player.hasPermission("coreprotect.lookup.block")) {
            return false;
        }
        if (!hasContainerAndItemLookupPermissions(player, actions, inspectedContainer)) {
            return false;
        }
        for (Map.Entry<Integer, String> permission : LOOKUP_ACTION_PERMISSIONS.entrySet()) {
            if (actions.contains(permission.getKey()) && !player.hasPermission(permission.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean requiresBlockLookupPermission(List<Integer> actions, boolean inspectedContainer) {
        if (isTextOrSessionLookup(actions)) {
            return false;
        }
        if (inspectedContainer && actions.size() == 1) {
            return true;
        }
        return actions.contains(LookupActions.BLOCK_BREAK) || actions.contains(LookupActions.BLOCK_PLACE);
    }

    private static boolean hasContainerAndItemLookupPermissions(CommandSender player, List<Integer> actions, boolean inspectedContainer) {
        boolean container = actions.contains(LookupActions.CONTAINER);
        boolean item = actions.contains(LookupActions.ITEM);
        boolean needsContainerPermission = inspectedContainer || (container && !item);
        if (needsContainerPermission && !player.hasPermission("coreprotect.lookup.container")) {
            return false;
        }
        if (!item) {
            return true;
        }
        String itemPermission = container ? "coreprotect.lookup.inventory" : "coreprotect.lookup.item";
        return player.hasPermission(itemPermission);
    }

    private static boolean hasCoordinateFlag(String[] args) {
        if (args == null) {
            return false;
        }
        for (int index = 1; index < args.length; index++) {
            if (LocationParser.stripCoordinatePrefix(ParserUtils.normalize(args[index])) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExactNearDefaultRadius(Location lo, Integer[] radius) {
        return lo != null && lo.getWorld() != null && radius != null && radius.length >= 7 && radius[0] == 5
                && Objects.equals(radius[1], Util.clampCoordinate((long) lo.getBlockX() - 5))
                && Objects.equals(radius[2], Util.clampCoordinate((long) lo.getBlockX() + 5))
                && Objects.equals(radius[3], Util.clampCoordinate((long) lo.getBlockY() - 5))
                && Objects.equals(radius[4], Util.clampCoordinate((long) lo.getBlockY() + 5))
                && Objects.equals(radius[5], Util.clampCoordinate((long) lo.getBlockZ() - 5))
                && Objects.equals(radius[6], Util.clampCoordinate((long) lo.getBlockZ() + 5));
    }

    private static boolean canResumeStandardLookup(CommandSender player, StandardLookupRequest request) {
        if (request.origin == StandardLookupRequest.Origin.NEAR) {
            if (!player.hasPermission("coreprotect.lookup.near")) {
                return false;
            }
            if (request.requiresLookupPermission) {
                return player.hasPermission("coreprotect.lookup") && hasResolvedActionPermissions(player, request.filters.actions, false);
            }
            return hasResolvedActionPermissions(player, request.filters.actions, request.filters.implicitNearBlocks);
        }
        String permission = request.origin == StandardLookupRequest.Origin.INSPECT ? "coreprotect.inspect" : "coreprotect.lookup";
        return player.hasPermission(permission) && hasResolvedActionPermissions(player, request.filters.actions, false);
    }

    private static boolean requireInspectPermission(CommandSender player) {
        if (player.hasPermission("coreprotect.inspect")) {
            return true;
        }
        sendNoPermission(player);
        return false;
    }

    private static void sendNoPermission(CommandSender player) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
    }

    static boolean hasPaginationPermission(CommandSender sender) {
        return hasPaginationPermission(sender, sender.hasPermission("coreprotect.lookup"));
    }

    static boolean hasPaginationPermission(CommandSender sender, boolean lookupPermission) {
        return lookupPermission
                || sender.hasPermission("coreprotect.inspect")
                || sender.hasPermission("coreprotect.lookup.near");
    }

    static boolean isPaginationRequest(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        List<String> subArgs = args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList();
        return isPaginationRequest(args, subArgs, PageRequest.fromArgs(subArgs));
    }

    private static boolean isPaginationRequest(String[] args, List<String> subArgs, PageRequest page) {
        String commandKey = args[0] == null ? "" : args[0];
        String argument = args.length > 1 && args[1] != null ? args[1].trim() : "";
        boolean explicitPage = (args.length == 2 || isPaginationOnlyTokens(subArgs))
                && argument.regionMatches(true, 0, PAGE_PREFIX, 0, PAGE_PREFIX.length());
        return commandKey.equalsIgnoreCase("page")
                || commandKey.equalsIgnoreCase("pg")
                || explicitPage
                || page.pageOnly
                || (args.length == 2 && looksLikePage(argument));
    }

    private static boolean handlePagination(CommandSender player, Command command, String label, boolean permission, String[] args) {
        List<String> subArgs = args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList();
        PageRequest page = PageRequest.fromArgs(subArgs);
        if (!isPaginationRequest(args, subArgs, page)) {
            return false;
        }

        if (!hasPaginationPermission(player, permission)) {
            sendNoPermission(player);
            return true;
        }
        if (!page.pageOnly) {
            sendPageUsage(player, label);
        }
        else if (checkMaintenance(player) && checkLookupThrottle(player)) {
            String commandKey = args[0] == null ? "" : args[0];
            resumeLookup(player, command, label, page, "near".equalsIgnoreCase(commandKey));
        }
        return true;
    }

    private static boolean isPaginationOnlyTokens(List<String> subArgs) {
        if (subArgs.isEmpty()) {
            return false;
        }
        List<String> merged = CommandArguments.mergeSeparatedValues(subArgs);
        if (merged.isEmpty()) {
            return false;
        }
        for (String raw : merged) {
            String lower = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
            if (lower.isEmpty()) {
                continue;
            }
            if (!lower.startsWith(PAGE_PREFIX) && !lower.startsWith("rows:") && !lower.startsWith("row:") && !lower.startsWith("limit:")) {
                return false;
            }
        }
        return true;
    }

    private static boolean looksLikePage(String argument) {
        if (argument.isEmpty()) {
            return true;
        }
        int separator = argument.indexOf(':');
        if (separator >= 0 && Character.isDigit(argument.charAt(0))) {
            return true;
        }
        int end = separator >= 0 ? separator : argument.length();
        for (int i = 0; i < end; i++) {
            char c = argument.charAt(i);
            if (Character.isLetter(c) || c == '_') {
                return false;
            }
        }
        return true;
    }

    private static void resumeLookup(CommandSender player, Command command, String label, PageRequest page, boolean suppressInspect) {
        String name = ConfigHandler.sessionIdentity(player);
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = suppressInspect ? null : ConfigHandler.resolveInspectSession(name);
        if (lookupSession == null && inspectSession == null) {
            if (page.page <= 0) {
                sendPageUsage(player, label);
            }
            else {
                sendNoSavedLookup(player);
            }
            return;
        }

        if (page.older) {
            resumeOlderLookupWindow(player, command, name, page, lookupSession, inspectSession);
            return;
        }

        if (inspectSession != null && (lookupSession == null || shouldUseInspect(lookupSession, inspectSession, name))) {
            resumeInspectLookup(player, command, page, name, inspectSession);
            return;
        }

        resumeStandardLookupPage(player, command, label, page, lookupSession.session());
    }

    private static void resumeOlderLookupWindow(CommandSender player, Command command, String name, PageRequest page,
            LookupSessionStore.Session lookupSession, InspectSessionStore.InspectSession inspectSession) {
        if (lookupSession == null || (inspectSession != null && shouldUseInspect(lookupSession, inspectSession, name))) {
            sendNoSavedLookup(player);
            return;
        }
        LookupSession session = lookupSession.session();
        if (!canResumeStandardLookup(player, session.request)) {
            sendNoPermission(player);
            return;
        }
        int rows = pageRows(player, page, session.request.pageSize);
        if (rows == 0) {
            return;
        }
        long nextEndTime = resolveNextOlderWindowEndTime(session);
        if (nextEndTime <= 0L) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
            return;
        }
        startStandardLookup(player, command, LookupPaginationGuidance.olderWindow(session.request, session.cursor, rows), null);
    }

    private static long resolveNextOlderWindowEndTime(LookupSession session) {
        if (session.request.outputMode != LookupOutputMode.DETAIL || session.cursor == null || session.cursor.getTime() <= 0L) {
            return 0L;
        }
        return LookupPaginationGuidance.resolveOlderWindowEndTime(
                session.request.scope.startTime, session.request.scope.endTime, session.cursor.getTime());
    }

    private static void resumeInspectLookup(CommandSender player, Command command, PageRequest page, String name,
            InspectSessionStore.InspectSession inspectSession) {
        int type = inspectSession.type();
        if (type == 9) {
            resumeEntityInteractionLookup(player, command, page, name, inspectSession);
            return;
        }
        if (isBlockInspectType(type)) {
            resumeBlockLookup(player, command, page, inspectSession, name);
            return;
        }
        sendNoSavedLookup(player);
    }

    private static boolean isBlockInspectType(int type) {
        return type == 1 || type == 2 || type == 3 || type == 7 || type == 8;
    }

    private static void resumeStandardLookupPage(CommandSender player, Command command, String label, PageRequest page, LookupSession session) {
        if (!canResumeStandardLookup(player, session.request)) {
            sendNoPermission(player);
            return;
        }
        int targetPage = page.page > 0 ? page.page : Math.max(1, session.request.page);
        int rows = pageRows(player, page, session.request.pageSize);
        if (rows == 0) {
            return;
        }
        if (exceedsResumedPageOffset(session, targetPage, rows)) {
            sendOffsetLimitMessage(player, resolveLabel(label, command), rows, session);
            return;
        }
        startStandardLookup(player, command, session.request.forPage(targetPage, rows), session);
    }

    private static boolean exceedsResumedPageOffset(LookupSession session, int targetPage, int rows) {
        boolean sequentialNext = session.cursor != null && targetPage == session.cursor.getNextPage() && rows == session.cursor.getPageSize();
        return (!sequentialNext && exceedsDirectOffsetLimit(targetPage, rows)) || (long) targetPage * rows > Integer.MAX_VALUE;
    }

    private static boolean shouldUseInspect(LookupSessionStore.Session lookupSession, InspectSessionStore.InspectSession inspectSession, String name) {
        if (inspectSession.updatedAt() > lookupSession.updatedAt()) {
            return true;
        }
        if (inspectSession.updatedAt() < lookupSession.updatedAt()) {
            return false;
        }
        return !Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name));
    }

    private static void resumeEntityInteractionLookup(CommandSender player, Command command, PageRequest page, String name, InspectSessionStore.InspectSession inspectSession) {
        Integer entity = inspectSession.entitySpawnRowId() != null ? inspectSession.entitySpawnRowId() : ConfigHandler.lookupEntityInteraction.get(name);
        if (entity == null) {
            sendNoSavedLookup(player);
            return;
        }
        if (!requireInspectPermission(player)) {
            return;
        }

        String history = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        String[] data = history != null ? history.split("\\.", -1) : null;
        int rows = pageRows(player, page, resolveEntityInteractionDefaultRows(player, data));
        if (rows <= 0) {
            return;
        }
        int targetPage = resolveInspectTargetPage(page, inspectSession, name);
        if (exceedsDirectOffsetLimit(targetPage, rows)) {
            sendOffsetLimitMessage(player, rows);
            return;
        }
        LookupWorker lookup = commitEntityInteractionResume(player, command, name, inspectSession, entity, history, data, targetPage, rows);
        if (lookup != null) {
            lookup.start();
        }
    }

    private static int resolveEntityInteractionDefaultRows(CommandSender player, String[] data) {
        int defaultRows = isEntityInteractionHistory(data) ? parsePositiveInt(data[5]) : 0;
        return defaultRows > 0 ? defaultRows : fallbackEntityInteractionRows(player, data);
    }

    private static boolean isEntityInteractionHistory(String[] data) {
        return data != null && data.length == 6 && "9".equals(data[4]);
    }

    private static int resolveInspectTargetPage(PageRequest page, InspectSessionStore.InspectSession inspectSession, String name) {
        int savedPage = inspectSession.page() > 0 ? inspectSession.page() : ConfigHandler.lookupPage.getOrDefault(name, 1);
        return page.page > 0 ? page.page : Math.max(1, savedPage);
    }

    private static LookupWorker commitEntityInteractionResume(CommandSender player, Command command, String name,
            InspectSessionStore.InspectSession inspectSession, Integer entity, String history, String[] data, int targetPage, int rows) {
        long inspectGeneration = ConfigHandler.inspectSessionStore().generation();
        boolean fromStore = ConfigHandler.inspectSessionStore().get(name) == inspectSession;
        synchronized (ConfigHandler.lookupThrottle) {
            if (!isInspectSessionUnchanged(inspectGeneration, fromStore, name, inspectSession, history)) {
                return null;
            }
            if (!fromStore && !entity.equals(ConfigHandler.lookupEntityInteraction.get(name))) {
                return null;
            }
            String updatedHistory = formatEntityInteractionHistory(data, rows);
            InspectSessionStore.InspectSession updatedInspect = inspectSession.withPageAndRows(
                    targetPage, rows, updatedHistory, ConfigHandler.nextSessionTimestamp());
            if (!storeUpdatedInspectSession(inspectGeneration, fromStore, name, inspectSession, updatedInspect)) {
                return null;
            }
            ConfigHandler.lookupType.put(name, 9);
            ConfigHandler.lookupPage.put(name, targetPage);
            ConfigHandler.lookupCommand.put(name, updatedHistory);
            ConfigHandler.lookupEntityInteraction.put(name, entity);
            return new EntityInteractionLookupThread(player, command, targetPage, rows);
        }
    }

    private static String formatEntityInteractionHistory(String[] data, int rows) {
        if (isEntityInteractionHistory(data)) {
            data[5] = Integer.toString(rows);
            return String.join(".", data);
        }
        return "0.0.0.0.9." + rows;
    }

    private static boolean isInspectSessionUnchanged(long inspectGeneration, boolean fromStore, String name,
            InspectSessionStore.InspectSession inspectSession, String history) {
        if (inspectGeneration != ConfigHandler.inspectSessionStore().generation()) {
            return false;
        }
        if (fromStore) {
            return ConfigHandler.inspectSessionStore().get(name) == inspectSession;
        }
        return Objects.equals(history, ConfigHandler.lookupCommand.get(name));
    }

    private static boolean storeUpdatedInspectSession(long inspectGeneration, boolean fromStore, String name,
            InspectSessionStore.InspectSession inspectSession, InspectSessionStore.InspectSession updatedInspect) {
        if (fromStore) {
            return ConfigHandler.inspectSessionStore().replaceIfCurrent(inspectGeneration, name, inspectSession, updatedInspect);
        }
        return ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, updatedInspect);
    }

    private static int fallbackEntityInteractionRows(CommandSender player, String[] data) {
        int rows = 0;
        if (data != null && data.length >= 4) {
            int wid = parsePositiveInt(data[3]);
            if (wid > 0) {
                String worldName = WorldUtils.getWorldName(wid);
                if (worldName != null && !worldName.isEmpty()) {
                    rows = lookupRowsForWorldName(worldName);
                }
            }
        }
        if (rows <= 0) {
            rows = Config.lookupRows(player instanceof Player ? ((Player) player).getWorld() : null);
        }
        return rows > 0 ? rows : Config.DEFAULT_LOOKUP_ROWS;
    }

    private static boolean isNullOrEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static String resolveFilterWorldName(String worldFilterName, int argWid, String pendingWorldName) {
        String resolvedWorldName = argWid > 0 ? WorldUtils.getWorldName(argWid) : null;
        if (!isNullOrEmpty(resolvedWorldName)) {
            return resolvedWorldName;
        }
        return pendingWorldName != null ? pendingWorldName : worldFilterName;
    }

    private static int defaultLookupRows(CommandSender player, Location lo, String worldFilterName, int argWid, String pendingWorldName) {
        int rows;
        if (!isNullOrEmpty(worldFilterName)) {
            rows = lookupRowsForWorldName(resolveFilterWorldName(worldFilterName, argWid, pendingWorldName));
        }
        else if (pendingWorldName == null && lo != null && lo.getWorld() != null) {
            rows = Config.lookupRows(lo.getWorld());
        }
        else {
            rows = Config.lookupRows(player instanceof Player ? ((Player) player).getWorld() : null);
        }
        return rows > 0 ? rows : Config.DEFAULT_LOOKUP_ROWS;
    }

    private static int lookupRowsForWorldName(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return Config.lookupRows((World) null);
        }
        World targetWorld = Bukkit.getServer() != null ? Bukkit.getServer().getWorld(worldName) : null;
        if (targetWorld != null) {
            return Config.lookupRows(targetWorld);
        }
        return Config.lookupRows(Config.getConfig(worldName));
    }

    private static void resumeBlockLookup(CommandSender player, Command command, PageRequest page, InspectSessionStore.InspectSession inspectSession, String name) {
        int type = inspectSession.type();
        String history = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        if (history == null) {
            sendNoSavedLookup(player);
            return;
        }
        if (!requireInspectPermission(player)) {
            return;
        }

        String[] data = history.split("\\.", -1);
        int rowIndex = type == 1 ? 7 : 5;
        if (data.length <= rowIndex) {
            sendNoSavedLookup(player);
            return;
        }

        try {
            resumeParsedBlockLookup(player, command, page, inspectSession, name, type, history, data, rowIndex);
        }
        catch (NumberFormatException e) {
            sendNoSavedLookup(player);
        }
    }

    private static void resumeParsedBlockLookup(CommandSender player, Command command, PageRequest page,
            InspectSessionStore.InspectSession inspectSession, String name, int type, String history, String[] data, int rowIndex) {
        int x = Integer.parseInt(data[0]);
        int y = Integer.parseInt(data[1]);
        int z = Integer.parseInt(data[2]);
        int worldId = Integer.parseInt(data[3]);
        String worldName = WorldUtils.getWorldName(worldId);
        int rows = pageRows(player, page, Integer.parseInt(data[rowIndex]));
        if (rows == 0) {
            return;
        }
        int targetPage = resolveInspectTargetPage(page, inspectSession, name);
        if (exceedsDirectOffsetLimit(targetPage, rows)) {
            sendOffsetLimitMessage(player, rows);
            return;
        }

        World world = Bukkit.getServer().getWorld(worldName);
        if (world == null) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, worldName)).build());
            return;
        }

        Supplier<LookupWorker> worker = createBlockLookupWorker(player, command, type, world, worldId, x, y, z, data, targetPage, rows);
        LookupWorker lookup = commitBlockLookupResume(name, inspectSession, type, history, data, rowIndex, targetPage, rows, worker);
        if (lookup != null) {
            lookup.start();
        }
    }

    private static Supplier<LookupWorker> createBlockLookupWorker(CommandSender player, Command command, int type,
            World world, int worldId, int x, int y, int z, String[] data, int targetPage, int rows) {
        if (type == 1) {
            Location location = containerHistoryLocation(world, x, y, z, data);
            return () -> new ChestTransactionLookupThread(player, command, location, targetPage, rows);
        }
        // C3 (Folia): Never call world.getBlockAt(x, y, z).getState() across Regions!
        // Pass pure numeric coordinates from the saved inspect session.
        Integer entitySpawnRowId = type == 2 && data.length > 6 ? Integer.valueOf(data[6]) : null;
        return () -> new BlockLookupThread(player, command, worldId, x, y, z, targetPage, rows, type, entitySpawnRowId);
    }

    private static LookupWorker commitBlockLookupResume(String name, InspectSessionStore.InspectSession inspectSession,
            int type, String history, String[] data, int rowIndex, int targetPage, int rows, Supplier<LookupWorker> worker) {
        long inspectGeneration = ConfigHandler.inspectSessionStore().generation();
        boolean fromStore = ConfigHandler.inspectSessionStore().get(name) == inspectSession;
        synchronized (ConfigHandler.lookupThrottle) {
            if (!isInspectSessionUnchanged(inspectGeneration, fromStore, name, inspectSession, history)) {
                return null;
            }
            data[rowIndex] = Integer.toString(rows);
            String updatedHistory = String.join(".", data);
            InspectSessionStore.InspectSession updatedInspect = inspectSession.withPageAndRows(
                    targetPage, rows, updatedHistory, ConfigHandler.nextSessionTimestamp());
            if (!storeUpdatedInspectSession(inspectGeneration, fromStore, name, inspectSession, updatedInspect)) {
                return null;
            }
            ConfigHandler.lookupType.put(name, type);
            ConfigHandler.lookupPage.put(name, targetPage);
            ConfigHandler.lookupCommand.put(name, updatedHistory);
            if (type == 1 && inspectSession.entitySpawnRowId() != null) {
                ConfigHandler.lookupEntityContainer.put(name, inspectSession.entitySpawnRowId());
            }
            return worker.get();
        }
    }

    private static boolean checkMaintenance(CommandSender player) {
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        if (ConfigHandler.purgeRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return false;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            return false;
        }
        return true;
    }

    private static boolean checkLookupThrottle(CommandSender player) {
        if (CommandThrottle.isThrottled(player, CommandThrottle.LOOKUP_COMMAND_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return false;
        }
        return true;
    }

    private static void sendLookupUsage(CommandSender player, String label) {
        String usage = Phrase.build(Phrase.USAGE_LOOKUP, "/" + label);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, usage));
    }

    static boolean exceedsDirectOffsetLimit(int page, int rows) {
        if (page <= 1 || rows <= 0) {
            return false;
        }
        long offset = (long) (page - 1) * rows;
        return offset > LookupRaw.MAX_OFFSET_ROWS || (long) page * rows > Integer.MAX_VALUE;
    }

    private static void sendPageUsage(CommandSender player, String label) {
        String usage = Phrase.build(Phrase.USAGE_PAGE, "/" + label);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Color.WHITE, usage));
    }

    private static void sendOffsetLimitMessage(CommandSender player, int rows) {
        sendOffsetLimitMessage(player, null, rows, null);
    }

    private static void sendOffsetLimitMessage(CommandSender player, String label, int rows, LookupSession session) {
        int maxPage = 1 + (LookupRaw.MAX_OFFSET_ROWS / Math.max(1, rows));
        String message = Phrase.build(Phrase.LOOKUP_OFFSET_LIMIT, Integer.toString(LookupRaw.MAX_OFFSET_ROWS), Integer.toString(maxPage), Integer.toString(rows));
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
        if (label != null && session != null
                && session.request.outputMode == LookupOutputMode.DETAIL
                && session.cursor != null && session.cursor.getTime() > 0L) {
            Chat.sendComponent(player, LookupPaginationGuidance.formatOlderWindowHint(label, LookupRaw.MAX_OFFSET_ROWS,
                    session.cursor.getTime(), System.currentTimeMillis() / 1000L));
        }
    }

    private static String resolveLabel(String label, Command command) {
        if (label != null && !label.trim().isEmpty()) {
            return label.trim();
        }
        if (command != null && command.getName() != null && !command.getName().trim().isEmpty()) {
            return command.getName().trim();
        }
        return "hp";
    }

    private static void sendNoSavedLookup(CommandSender player) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_PREVIOUS_MISSING));
    }

    static boolean hasContainerHistory(String name) {
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        return lookupHasContainer || inspectHasContainer;
    }

    static StandardLookupRequest.Scope containerScope(String name) {
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        if (!lookupHasContainer && !inspectHasContainer) {
            return null;
        }
        if (lookupHasContainer && (!inspectHasContainer || lookupSession.updatedAt() > inspectSession.updatedAt())) {
            return lookupSession.request().scope;
        }
        String input = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        if (input == null) {
            return null;
        }
        String[] coordinates = input.split("\\.");
        if (coordinates.length < 4) {
            return null;
        }
        int x = Integer.parseInt(coordinates[0]);
        int y = Integer.parseInt(coordinates[1]);
        int z = Integer.parseInt(coordinates[2]);
        Location location = containerHistoryLocation(null, x, y, z, coordinates);
        return new StandardLookupRequest.Scope(location, x, y, z, Integer.parseInt(coordinates[3]), 0, null, 0, 0, null);
    }

    public static Integer resolveContainerEntityId(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        if (lookupHasContainer && (!inspectHasContainer || lookupSession.updatedAt() > inspectSession.updatedAt())) {
            return lookupSession.entityContainerId();
        }
        if (inspectHasContainer) {
            return inspectSession.entitySpawnRowId();
        }
        return ConfigHandler.lookupEntityContainer.get(name);
    }

    private static Location containerHistoryLocation(World world, int x, int y, int z, String[] coordinates) {
        if (coordinates.length < 7) {
            return new Location(world, x, y, z);
        }
        double centerX = (x + (long) Integer.parseInt(coordinates[4])) / 2.0;
        double centerY = (y + (long) Integer.parseInt(coordinates[5])) / 2.0;
        double centerZ = (z + (long) Integer.parseInt(coordinates[6])) / 2.0;
        return new Location(world, centerX, centerY, centerZ);
    }

    private static void startStandardLookup(CommandSender player, Command command, StandardLookupRequest request, LookupSession session) {
        if (!canResumeStandardLookup(player, request)) {
            sendNoPermission(player);
            return;
        }
        StandardLookupThread lookup = new StandardLookupThread(player, command, request, session);
        if (!CommandExecutorPool.submitLookup(player, lookup)) {
            lookup.cancel();
            return;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Color.ITALIC + Phrase.build(Phrase.LOOKUP_SEARCHING));
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    static int parsePositiveInt(String input) {
        if (!isAsciiDigits(input)) {
            return 0;
        }
        try {
            return Integer.parseInt(input);
        }
        catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int limitRows(CommandSender player, int rows) {
        return Math.min(rows, LookupRaw.MAX_PAGE_SIZE);
    }

    private static int pageRows(CommandSender player, PageRequest page, int defaultRows) {
        int rows = limitRows(player, page.rows > 0 ? page.rows : defaultRows);
        if (rows <= 0) {
            sendNoSavedLookup(player);
            return 0;
        }
        return rows;
    }
}
