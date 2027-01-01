package net.coreprotect.command.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.coreprotect.config.Config;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SessionActions;
import net.coreprotect.model.item.ItemTransactionActions;

/**
 * Parser for action-related command arguments
 */
public class ActionParser {

    private static final String[] ACTION_PREFIXES = {
            "action:",
            "a:"
    };

    private static final Map<String, ActionMapping> ACTION_MAPPINGS = buildActionMappings();

    private record ActionMapping(List<Integer> actions, EntityActionFilter filter) {
    }

    /**
     * Parse page from command arguments
     * 
     * @param argumentArray
     *            The command arguments
     * @return The processed argument array
     */
    public static String[] parsePage(String[] argumentArray) {
        if (argumentArray.length == 2) {
            String raw = argumentArray[1];
            String cleaned = ParserUtils.stripQuotesAndBackslashes(raw);
            String normalized = ParserUtils.normalize(raw);
            String stripped = ParserUtils.stripPrefixPreservingCase(cleaned, normalized, "page:");
            if (stripped != null) {
                String[] copy = argumentArray.clone();
                copy[1] = stripped;
                return copy;
            }
        }

        return argumentArray;
    }

    /**
     * Parse action from command arguments
     * 
     * @param inputArguments
     *            The command arguments
     * @return A list of action integers
     */
    public static List<Integer> parseAction(String[] inputArguments) {
        return parseAction(inputArguments, false);
    }

    public static List<Integer> parseAction(String[] inputArguments, boolean allowMultiple) {
        return parseActions(inputArguments, allowMultiple).getActions();
    }

