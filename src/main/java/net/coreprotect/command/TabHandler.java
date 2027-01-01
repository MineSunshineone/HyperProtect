package net.coreprotect.command;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;

import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.RollbackStateParser;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.language.LocalizedNames;

public class TabHandler implements TabCompleter {

    private static final String[] HELP = { "inspect", "i", "rollback", "restore", "lookup", "near", "page", "purge", "teleport", "tp", "status", "stats", "version",
            "database", "migrate", "reload", "undo", "consumer",
            "params", "users", "time", "radius", "c:", "coord:", "coords:", "location:", "action", "include", "i:", "exclude", "filter" };
    private static final String[] PARAMS = new String[] { "user:", "time:", "radius:", "action:", "include:", "exclude:", "filter:", "#container" };
    private static final String[] ACTIONS = new String[] { "block", "+block", "-block", "click", "kill", "spawn", "+container", "-container", "container", "chat", "command", "+inventory", "-inventory", "inventory", "item", "+item", "-item", "sign", "session", "+session", "-session", "username" };
    private static final String[] ACTIONS_ZH = new String[] { "方块", "放置", "破坏", "容器", "存入", "取出", "物品", "拾取", "丢弃", "交互", "击杀", "实体", "聊天", "指令", "告示牌", "会话", "登录", "改名" };
    private static final String[] NUMBERS = new String[] { "0", "1", "2", "3", "4", "5", "6", "7", "8", "9" };
    private static final String[] TIMES = new String[] { "w", "d", "h", "m", "s" };
    private static final String[] MATERIAL_PREFIXES = {
            "i:", "include:", "item:", "items:", "b:", "block:", "blocks:", "type:", "e:", "exclude:"
    };
    private static volatile List<String> materials = null;
    private final CommandRouter router;

    public TabHandler() {
        this(CommandRouter.createDefault());
    }

    TabHandler(CommandRouter router) {
        this.router = Objects.requireNonNull(router, "router");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0) {
            return null;
        }

        if (args.length == 1) {
            return getFirstLevelCompletions(sender, args[0]);
        }

        String argument0 = args[0].toLowerCase(Locale.ROOT);
        String currentArg = args[args.length - 1].toLowerCase(Locale.ROOT).trim();
        String lastArg = args[args.length - 2].toLowerCase(Locale.ROOT).trim();

        List<String> dedicated = completeDedicatedSubcommand(sender, argument0, currentArg, lastArg, args.length);
        if (dedicated != null) {
            return dedicated;
        }

        ParamState paramState = getParamState(sender, args);
        boolean fixedNear = argument0.equals("near") && !sender.hasPermission("coreprotect.lookup");
        paramState.hasRadius |= fixedNear;

