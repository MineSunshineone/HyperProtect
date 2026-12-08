package net.coreprotect.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;

public class ApplyCommand {
    protected static void runCommand(CommandSender user, Command command, boolean permission, String[] args) {
        CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
        UiFlag activeFlag = UiContext.current();
        if (activeFlag == UiFlag.DEFAULT && flagResult.flag != UiFlag.DEFAULT) {
            activeFlag = flagResult.flag;
        }
        try (UiContext.Scope ignored = UiContext.push(activeFlag)) {
            if (!permission) {
                Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
                return;
            }

            try {
                applySavedPreview(user, command, ConfigHandler.savedRollbackStore().resolveForCommand(user, ConfigHandler.lastRollback));
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    public static void applySavedPreview(CommandSender user, Command command, List<Object> savedRollback) {
        if (savedRollback != null) {
            long startTime = (Long) savedRollback.get(0);
            long endTime = (Long) savedRollback.get(1);
            String[] savedArgs = (String[]) savedRollback.get(2);
            Location location = (Location) savedRollback.get(3);
            List<String> appliedArgs = new ArrayList<>(savedArgs.length);
            if (savedArgs.length > 0) {
                appliedArgs.add(savedArgs[0]);
            }
            boolean valid = false;
            for (int i = 1; i < savedArgs.length; i++) {
                if (ActionParser.isPreviewArgument(savedArgs[i])) {
                    valid = true;
                }
                else {
                    appliedArgs.add(savedArgs[i]);
                }
            }
            if (valid) {
                // M2: Strictly re-verify exact permission for the saved target action (rollback vs restore).
                String targetSubcommand = appliedArgs.isEmpty() || appliedArgs.get(0) == null ? "" : appliedArgs.get(0).toLowerCase(Locale.ROOT);
                String requiredPermission = requiredPermissionForAction(targetSubcommand);
                if (requiredPermission == null || !user.hasPermission(requiredPermission)) {
                    Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
                    return;
                }
                RollbackRestoreCommand.runCommand(user, command, true, appliedArgs.toArray(new String[0]), location, startTime, endTime, savedRollback);
                return;
            }
        }
        Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_ROLLBACK, Selector.FIRST));
    }

    public static String requiredPermissionForAction(String subcommand) {
        if (subcommand == null) {
            return null;
        }
        switch (subcommand.toLowerCase(Locale.ROOT)) {
            case "rollback":
            case "rb":
            case "ro":
                return "coreprotect.rollback";
            case "restore":
            case "rs":
            case "re":
                return "coreprotect.restore";
            default:
                return null;
        }
    }
}