    public static ParseResult parseActions(String[] inputArguments, boolean allowMultiple) {
        ParseResult current = new ParseResult(new ArrayList<>(), EntityActionFilter.DEFAULT);
        boolean expectingValue = false;

        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            if (expectingValue && MessageFilterParser.isLookupTerminator(argument)) {
                return invalidAction();
            }
            if (ParserUtils.equalsAny(argument, ACTION_PREFIXES)) {
                expectingValue = true;
                continue;
            }

            String actionSpec = resolveActionSpec(argument, expectingValue);
            expectingValue = false;
            if (actionSpec != null) {
                current = parseActionSpec(actionSpec, allowMultiple);
                if (current.getActions().contains(-1)) {
                    return current;
                }
            }
        }
        return expectingValue ? invalidAction() : current;
    }

    private static String resolveActionSpec(String argument, boolean expectingValue) {
        String stripped = ParserUtils.stripPrefix(argument, ACTION_PREFIXES);
        if (stripped != null) {
            return stripped;
        }
        return expectingValue ? argument : null;
    }

    private static ParseResult parseActionSpec(String rawSpec, boolean allowMultiple) {
        String actionSpec = rawSpec.startsWith("#") ? rawSpec.substring(1) : rawSpec;
        if (allowMultiple && actionSpec.contains(",")) {
            return parseMultipleActions(actionSpec);
        }
        return parseSingleAction(actionSpec);
    }

    private static ParseResult parseSingleAction(String actionSpec) {
        List<Integer> result = new ArrayList<>();
        EntityActionFilter filter = applySingleAction(actionSpec, result);
        return result.contains(-1) ? invalidAction() : new ParseResult(result, filter);
    }

    private static ParseResult parseMultipleActions(String actionSpec) {
        List<Integer> result = new ArrayList<>();
        EntityActionFilter entityActionFilter = EntityActionFilter.NONE;
        for (String action : actionSpec.split(",", -1)) {
            if (action.isEmpty()) {
                continue;
            }
            ParseResult parsedAction = parseSubActionToken(action);
            List<Integer> selectedActions = parsedAction.getActions();
            if (selectedActions.contains(-1)) {
                return invalidAction();
            }
            if (!result.isEmpty() && lookupFamily(result.get(0)) != lookupFamily(selectedActions.get(0))) {
                return new ParseResult(List.of(-1), EntityActionFilter.NONE, action);
            }
            result.addAll(selectedActions);
            entityActionFilter = entityActionFilter.merge(parsedAction.getEntityActionFilter());
        }
        return result.isEmpty() ? invalidAction() : new ParseResult(result, entityActionFilter);
    }

    private static ParseResult parseSubActionToken(String token) {
        String normalized = ParserUtils.stripPrefix(ParserUtils.normalize("a:" + token), ACTION_PREFIXES);
        if (normalized == null || normalized.isEmpty()) {
            return invalidAction();
        }
        String cleanToken = normalized.startsWith("#") ? normalized.substring(1) : normalized;
        return parseSingleAction(cleanToken);
    }

    private static ParseResult invalidAction() {
        return new ParseResult(List.of(-1), EntityActionFilter.NONE);
    }

    private static int lookupFamily(int action) {
        switch (action) {
            case LookupActions.BLOCK_PLACE:
            case LookupActions.INTERACTION:
            case LookupActions.ENTITY_KILL:
            case LookupActions.ENTITY_SPAWN:
                return LookupActions.BLOCK_BREAK;
            case LookupActions.ITEM:
                return LookupActions.CONTAINER;
            case LookupActions.COMMAND:
                return LookupActions.CHAT;
            default:
                return action;
        }
    }

    private static EntityActionFilter applySingleAction(String argument, List<Integer> result) {
        ActionMapping mapping = ACTION_MAPPINGS.get(argument);
        if (mapping == null) {
            result.add(-1);
            return EntityActionFilter.NONE;
        }
        result.addAll(mapping.actions());
        return mapping.filter();
    }

    private static Map<String, ActionMapping> buildActionMappings() {
        Map<String, ActionMapping> mappings = new HashMap<>();
        registerBlockAndEntityActions(mappings);
        registerContainerAndItemActions(mappings);
        registerSessionAndTextActions(mappings);
        return Collections.unmodifiableMap(mappings);
    }

    private static void registerBlockAndEntityActions(Map<String, ActionMapping> mappings) {
        registerAction(mappings, EntityActionFilter.ALIASED, List.of(LookupActions.BLOCK_BREAK),
                "broke", "break", "remove", "destroy", "block-break", "block-remove", "-block", "-blocks", "block-", "破坏", "-方块", "破坏方块");
        registerAction(mappings, EntityActionFilter.ALIASED, List.of(LookupActions.BLOCK_PLACE),
                "placed", "place", "block-place", "+block", "+blocks", "block+", "放置", "+方块", "放置方块");
        registerAction(mappings, EntityActionFilter.ALIASED, List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE),
                "block", "blocks", "block-change", "change", "changes", "方块");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.INTERACTION),
                "click", "clicks", "interact", "interaction", "player-interact", "player-interaction", "player-click", "交互", "点击");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.ENTITY_KILL),
                "death", "deaths", "entity-death", "entity-deaths", "kill", "kills", "entity-kill", "entity-kills", "击杀", "杀死", "死亡");
        registerAction(mappings, EntityActionFilter.SPAWNED, List.of(LookupActions.ENTITY_SPAWN),
                "spawn", "spawns", "entity-spawn", "entity-spawns", "生成");
        registerAction(mappings, EntityActionFilter.SPAWNED, List.of(LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN),
                "实体");
    }

    private static void registerContainerAndItemActions(Map<String, ActionMapping> mappings) {
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER),
                "container", "container-change", "containers", "chest", "transaction", "transactions", "容器", "箱子");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER, ItemTransactionActions.REMOVE),
                "-container", "container-", "remove-container", "取出", "拿取", "-容器");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER, ItemTransactionActions.ADD),
                "+container", "container+", "container-add", "add-container", "存入", "放入", "+容器");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER, LookupActions.ITEM),
                "inv", "inventory", "inventories", "背包", "物品栏");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER, LookupActions.ITEM, ItemTransactionActions.ADD),
                "-inv", "inv-", "-inventory", "inventory-", "-inventories");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CONTAINER, LookupActions.ITEM, ItemTransactionActions.REMOVE),
                "+inv", "inv+", "+inventory", "inventory+", "+inventories");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.ITEM),
                "item", "items", "物品");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.ITEM, ItemTransactionActions.REMOVE),
                "-item", "item-", "-items", "items-", "drop", "drops", "deposit", "deposits", "deposited", "丢弃", "扔出", "-物品");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.ITEM, ItemTransactionActions.ADD),
                "+item", "item+", "+items", "items+", "pickup", "pickups", "withdraw", "withdraws", "withdrew", "拾取", "捡起", "+物品");
    }

    private static void registerSessionAndTextActions(Map<String, ActionMapping> mappings) {
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.CHAT),
                "chat", "chats", "message", "messages", "聊天", "消息");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.COMMAND),
                "command", "commands", "指令", "命令");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.SESSION, SessionActions.LOGIN),
                "logins", "login", "+session", "+sessions", "session+", "+connection", "connection+", "登录", "上线", "+会话");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.SESSION, SessionActions.LOGOUT),
                "logout", "logouts", "-session", "-sessions", "session-", "-connection", "connection-", "登出", "退出", "下线", "-会话");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.SESSION),
                "session", "sessions", "connection", "connections", "会话", "上下线");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.USERNAME),
                "username", "usernames", "user", "users", "name", "names", "uuid", "uuids", "username-change", "username-changes", "name-change", "name-changes", "改名", "用户名");
        registerAction(mappings, EntityActionFilter.NONE, List.of(LookupActions.SIGN),
                "sign", "signs", "牌子", "告示牌");
    }

    private static void registerAction(Map<String, ActionMapping> mappings, EntityActionFilter filter, List<Integer> actions, String... aliases) {
        ActionMapping mapping = new ActionMapping(actions, filter);
        for (String alias : aliases) {
            mappings.put(alias, mapping);
        }
    }

    public static final class ParseResult {

        private final List<Integer> actions;
        private final EntityActionFilter entityActionFilter;
        private final String incompatibleAction;

        private ParseResult(List<Integer> actions, EntityActionFilter entityActionFilter) {
            this(actions, entityActionFilter, null);
        }

        private ParseResult(List<Integer> actions, EntityActionFilter entityActionFilter, String incompatibleAction) {
            this.actions = actions;
            this.entityActionFilter = entityActionFilter;
            this.incompatibleAction = incompatibleAction;
        }

        public List<Integer> getActions() {
            return actions;
        }

        public EntityActionFilter getEntityActionFilter() {
            return entityActionFilter;
        }

        public String getIncompatibleAction() {
            return incompatibleAction;
        }
    }

    /**
     * Parse count flag from command arguments
     * 
     * @param inputArguments
     *            The command arguments
     * @return true if the count flag is present
     */
    public static boolean parseCount(String[] inputArguments) {
        for (int index = 1; index < inputArguments.length; index++) {
            if (isCountFlag(ParserUtils.normalize(inputArguments[index]))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parse summary output flag from command arguments
     *
     * @param inputArguments
     *            The command arguments
     * @return true if the summary flag is present
     */
    public static boolean parseSummary(String[] inputArguments) {
        for (int index = 1; index < inputArguments.length; index++) {
            if (isSummaryFlag(ParserUtils.normalize(inputArguments[index]))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parse noisy flag from command arguments
     * 
     * @param inputArguments
     *            The command arguments
     * @return 1 if noisy/verbose mode is enabled, 0 otherwise
     */
    public static int parseNoisy(String[] inputArguments) {
        int noisy = Config.getGlobal().VERBOSE ? 1 : 0;
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            if (isVerboseFlag(argument)) {
                noisy = 1;
            }
            else if (isSilentFlag(argument)) {
                noisy = 0;
            }
        }
        return noisy;
    }

    /**
     * Parse preview flag from command arguments
     * 
     * @param inputArguments
     *            The command arguments
     * @return 1 for preview, 2 for preview cancel, 0 otherwise
     */
    public static int parsePreview(String[] inputArguments) {
        int result = 0;
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            if (isPreviewNormalized(argument)) {
                result = 1;
            }
            else if (isPreviewCancelNormalized(argument)) {
                result = 2;
            }
        }
        return result;
    }

    public static boolean isPreviewArgument(String rawArgument) {
        return isPreviewNormalized(ParserUtils.normalize(rawArgument));
    }

    public static boolean isModifier(String rawArgument) {
        String normalized = ParserUtils.normalize(rawArgument);
        return isCountFlag(normalized)
                || isSummaryFlag(normalized)
                || isVerboseFlag(normalized)
                || isSilentFlag(normalized)
                || isPreviewNormalized(normalized)
                || isPreviewCancelNormalized(normalized);
    }

    private static boolean isCountFlag(String normalized) {
        return normalized.equals("#count") || normalized.equals("#sum") || normalized.equals("count") || normalized.equals("sum");
    }

    private static boolean isSummaryFlag(String normalized) {
        return normalized.equals("#summary");
    }

    private static boolean isVerboseFlag(String normalized) {
        return normalized.equals("n") || normalized.equals("noisy") || normalized.equals("v") || normalized.equals("verbose") || normalized.equals("#v") || normalized.equals("#verbose");
    }

    private static boolean isSilentFlag(String normalized) {
        return normalized.equals("#silent") || normalized.equals("silent");
    }

    private static boolean isPreviewNormalized(String normalized) {
        return normalized.equals("#preview") || normalized.equals("preview");
    }

    private static boolean isPreviewCancelNormalized(String normalized) {
        return normalized.equals("#preview_cancel") || normalized.equals("#preview-cancel") || normalized.equals("preview_cancel") || normalized.equals("preview-cancel");
    }
}
