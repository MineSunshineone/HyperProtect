package net.coreprotect.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.command.ui.MenuUi;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiDeliveryMode;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class HelpCommand {

    protected static void runCommand(CommandSender player, boolean permission, String label, String[] args) {
        if (UiContext.current() == UiFlag.DEFAULT && args != null) {
            CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
            if (flagResult.flag != UiFlag.DEFAULT) {
                try (UiContext.Scope ignored = UiContext.push(flagResult.flag)) {
                    runCommand(player, permission, label, flagResult.args);
                }
                return;
            }
            args = flagResult.args;
        }
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        String topic = (args != null && args.length > 1 && args[1] != null) ? args[1] : null;
        boolean dialogMode = player instanceof Player && UiDeliveryMode.resolve(player, false) == UiDeliveryMode.DIALOG;
        if (dialogMode) {
            if (topic != null && !topic.isBlank()) {
                if (MenuUi.showHelpTopic((Player) player, safeLabel, topic)) {
                    return;
                }
            }
            else if (MenuUi.showLauncher((Player) player, safeLabel)) {
                return;
            }
        }
        for (String line : renderHelpLines(safeLabel, topic)) {
            Chat.sendComponent(player, line);
        }
    }

    static List<String> renderHelpLines(String label, String topicArg) {
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        String root = "/" + safeLabel;
        List<String> lines = new ArrayList<>();

        if (topicArg == null || topicArg.isBlank()) {
            appendMainOverview(lines, root);
            return lines;
        }

        String normalized = topicArg.toLowerCase(Locale.ROOT).replaceAll("[^a-zA-Z]", "");
        lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.HELP_HEADER, "HyperProtect") + Color.WHITE + " -----");

        if (normalized.equals("help")) {
            lines.add(suggestLine(root + " help ", root + " help", Phrase.build(Phrase.HELP_LIST)));
        }
        else if (normalized.equals("inspect") || normalized.equals("inspector") || normalized.equals("in")
                || (normalized.equals("i") && !topicArg.contains(":"))) {
            lines.add(Color.DARK_AQUA + Phrase.build(Phrase.HELP_INSPECT_1));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_2));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_3));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_4));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_5));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_6));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_INSPECT_7).replace("/hp i", root + " i").replace("/co i", root + " i"));
        }
        else if (normalized.equals("params") || normalized.equals("param") || normalized.equals("parameters") || normalized.equals("parameter")) {
            appendParamsHelp(lines, root, "lookup", Selector.FIRST, true);
        }
        else if (normalized.equals("rollback") || normalized.equals("rollbacks") || normalized.equals("rb") || normalized.equals("ro")) {
            appendParamsHelp(lines, root, "rollback", Selector.SECOND, false);
        }
        else if (normalized.equals("restore") || normalized.equals("restores") || normalized.equals("re") || normalized.equals("rs")) {
            appendParamsHelp(lines, root, "restore", Selector.THIRD, false);
        }
        else if (normalized.equals("lookup") || normalized.equals("lookups") || normalized.equals("l")) {
            lines.add(suggestLine(root + " l ", root + " lookup " + Phrase.build(Phrase.HELP_SYNTAX_PARAMS),
                    Phrase.build(Phrase.HELP_LOOKUP_SHORTCUT, root)));
            lines.add(suggestLine(root + " page ", Phrase.build(Phrase.USAGE_PAGE_LINES, root),
                    Phrase.build(Phrase.HELP_LOOKUP_2)));
            lines.add(Color.GREY + Phrase.build(Phrase.HELP_LOOKUP_EXAMPLE, Color.WHITE + root));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PARAMETER, root + " help params"));
        }
        else if (normalized.equals("page") || normalized.equals("pg")) {
            lines.add(suggestLine(root + " page ", Phrase.build(Phrase.USAGE_PAGE_LINES, root),
                    Phrase.build(Phrase.HELP_LOOKUP_2)));
        }
        else if (normalized.equals("near")) {
            lines.add(suggestLine(root + " near", root + " near", Phrase.build(Phrase.HELP_NEAR_COMMAND)));
        }
        else if (normalized.equals("purge") || normalized.equals("purges")) {
            lines.add(suggestLine(root + " purge t:30d", root + " purge " + Phrase.build(Phrase.HELP_SYNTAX_PARAMS),
                    Phrase.build(Phrase.HELP_PURGE_1)));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_TIME) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_3));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_WORLD_RADIUS) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_4));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_INCLUDE) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_5));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_EXCLUDE) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_6));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + Phrase.build(Phrase.HELP_PARAM_ACTION_KILL) + " " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_7));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PURGE_2, root + " purge t:30d"));
        }
        else if (normalized.equals("reload")) {
            lines.add(suggestLine(root + " reload", root + " reload", Phrase.build(Phrase.HELP_RELOAD_COMMAND)));
        }
        else if (normalized.equals("status") || normalized.equals("stats") || normalized.equals("version")) {
            lines.add(suggestLine(root + " status", root + " status", Phrase.build(Phrase.HELP_STATUS)));
        }
        else if (normalized.equals("migrate")) {
            lines.add(suggestLine(root + " migrate ", root + " migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none]",
                    Phrase.build(Phrase.HELP_MIGRATE_COMMAND)));
        }
        else if (normalized.equals("undo") || normalized.equals("apply") || normalized.equals("cancel")) {
            lines.add(suggestLine(root + " undo", root + " undo", Phrase.build(Phrase.HELP_UNDO_COMMAND)));
            lines.add(suggestLine(root + " apply", root + " apply / " + root + " cancel",
                    Phrase.build(Phrase.HELP_PREVIEW_COMMAND)));
        }
        else if (normalized.equals("consumer")) {
            lines.add(suggestLine(root + " consumer ", root + " consumer <pause|resume>", Phrase.build(Phrase.HELP_CONSUMER_COMMAND)));
        }
        else if (normalized.equals("teleport") || normalized.equals("tp")) {
            lines.add(suggestLine(root + " tp ", Phrase.build(Phrase.USAGE_TELEPORT, root),
                    Phrase.build(Phrase.HELP_TELEPORT)));
        }
        else if (LocationParser.stripCoordinatePrefix(normalized + ":") != null) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_RADIUS) + " c:<x,y,z> "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_COORDINATES));
        }
        else if (normalized.equals("u") || normalized.equals("user") || normalized.equals("users") || normalized.equals("uuser") || normalized.equals("uusers")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_USER) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_USER_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_USER_2));
        }
        else if (normalized.equals("t") || normalized.equals("time") || normalized.equals("ttime")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_TIME) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_TIME_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_TIME_2));
        }
        else if (normalized.equals("r") || normalized.equals("radius") || normalized.equals("rradius")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_RADIUS) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_RADIUS_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_RADIUS_2));
        }
        else if (normalized.equals("a") || normalized.equals("action") || normalized.equals("actions") || normalized.equals("aaction")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_ACTION) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_ACTION_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_ACTION_2));
        }
        else if (normalized.equals("f") || normalized.equals("filter") || normalized.equals("ffilter")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_FILTER_USAGE) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_FILTER_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_FILTER_2));
        }
        else if (normalized.equals("i") || normalized.equals("include") || normalized.equals("iinclude")
                || normalized.equals("b") || normalized.equals("block") || normalized.equals("blocks")
                || normalized.equals("bblock") || normalized.equals("bblocks")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_INCLUDE_TARGETS) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_INCLUDE_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_INCLUDE_2));
        }
        else if (normalized.equals("e") || normalized.equals("exclude") || normalized.equals("eexclude")) {
            lines.add(Color.DARK_AQUA + root + " lookup " + Phrase.build(Phrase.HELP_PARAM_EXCLUDE) + " "
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_EXCLUDE_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_EXCLUDE_2));
        }
        else {
            lines.add(Color.WHITE + Phrase.build(Phrase.HELP_NO_INFO, Color.WHITE, root + " help " + topicArg));
        }
        return lines;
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

    private static String suggestLine(String suggestCmd, String displayCmd, String description) {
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
