package net.coreprotect.command;

import java.util.List;
import java.util.Locale;

import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;

public class UndoCommand {
    protected static void runCommand(CommandSender user, Command command, boolean permission, String[] args) {
        if (!permission) {
            sendPrefixed(user, Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        if (args != null && args.length > 1) {
            sendPrefixed(user, Phrase.build(Phrase.INVALID_PARAMETER, args[1]));
            return;
        }

        try {
            List<Object> savedRollback = ConfigHandler.savedRollbackStore().resolveForCommand(user, ConfigHandler.lastRollback);
            if (savedRollback == null) {
                sendPrefixed(user, Phrase.build(Phrase.NO_ROLLBACK, Selector.SECOND));
                return;
            }
            executeSavedUndo(user, command, savedRollback);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static void executeSavedUndo(CommandSender user, Command command, List<Object> savedRollback) {
        long startTime = (Long) savedRollback.get(0);
        long endTime = (Long) savedRollback.get(1);
        String[] savedArgs = (String[]) savedRollback.get(2);
        Location location = (Location) savedRollback.get(3);
        if (hasPreviewArgument(savedArgs)) {
            CancelCommand.cancelPreview(user, command, savedRollback);
            return;
        }
        String[] undoArgs = savedArgs.clone();
        String flippedAction = resolveFlippedAction(undoArgs);
        if (flippedAction == null) {
            return;
        }
        undoArgs[0] = flippedAction;
        // M2: Strictly re-verify exact permission for the flipped target action (rollback vs restore).
        String requiredPermission = ApplyCommand.requiredPermissionForAction(flippedAction);
        if (requiredPermission == null || !user.hasPermission(requiredPermission)) {
            sendPrefixed(user, Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        RollbackRestoreCommand.runCommand(user, command, true, undoArgs, location, startTime, endTime, savedRollback);
    }

    private static boolean hasPreviewArgument(String[] savedArgs) {
        for (int i = 1; i < savedArgs.length; i++) {
            if (ActionParser.isPreviewArgument(savedArgs[i])) {
                return true;
            }
        }
        return false;
    }

    private static String resolveFlippedAction(String[] undoArgs) {
        if (undoArgs.length == 0 || undoArgs[0] == null) {
            return null;
        }
        return switch (undoArgs[0].toLowerCase(Locale.ROOT)) {
            case "rollback", "rb", "ro" -> "restore";
            case "restore", "rs", "re" -> "rollback";
            default -> null;
        };
    }

    private static void sendPrefixed(CommandSender user, String message) {
        Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }
}