        TabContext ctx = new TabContext(sender, args, argument0, currentArg, lastArg, fixedNear, paramState);
        return completeTypedParam(ctx);
    }

    private record TabContext(
            CommandSender sender,
            String[] args,
            String argument0,
            String currentArg,
            String lastArg,
            boolean fixedNear,
            ParamState paramState) {
    }

    private List<String> completeDedicatedSubcommand(
            CommandSender sender,
            String argument0,
            String currentArg,
            String lastArg,
            int argCount) {
        return switch (argument0) {
            case "database" -> completeDatabaseSubcommand(sender, currentArg, lastArg, argCount);
            case "status", "stats", "version" -> (argCount == 2 && canUseSubcommand(sender, "status"))
                    ? StringUtil.copyPartialMatches(currentArg, List.of("detail"), new ArrayList<>())
                    : List.of();
            case "help" -> (argCount == 2 && sender.hasPermission("coreprotect.help"))
                    ? StringUtil.copyPartialMatches(currentArg, getHelpTopics(sender), new ArrayList<>())
                    : Collections.emptyList();
            default -> null;
        };
    }

    private List<String> completeDatabaseSubcommand(
            CommandSender sender,
            String currentArg,
            String lastArg,
            int argCount) {
        if (!canUseSubcommand(sender, "database")) {
            return List.of();
        }
        if (argCount == 2) {
            return StringUtil.copyPartialMatches(currentArg, List.of("check", "optimize", "progress"), new ArrayList<>());
        }
        if (argCount == 3 && lastArg.equals("optimize")) {
            return StringUtil.copyPartialMatches(currentArg, List.of("trim", "repack", "confirm"), new ArrayList<>());
        }
        return List.of();
    }

    private List<String> completeTypedParam(TabContext ctx) {
        if (isActionParam(ctx.lastArg(), ctx.currentArg()) && hasActionOrMaterialPermission(ctx.argument0(), ctx.sender())) {
            return handleActionParamCompletions(ctx.currentArg(), ctx.lastArg(), ctx.argument0());
        }
        if (isUserParam(ctx.lastArg(), ctx.currentArg()) && hasLookupPermission(ctx.argument0(), ctx.sender())) {
            return handleUserParamCompletions(ctx.sender(), ctx.currentArg());
        }
        if (isTimeParam(ctx.lastArg(), ctx.currentArg()) && hasTimePermission(ctx.argument0(), ctx.sender())) {
            return handleTimeParamCompletions(ctx.currentArg(), ctx.lastArg());
        }
        return completeSecondaryTypedParamOrPositional(ctx);
    }

    private List<String> completeSecondaryTypedParamOrPositional(TabContext ctx) {
        if (isPageParam(ctx.lastArg(), ctx.currentArg()) && hasPagePermission(ctx.sender())) {
            return handlePageParamCompletions(ctx.currentArg());
        }
        if (!ctx.fixedNear()
                && isRadiusParam(ctx.lastArg(), ctx.currentArg())
                && hasRadiusPermission(ctx.argument0(), ctx.sender())) {
            return handleRadiusParamCompletions(ctx.currentArg(), ctx.lastArg(), ctx.argument0());
        }
        if (isMaterialParam(ctx.lastArg(), ctx.currentArg()) && hasActionOrMaterialPermission(ctx.argument0(), ctx.sender())) {
            return handleMaterialParamCompletions(ctx.currentArg(), ctx.lastArg());
        }
        return completePositionalOrLookup(ctx);
    }

    private List<String> completePositionalOrLookup(TabContext ctx) {
        String[] args = ctx.args();
        if (args.length == 2) {
            return handleSecondArgCompletions(ctx.sender(), ctx.argument0(), args[1], ctx.paramState());
        }
        List<String> purgeCompletions = tryCompletePurgeFollowUp(ctx.sender(), ctx.argument0(), args);
        if (purgeCompletions != null) {
            return purgeCompletions;
        }
        if (canSuggestGenericLookupParams(ctx.sender(), ctx.argument0(), ctx.paramState())) {
            return handleGenericLookupCompletions(ctx.argument0(), ctx.currentArg(), ctx.paramState());
        }
        return Arrays.asList("");
    }

    private List<String> tryCompletePurgeFollowUp(CommandSender sender, String argument0, String[] args) {
        if (!argument0.equals("purge") || !sender.hasPermission("coreprotect.purge")) {
            return null;
        }
        if (args.length == 3) {
            return handlePurgeThirdArgCompletions(args[1], args[2]);
        }
        if (args.length == 4 && isBarePurgePrefix(args[1]) && isCompletedSpacedPurgeValue(args[1], args[2])) {
            return handlePurgeThirdArgCompletions(args[1], args[3]);
        }
        return null;
    }

    private boolean canSuggestGenericLookupParams(CommandSender sender, String argument0, ParamState paramState) {
        if (!hasLookupCommand(argument0, sender)) {
            return false;
        }
        return !isLookupSubcommand(argument0) || !paramState.hasPage;
    }

    private static boolean isLookupSubcommand(String cmd) {
        return cmd.equals("l") || cmd.equals("lookup");
    }

    private List<String> getHelpTopics(CommandSender sender) {
        List<String> topics = new ArrayList<>(HELP.length);
        for (String topic : HELP) {
            if (canViewHelpTopic(sender, topic)) {
                topics.add(topic);
            }
        }
        return topics;
    }

    private boolean canViewHelpTopic(CommandSender sender, String topic) {
        switch (topic) {
            case "inspect":
            case "i":
                return canUseSubcommand(sender, "inspect");
            case "rollback":
                return canUseSubcommand(sender, "rollback");
            case "restore":
                return canUseSubcommand(sender, "restore");
            case "lookup":
                return canUseSubcommand(sender, "lookup");
            case "near":
                return canUseSubcommand(sender, "near");
            case "page":
                return canUseSubcommand(sender, "page");
            case "purge":
                return canUseSubcommand(sender, "purge");
            case "teleport":
            case "tp":
                return canUseSubcommand(sender, "teleport");
            case "status":
            case "stats":
            case "version":
                return canUseSubcommand(sender, "status");
            case "database":
                return canUseSubcommand(sender, "database");
            case "migrate":
                return canUseSubcommand(sender, "migrate");
            case "reload":
                return canUseSubcommand(sender, "reload");
            case "undo":
                return canUseSubcommand(sender, "undo");
            case "consumer":
                return canUseSubcommand(sender, "consumer");
            case "filter":
                return sender.hasPermission("coreprotect.lookup");
            default:
                return sender.hasPermission("coreprotect.lookup")
                        || sender.hasPermission("coreprotect.rollback")
                        || sender.hasPermission("coreprotect.restore")
                        || sender.hasPermission("coreprotect.lookup.near");
        }
    }

    private boolean canUseSubcommand(CommandSender sender, String name) {
        Subcommand subcommand = router.find(name);
        return subcommand != null && subcommand.canUse(sender);
    }

    private List<String> getFirstLevelCompletions(CommandSender sender, String argument) {
        String arg = argument.toLowerCase(Locale.ROOT);
        List<String> completions = new ArrayList<>();
        for (String name : router.subcommandNames()) {
            Subcommand subcommand = router.find(name);
            if (subcommand != null && subcommand.canUse(sender)) {
                completions.add(name);
            }
        }
        return StringUtil.copyPartialMatches(arg, completions, new ArrayList<>(completions.size()));
    }

    private boolean hasLookupPermission(String baseCommand, CommandSender sender) {
        if (baseCommand.equals("near")) {
            return sender.hasPermission("coreprotect.lookup.near");
        }
        if (baseCommand.equals("purge")) {
            return false;
        }
        return sender.hasPermission("coreprotect.lookup") || sender.hasPermission("coreprotect.rollback") || sender.hasPermission("coreprotect.restore");
    }

    private boolean hasActionOrMaterialPermission(String baseCommand, CommandSender sender) {
        return hasLookupPermission(baseCommand, sender) || (baseCommand.equals("purge") && sender.hasPermission("coreprotect.purge"));
    }

    private boolean hasTimePermission(String baseCommand, CommandSender sender) {
        return hasLookupPermission(baseCommand, sender) || (baseCommand.equals("purge") && sender.hasPermission("coreprotect.purge"));
    }

    private boolean hasRadiusPermission(String baseCommand, CommandSender sender) {
        return hasTimePermission(baseCommand, sender);
    }

    private boolean hasPagePermission(CommandSender sender) {
        return LookupCommand.hasPaginationPermission(sender);
    }

    private boolean hasLookupCommand(String cmd, CommandSender sender) {
        return (sender.hasPermission("coreprotect.lookup") && (cmd.equals("l") || cmd.equals("lookup"))) || (sender.hasPermission("coreprotect.lookup.near") && cmd.equals("near")) || (sender.hasPermission("coreprotect.rollback") && (cmd.equals("rollback") || cmd.equals("rb") || cmd.equals("ro"))) || (sender.hasPermission("coreprotect.restore") && (cmd.equals("restore") || cmd.equals("rs") || cmd.equals("re")));
    }

    private static boolean isRollbackOrRestoreCommand(String cmd) {
        return cmd.equals("rollback") || cmd.equals("rb") || cmd.equals("ro")
                || cmd.equals("restore") || cmd.equals("rs") || cmd.equals("re");
    }

    private boolean isActionParam(String lastArg, String currentArg) {
        return lastArg.equals("a:") || lastArg.equals("action:") || currentArg.startsWith("a:") || currentArg.startsWith("action:");
    }

    private boolean isUserParam(String lastArg, String currentArg) {
        int separator = currentArg.indexOf(':');
        String key = separator < 0 ? lastArg : currentArg.substring(0, separator + 1);
        return key.equals("u:") || key.equals("user:") || key.equals("users:") || key.equals("p:");
    }

    private boolean isTimeParam(String lastArg, String currentArg) {
        return lastArg.equals("t:") || lastArg.equals("time:") || currentArg.startsWith("t:") || currentArg.startsWith("time:");
    }

    private boolean isPageParam(String lastArg, String currentArg) {
        return currentArg.startsWith("page:") || (lastArg.equals("page:") && currentArg.indexOf(':') < 0);
    }

    private boolean isRadiusParam(String lastArg, String currentArg) {
        return lastArg.equals("r:") || lastArg.equals("radius:") || currentArg.startsWith("r:") || currentArg.startsWith("radius:");
    }

    private boolean isMaterialParam(String lastArg, String currentArg) {
        for (String prefix : MATERIAL_PREFIXES) {
            if (lastArg.equals(prefix) || currentArg.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static class ParamState {
        boolean hasUser;
        boolean hasAction;
        boolean hasInclude;
        boolean hasExclude;
        boolean hasFilter;
        boolean hasRadius;
        boolean hasTime;
        boolean hasContainer;
        boolean hasCount;
        boolean hasSummary;
        boolean hasRollbackState;
        boolean hasPreview;
        boolean hasPage;
        boolean validContainer;
        boolean pageLookup;
    }

    private ParamState getParamState(CommandSender sender, String[] args) {
        ParamState state = new ParamState();
        String senderName = sender.getName();
        state.pageLookup = hasActivePageLookupSession(senderName);

        for (int i = 1; i < args.length; i++) {
            String arg = ParserUtils.normalize(args[i]);
            if (!recordModifierFlag(state, arg) && !recordPrimaryKeyedParam(state, args, i, arg)) {
                recordScopeOrMaterialParam(state, arg);
            }
        }

        if (!state.hasContainer) {
            state.validContainer = LookupCommand.hasContainerHistory(senderName);
        }

        return state;
    }

    private static boolean hasActivePageLookupSession(String senderName) {
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(senderName);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(senderName);
        if (lookupSession != null) {
            return true;
        }
        return inspectSession != null && (inspectSession.page() > 0 || inspectSession.history() != null);
    }

    private static boolean recordModifierFlag(ParamState state, String arg) {
        switch (arg) {
            case "#container" -> {
                state.hasContainer = true;
                return true;
            }
            case "#count", "#sum", "count", "sum" -> {
                state.hasCount = true;
                return true;
            }
            case "#summary" -> {
                state.hasSummary = true;
                return true;
            }
            default -> {
                // Fall through to parser modifier checks
            }
        }
        if (RollbackStateParser.isModifier(arg)) {
            state.hasRollbackState = true;
            return true;
        }
        if (ActionParser.isPreviewArgument(arg)) {
            state.hasPreview = true;
            return true;
        }
        return false;
    }

    private static boolean recordPrimaryKeyedParam(ParamState state, String[] args, int index, String arg) {
        if (arg.startsWith("f:") || arg.startsWith("filter:")) {
            state.hasFilter = true;
            return true;
        }
        if (isPositionalOrPrefixedUserArg(args, index, arg)) {
            state.hasUser = true;
            return true;
        }
        if (arg.startsWith("page:")) {
            state.hasPage = true;
            return true;
        }
        if (arg.startsWith("a:") || arg.startsWith("action:")) {
            state.hasAction = true;
            return true;
        }
        return false;
    }

    private static boolean isPositionalOrPrefixedUserArg(String[] args, int index, String arg) {
        if (hasUserPrefix(arg)) {
            return true;
        }
        return !arg.contains(":")
                && !args[index - 1].contains(":")
                && args.length > (index + 1)
                && !ActionParser.isModifier(arg);
    }

    private static boolean hasUserPrefix(String arg) {
        return arg.startsWith("u:") || arg.startsWith("user:") || arg.startsWith("users:") || arg.startsWith("p:");
    }

    private static void recordScopeOrMaterialParam(ParamState state, String arg) {
        if (MaterialParser.stripIncludePrefix(arg) != null) {
            state.hasInclude = true;
        }
        else if (arg.startsWith("t:") || arg.startsWith("time:")) {
            state.hasTime = true;
        }
        else if (MaterialParser.stripExcludePrefix(arg) != null) {
            state.hasExclude = true;
        }
        else if (arg.startsWith("r:") || arg.startsWith("radius:")) {
            state.hasRadius = true;
        }
    }

    private List<String> handleActionParamCompletions(String currentArg, String lastArg, String baseCommand) {
        String arg = "";
        String filter = lastArg;

        if (currentArg.contains(":")) {
            String[] split = currentArg.split(":", 2);
            filter = split[0] + ":";
            if (split.length > 1) {
                arg = split[1];
            }
        }
        else {
            filter = "";
            arg = currentArg;
        }

        List<String> completions;
        if (baseCommand.equals("purge")) {
            completions = LocalizedNames.isChineseMode()
                    ? new ArrayList<>(List.of("kill", "击杀"))
                    : new ArrayList<>(List.of("kill"));
        }
        else {
            completions = new ArrayList<>(Arrays.asList(ACTIONS));
            if (LocalizedNames.isChineseMode()) {
                completions.addAll(Arrays.asList(ACTIONS_ZH));
            }
        }
        for (int index = 0; index < completions.size(); index++) {
            completions.set(index, filter + completions.get(index));
        }
        return StringUtil.copyPartialMatches(filter + arg, completions, new ArrayList<>(completions.size()));
    }

    private List<String> handleUserParamCompletions(CommandSender sender, String currentArg) {
        String prefix = currentArg.substring(0, currentArg.indexOf(':') + 1);
        List<String> completions = filterVisibleOnlinePlayers(sender, Bukkit.getOnlinePlayers())
                .stream()
                .map(player -> prefix + player.getName())
                .collect(Collectors.toList());
        return StringUtil.copyPartialMatches(currentArg, completions, new ArrayList<>(completions.size()));
    }

    /**
     * M4: Filters out vanished players that the sender is not allowed to see.
     */
    public static List<Player> filterVisibleOnlinePlayers(CommandSender sender, java.util.Collection<? extends Player> onlinePlayers) {
        if (onlinePlayers == null || onlinePlayers.isEmpty()) {
            return Collections.emptyList();
        }
        Player viewer = sender instanceof Player ? (Player) sender : null;
        List<Player> visible = new ArrayList<>(onlinePlayers.size());
        for (Player target : onlinePlayers) {
            if (target != null && (viewer == null || viewer.canSee(target))) {
                visible.add(target);
            }
        }
        return visible;
    }

    private List<String> handleTimeParamCompletions(String currentArg, String lastArg) {
        String filter = lastArg;
        String arg = "";
        if (currentArg.contains(":")) {
            String[] split = currentArg.split(":", 2);
            filter = split[0] + ":";
            if (split.length > 1) {
                arg = split[1];
            }
        }
        else {
            filter = "";
            arg = currentArg;
        }

        List<String> completions = new ArrayList<>();
        if (arg.chars().allMatch(Character::isDigit)) {
            boolean addNumbers = true;
            if (currentArg.length() > 0) {
                char lastChar = currentArg.charAt(currentArg.length() - 1);
                if (Character.isDigit(lastChar)) {
                    completions.addAll(Arrays.asList(TIMES));
                    addNumbers = false;
                }
            }
            if (addNumbers) {
                completions.addAll(Arrays.asList(NUMBERS));
            }
        }

        completions = new ArrayList<>(completions);
        for (int index = 0; index < completions.size(); index++) {
            completions.set(index, filter + arg + completions.get(index));
        }

        return StringUtil.copyPartialMatches(filter + arg, completions, new ArrayList<>(completions.size()));
    }

    private List<String> handlePageParamCompletions(String currentArg) {
        String page = currentArg.substring(currentArg.indexOf(':') + 1);
        if (!page.chars().allMatch(Character::isDigit)) {
            return null;
        }
        return Arrays.stream(NUMBERS).filter(digit -> LookupCommand.parsePositiveInt(page + digit) > 0)
                .map(digit -> currentArg + digit).collect(Collectors.toList());
    }

    private List<String> handleRadiusParamCompletions(String currentArg, String lastArg, String baseCommand) {
        String filter = lastArg;
        String arg = "";
        if (currentArg.contains(":")) {
            String[] split = currentArg.split(":", 2);
            filter = split[0] + ":";
            if (split.length > 1) {
                arg = split[1];
            }
        }
        else {
            filter = "";
            arg = currentArg;
        }

        if (!baseCommand.equals("purge") && arg.chars().allMatch(Character::isDigit)) {
            List<String> completions = new ArrayList<>(Arrays.asList(NUMBERS));
            if (arg.length() < 2) {
                for (int index = 0; index < completions.size(); index++) {
                    completions.set(index, filter + arg + completions.get(index));
                }
            }
            return StringUtil.copyPartialMatches(filter + arg, completions, new ArrayList<>(completions.size()));
        }
        else if (baseCommand.equals("purge") || arg.startsWith("#")) {
            ArrayList<String> params = new ArrayList<>();
            params.add("#global");
            if (!baseCommand.equals("purge") && Bukkit.getServer().getPluginManager().getPlugin("WorldEdit") != null) {
                params.add("#worldedit");
            }
            List<World> worlds = Bukkit.getServer().getWorlds();
            for (World world : worlds) {
                params.add("#" + world.getName());
            }
            List<String> completions = new ArrayList<>(params);
            for (int index = 0; index < completions.size(); index++) {
                completions.set(index, filter + completions.get(index));
            }
            return StringUtil.copyPartialMatches(filter + arg, completions, new ArrayList<>(completions.size()));
        }

        return null;
    }

    private List<String> handleMaterialParamCompletions(String currentArg, String lastArg) {
        String filter = "";
        String arg = currentArg;
        for (String prefix : MATERIAL_PREFIXES) {
            if (currentArg.startsWith(prefix)) {
                filter = prefix;
                arg = currentArg.substring(prefix.length());
                break;
            }
        }

        initializeMaterialsIfNeeded();

        Set<String> ceIds = CraftEngineBridge.loadedIds();
        Set<String> ceZhNames = LocalizedNames.isChineseMode() ? CraftEngineBridge.loadedChineseNames() : Collections.emptySet();
        List<String> completions = new ArrayList<>(materials.size() + ceIds.size() + ceZhNames.size());
        for (String material : materials) {
            completions.add(filter + material);
        }
        for (String ceId : ceIds) {
            completions.add(filter + ceId);
        }
        for (String zhName : ceZhNames) {
            completions.add(filter + zhName);
        }
        return StringUtil.copyPartialMatches(filter + arg, completions, new ArrayList<>());
    }

    public static void setMaterialsForTest(List<String> testMaterials) {
        materials = testMaterials == null ? null : new ArrayList<>(testMaterials);
    }

    private void initializeMaterialsIfNeeded() {
        if (materials == null) {
            Set<String> materialList = new HashSet<>();

            for (Material material : Material.values()) {
                if (material.isBlock() || material.isItem()) {
                    materialList.add(material.name().toLowerCase(Locale.ROOT));
                }
            }
            materialList.add(Material.ARMOR_STAND.name().toLowerCase(Locale.ROOT));
            materialList.addAll(CommandParser.getTags().keySet());

            materials = new ArrayList<>(materialList);
        }
    }

    private List<String> handleSecondArgCompletions(CommandSender sender, String cmd0, String cmd1, ParamState paramState) {
        String argument0 = cmd0.toLowerCase(Locale.ROOT);
        String argument1 = cmd1.toLowerCase(Locale.ROOT);

        if (argument0.equals("purge") && sender.hasPermission("coreprotect.purge")) {
            List<String> completions = new ArrayList<>(Arrays.asList("t:", "r:", "i:", "e:", "a:kill"));
            return StringUtil.copyPartialMatches(argument1, completions, new ArrayList<>(completions.size()));
        }
        else if ((argument0.equals("inspect") || argument0.equals("i") || argument0.equals("inspector")) && sender.hasPermission("coreprotect.inspect")) {
            List<String> completions = new ArrayList<>(Arrays.asList("on", "off"));
            return StringUtil.copyPartialMatches(argument1, completions, new ArrayList<>(completions.size()));
        }
        else if (argument0.equals("migrate") && canUseSubcommand(sender, "migrate")) {
            List<String> completions = new ArrayList<>(Arrays.asList("start", "status", "stop", "reset"));
            return StringUtil.copyPartialMatches(argument1, completions, new ArrayList<>(completions.size()));
        }
        else if (argument0.equals("consumer") && sender.hasPermission("coreprotect.consumer")) {
            List<String> completions = new ArrayList<>(Arrays.asList("pause", "resume"));
            return StringUtil.copyPartialMatches(argument1, completions, new ArrayList<>(completions.size()));
        }
        else if (hasLookupCommand(argument0, sender)) {
            List<String> completions = new ArrayList<>(filterParams(true, argument0, argument1, paramState));
            completions.addAll(filterVisibleOnlinePlayers(sender, Bukkit.getOnlinePlayers()).stream()
                    .filter(player -> player.getName().toLowerCase(Locale.ROOT).startsWith(argument1))
                    .map(Player::getName)
                    .collect(Collectors.toList()));
            return StringUtil.copyPartialMatches(argument1, completions, new ArrayList<>(completions.size()));
        }

        return null;
    }

    private List<String> handlePurgeThirdArgCompletions(String arg1, String arg2) {
        String argument1 = ParserUtils.normalize(arg1);
        String argument2 = arg2.toLowerCase(Locale.ROOT);

        if (argument1.startsWith("t:") || argument1.startsWith("time:")) {
            List<String> completions = new ArrayList<>(Arrays.asList("r:", "i:", "e:", "a:kill"));
            return StringUtil.copyPartialMatches(argument2, completions, new ArrayList<>(completions.size()));
        }
        else if (argument1.startsWith("r:") || argument1.startsWith("radius:")
                || argument1.startsWith("a:") || argument1.startsWith("action:")
                || MaterialParser.stripIncludePrefix(argument1) != null
                || MaterialParser.stripExcludePrefix(argument1) != null) {
            List<String> completions = new ArrayList<>(Arrays.asList("t:"));
            return StringUtil.copyPartialMatches(argument2, completions, new ArrayList<>(completions.size()));
        }
        return Arrays.asList("");
    }

    private static boolean isBarePurgePrefix(String arg) {
        String normalized = ParserUtils.normalize(arg);
        return normalized.equals("t:") || normalized.equals("time:")
                || normalized.equals("r:") || normalized.equals("radius:")
                || normalized.equals("a:") || normalized.equals("action:")
                || "".equals(MaterialParser.stripIncludePrefix(normalized))
                || "".equals(MaterialParser.stripExcludePrefix(normalized));
    }

    private static boolean isCompletedSpacedPurgeValue(String prefix, String value) {
        String normalizedPrefix = ParserUtils.normalize(prefix);
        String normalizedValue = ParserUtils.normalize(value);
        if (normalizedValue.isEmpty() || normalizedValue.endsWith(",")
                || "#worldedit".equals(normalizedValue) || "#we".equals(normalizedValue)) {
            return false;
        }
        boolean isRadiusPrefix = normalizedPrefix.equals("r:") || normalizedPrefix.equals("radius:");
        boolean isMaterialPrefix = MaterialParser.stripIncludePrefix(normalizedPrefix) != null
                || MaterialParser.stripExcludePrefix(normalizedPrefix) != null;
        if (CommandArguments.isLookupTerminator(normalizedValue)) {
            if (isRadiusPrefix && "#global".equals(normalizedValue)) {
                return true;
            }
            if (isMaterialPrefix && "#container".equals(normalizedValue)) {
                return true;
            }
            return false;
        }
        if (normalizedValue.indexOf(':') < 0) {
            return true;
        }
        if (isRadiusPrefix) {
            return normalizedValue.startsWith("#");
        }
        return isMaterialPrefix;
    }

    private List<String> handleGenericLookupCompletions(String cmd, String currentArg, ParamState paramState) {
        ArrayList<String> params = filterParams(false, cmd, currentArg, paramState);
        List<String> completions = new ArrayList<>(params);
        return StringUtil.copyPartialMatches(currentArg, completions, new ArrayList<>(completions.size()));
    }

    private ArrayList<String> filterParams(boolean firstParam, String lastArgument, String argument, ParamState state) {
        ArrayList<String> params = new ArrayList<>();
        boolean isLookup = isLookupSubcommand(lastArgument);
        for (String param : PARAMS) {
            if (isParamAvailable(param, isLookup, state)) {
                params.add(param);
            }
        }
        if (firstParam && state.pageLookup && isLookup) {
            params.add("page:");
        }
        if (argument.startsWith("#")) {
            appendHashModifierParams(params, lastArgument, isLookup, state);
        }

        return params;
    }

    private static boolean isParamAvailable(String param, boolean isLookup, ParamState state) {
        return switch (param) {
            case "user:" -> !state.hasUser;
            case "time:" -> !state.hasTime;
            case "radius:" -> !state.hasRadius;
            case "action:" -> !state.hasAction;
            case "include:" -> !state.hasInclude;
            case "exclude:" -> !state.hasExclude;
            case "filter:" -> isLookup && !state.hasFilter;
            case "#container" -> !state.hasContainer && !state.hasRadius && state.validContainer;
            default -> false;
        };
    }

    private static void appendHashModifierParams(
            List<String> params,
            String lastArgument,
            boolean isLookup,
            ParamState state) {
        if (isLookup && !state.hasCount && !state.hasSummary) {
            params.add("#count");
            params.add("#summary");
        }
        if (isLookup && !state.hasRollbackState) {
            params.add("#rolledback");
            params.add("#restored");
        }
        if (!state.hasPreview && isRollbackOrRestoreCommand(lastArgument)) {
            params.add("#preview");
        }
    }
}
