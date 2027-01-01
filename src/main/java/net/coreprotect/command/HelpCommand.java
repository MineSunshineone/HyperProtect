package net.coreprotect.command;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.command.CommandSender;

import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class HelpCommand {

    @FunctionalInterface
    private interface TopicRenderer {
        void append(List<String> lines, String root);
    }

    private static final Map<String, TopicRenderer> COMMAND_TOPICS = buildCommandTopics();
    private static final Map<String, TopicRenderer> PARAM_TOPICS = buildParamTopics();

    protected static void runCommand(CommandSender player, boolean permission, String label, String[] args) {
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String safeLabel = resolveSafeLabel(label);
        String topic = (args != null && args.length > 1 && args[1] != null) ? args[1] : null;
        for (String line : renderHelpLines(safeLabel, topic)) {
            Chat.sendComponent(player, line);
        }
    }

    static List<String> renderHelpLines(String label, String topicArg) {
        String safeLabel = resolveSafeLabel(label);
        String root = "/" + safeLabel;
        List<String> lines = new ArrayList<>();

        if (topicArg == null || topicArg.isBlank()) {
            appendMainOverview(lines, root);
            return lines;
        }

        String normalized = topicArg.toLowerCase(Locale.ROOT).replaceAll("[^a-zA-Z]", "");
        lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.HELP_HEADER, "HyperProtect") + Color.WHITE + " -----");

        TopicRenderer renderer = resolveTopicRenderer(normalized, topicArg);
        if (renderer != null) {
            renderer.append(lines, root);
        }
        else {
            lines.add(Color.WHITE + Phrase.build(Phrase.HELP_NO_INFO, Color.WHITE, root + " help " + topicArg));
        }
        return lines;
    }

    private static String resolveSafeLabel(String label) {
        return (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
    }

    private static TopicRenderer resolveTopicRenderer(String normalized, String rawTopic) {
        if ("i".equals(normalized)) {
            return rawTopic.contains(":") ? PARAM_TOPICS.get("include") : COMMAND_TOPICS.get("inspect");
        }
        TopicRenderer commandRenderer = COMMAND_TOPICS.get(normalized);
        if (commandRenderer != null) {
            return commandRenderer;
        }
        if (LocationParser.stripCoordinatePrefix(normalized + ":") != null) {
            return HelpCommand::appendCoordinateHelp;
        }
        return PARAM_TOPICS.get(normalized);
    }

    private static Map<String, TopicRenderer> buildCommandTopics() {
        Map<String, TopicRenderer> topics = new HashMap<>();
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " help ", root + " help", Phrase.build(Phrase.HELP_LIST))), "help");
        registerTopic(topics, HelpCommand::appendInspectHelp, "inspect", "inspector", "in");
        registerTopic(topics, (lines, root) -> appendParamsHelp(lines, root, "lookup", Selector.FIRST, true),
                "params", "param", "parameters", "parameter");
        registerTopic(topics, (lines, root) -> appendParamsHelp(lines, root, "rollback", Selector.SECOND, false),
                "rollback", "rollbacks", "rb", "ro");
        registerTopic(topics, (lines, root) -> appendParamsHelp(lines, root, "restore", Selector.THIRD, false),
                "restore", "restores", "re", "rs");
        registerTopic(topics, HelpCommand::appendLookupHelp, "lookup", "lookups", "l");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " page ", Phrase.build(Phrase.USAGE_PAGE_LINES, root), Phrase.build(Phrase.HELP_LOOKUP_2))),
                "page", "pg");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " near", root + " near", Phrase.build(Phrase.HELP_NEAR_COMMAND))), "near");
        registerTopic(topics, HelpCommand::appendPurgeHelp, "purge", "purges");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " reload", root + " reload", Phrase.build(Phrase.HELP_RELOAD_COMMAND))), "reload");
        registerTopic(topics, HelpCommand::appendStatusHelp, "status", "stats", "version");
        registerTopic(topics, HelpCommand::appendDatabaseHelp, "database");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " migrate ", root + " migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none]",
                        Phrase.build(Phrase.HELP_MIGRATE_COMMAND))), "migrate");
        registerTopic(topics, HelpCommand::appendUndoHelp, "undo", "apply", "cancel");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " consumer ", root + " consumer <pause|resume>", Phrase.build(Phrase.HELP_CONSUMER_COMMAND))),
                "consumer");
        registerTopic(topics, (lines, root) -> lines.add(
                suggestLine(root + " tp ", Phrase.build(Phrase.USAGE_TELEPORT, root), Phrase.build(Phrase.HELP_TELEPORT))),
                "teleport", "tp");
        return Map.copyOf(topics);
    }

    private static Map<String, TopicRenderer> buildParamTopics() {
        Map<String, TopicRenderer> topics = new HashMap<>();
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_USER, Phrase.HELP_USER_1, Phrase.HELP_USER_2),
                "u", "user", "users", "uuser", "uusers");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_TIME, Phrase.HELP_TIME_1, Phrase.HELP_TIME_2),
                "t", "time", "ttime");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_RADIUS, Phrase.HELP_RADIUS_1, Phrase.HELP_RADIUS_2),
                "r", "radius", "rradius");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_ACTION, Phrase.HELP_ACTION_1, Phrase.HELP_ACTION_2),
                "a", "action", "actions", "aaction");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_FILTER_USAGE, Phrase.HELP_FILTER_1, Phrase.HELP_FILTER_2),
                "f", "filter", "ffilter");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_INCLUDE_TARGETS, Phrase.HELP_INCLUDE_1, Phrase.HELP_INCLUDE_2),
                "include", "iinclude", "b", "block", "blocks", "bblock", "bblocks");
        registerTopic(topics, (lines, root) -> appendTwoLineParamHelp(
                lines, root, Phrase.HELP_PARAM_EXCLUDE, Phrase.HELP_EXCLUDE_1, Phrase.HELP_EXCLUDE_2),
                "e", "exclude", "eexclude");
        return Map.copyOf(topics);
    }

    private static void registerTopic(Map<String, TopicRenderer> topics, TopicRenderer renderer, String... keys) {
        for (String key : keys) {
            topics.put(key, renderer);
        }
    }

    private static void appendInspectHelp(List<String> lines, String root) {
        lines.add(Color.DARK_AQUA + Phrase.build(Phrase.HELP_INSPECT_1));
        lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_2));
        lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_3));
        lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_4));
        lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_5));
        lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_6));
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_INSPECT_7).replace("/hp i", root + " i").replace("/co i", root + " i"));
    }

    private static void appendLookupHelp(List<String> lines, String root) {
        lines.add(suggestLine(root + " l ", root + " lookup " + Phrase.build(Phrase.HELP_SYNTAX_PARAMS),
                Phrase.build(Phrase.HELP_LOOKUP_SHORTCUT, root)));
        lines.add(suggestLine(root + " page ", Phrase.build(Phrase.USAGE_PAGE_LINES, root),
                Phrase.build(Phrase.HELP_LOOKUP_2)));
        lines.add(Color.GREY + Phrase.build(Phrase.HELP_LOOKUP_EXAMPLE, Color.WHITE + root));
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PARAMETER, root + " help params"));
    }

    private static void appendPurgeHelp(List<String> lines, String root) {
        lines.add(suggestLine(root + " purge t:30d", root + " purge " + Phrase.build(Phrase.HELP_SYNTAX_PARAMS),
                Phrase.build(Phrase.HELP_PURGE_1)));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_TIME) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_3));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_WORLD_RADIUS) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_4));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_INCLUDE) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_5));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_EXCLUDE) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_6));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_ACTION_KILL) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_7));
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PURGE_2, root + " purge t:30d"));
    }

    private static void appendStatusHelp(List<String> lines, String root) {
        lines.add(suggestLine(root + " status", root + " status", Phrase.build(Phrase.HELP_STATUS)));
        lines.add(suggestLine(root + " status detail", root + " status detail", Phrase.build(Phrase.STATUS_STORAGE_HEADER)));
    }

    private static void appendDatabaseHelp(List<String> lines, String root) {
        lines.add(suggestLine(root + " database check", root + " database check", Phrase.build(Phrase.HELP_DATABASE_COMMAND)));
        lines.add(Phrase.build(Phrase.DB_USAGE, root + " database"));
    }

    private static void appendUndoHelp(List<String> lines, String root) {
        lines.add(suggestLine(root + " undo", root + " undo", Phrase.build(Phrase.HELP_UNDO_COMMAND)));
        lines.add(suggestLine(root + " apply", root + " apply / " + root + " cancel",
                Phrase.build(Phrase.HELP_PREVIEW_COMMAND)));
    }

    private static void appendCoordinateHelp(List<String> lines, String root) {
        lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_RADIUS) + " c:<x,y,z> "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_COORDINATES));
    }

    private static void appendTwoLineParamHelp(
            List<String> lines,
            String root,
            Phrase usagePhrase,
            Phrase descriptionPhrase,
            Phrase examplePhrase) {
        lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(usagePhrase) + " "
                + Color.WHITE + "- " + Phrase.build(descriptionPhrase));
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(examplePhrase));
    }

    private static void appendMainOverview(List<String> lines, String root) {
        String params = Phrase.build(Phrase.HELP_SYNTAX_PARAMS);
        lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.HELP_HEADER, "HyperProtect") + Color.WHITE + " -----");
        lines.add(suggestLine(root + " help ", root + " help " + Color.GREY + Phrase.build(Phrase.HELP_SYNTAX_COMMAND), Phrase.build(Phrase.HELP_COMMAND)));
        lines.add(suggestLine(root + " i", root + " inspect", Phrase.build(Phrase.HELP_INSPECT_COMMAND)));
        lines.add(suggestLine(root + " l ", root + " lookup " + Color.GREY + params, Phrase.build(Phrase.HELP_LOOKUP_COMMAND)));
        lines.add(suggestLine(root + " near", root + " near", Phrase.build(Phrase.HELP_NEAR_COMMAND)));
        lines.add(suggestLine(root + " rb ", root + " rollback " + Color.GREY + params, Phrase.build(Phrase.HELP_ROLLBACK_COMMAND)));
        lines.add(suggestLine(root + " rs ", root + " restore " + Color.GREY + params, Phrase.build(Phrase.HELP_RESTORE_COMMAND)));
        lines.add(suggestLine(root + " undo", root + " undo / apply / cancel", Phrase.build(Phrase.HELP_UNDO_OVERVIEW)));
        lines.add(suggestLine(root + " purge t:30d", root + " purge " + Color.GREY + params, Phrase.build(Phrase.HELP_PURGE_COMMAND)));
        lines.add(suggestLine(root + " status", root + " status", Phrase.build(Phrase.HELP_STATUS_COMMAND)));
        lines.add(suggestLine(root + " database check", root + " database check", Phrase.build(Phrase.HELP_DATABASE_COMMAND)));
        lines.add(suggestLine(root + " migrate ", root + " migrate " + Color.GREY + "<start|status|stop>", Phrase.build(Phrase.HELP_MIGRATE_COMMAND)));
        lines.add(suggestLine(root + " reload", root + " reload", Phrase.build(Phrase.HELP_RELOAD_COMMAND)));
        lines.add(Color.DARK_AQUA + Phrase.build(Phrase.HELP_OVERVIEW_EXAMPLES_LABEL) + " " + Color.WHITE + Phrase.build(Phrase.HELP_OVERVIEW_EXAMPLES_BODY));
        String paramsBtn = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND
                + "|" + Chat.escapeComponent(root + " help params")
                + "|" + Chat.escapeComponentTags(Color.AQUA + Phrase.build(Phrase.HELP_OVERVIEW_PARAMS_BUTTON))
                + Chat.COMPONENT_TAG_CLOSE;
        lines.add(Color.GREY + Phrase.build(Phrase.HELP_OVERVIEW_FOOTER, paramsBtn));
    }

    private static void appendParamsHelp(List<String> lines, String root, String command, String selector, boolean includeFilter) {
        lines.add(Color.DARK_AQUA + root + " " + command + " " + Color.GREY + Phrase.build(Phrase.HELP_SYNTAX_PARAMS) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_1, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_USER) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_2, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_TIME) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_3, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_RADIUS) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_4, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + "c:<x,y,z> "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_COORDINATES));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_ACTION) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_5, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_BLOCK_INCLUDE) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_6, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_EXCLUDE) + " "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_7, selector));
        if (includeFilter) {
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_FILTER) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_FILTER_1));
        }
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PARAMETER, root + " help " + Phrase.build(Phrase.HELP_SYNTAX_PARAM)));
    }

    static String suggestLine(String suggestCmd, String displayCmd, String description) {
        String hover = Color.GREY + Phrase.build(Phrase.HELP_CLICK_SUGGEST, Color.WHITE + suggestCmd.trim());
        String clickable = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_SUGGEST
                + "|" + Chat.escapeComponent(suggestCmd)
                + "|" + Chat.escapeComponent(hover)
                + "|" + Chat.escapeComponent(displayCmd)
                + "|" + Chat.escapeComponent(displayCmd)
                + Chat.COMPONENT_TAG_CLOSE;
        return Color.DARK_AQUA + clickable + Color.WHITE + " - " + description;
    }
}
