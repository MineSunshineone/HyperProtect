package net.coreprotect.command;

import java.util.Locale;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class ConsumerCommand {

    private ConsumerCommand() {
        throw new IllegalStateException("Command class");
    }

    protected static void runCommand(final CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(final CommandSender player, String label, boolean permission, String[] args) {
        String safeLabel = resolveSafeLabel(label);
        if (!checkPreconditions(player, permission)) {
            return;
        }

        Boolean pauseCommand = parsePauseAction(args);
        if (pauseCommand != null) {
            applyConsumerToggle(player, pauseCommand.booleanValue());
            return;
        }

        sendPrefixed(player, Phrase.build(Phrase.MISSING_PARAMETERS, Color.WHITE, "/" + safeLabel + " consumer <pause|resume>"));
    }

    private static String resolveSafeLabel(String label) {
        return (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
    }

    private static void sendPrefixed(CommandSender player, String message) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }

    private static boolean checkPreconditions(CommandSender player, boolean permission) {
        if (!permission) {
            sendPrefixed(player, Phrase.build(Phrase.NO_PERMISSION));
            return false;
        }
        if (!(player instanceof ConsoleCommandSender)) {
            sendPrefixed(player, Phrase.build(Phrase.COMMAND_CONSOLE));
            return false;
        }
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            sendPrefixed(player, Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        if (ConfigHandler.purgeRunning) {
            sendPrefixed(player, Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return false;
        }
        if (Consumer.isPersistenceHalted() || Consumer.isDatabaseReloadPaused()) {
            sendPrefixed(player, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        return CoreProtectRuntime.checkCommandReadiness(player, false);
    }

    private static Boolean parsePauseAction(String[] args) {
        if (args == null || args.length != 2 || args[1] == null) {
            return null;
        }
        return switch (args[1].toLowerCase(Locale.ROOT)) {
            case "pause", "disable", "stop" -> Boolean.TRUE;
            case "resume", "enable", "start" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static void applyConsumerToggle(CommandSender player, boolean pauseCommand) {
        String selector = pauseCommand ? Selector.FIRST : Selector.SECOND;
        if (ConfigHandler.pauseConsumer == pauseCommand) {
            sendPrefixed(player, Phrase.build(Phrase.CONSUMER_ERROR, selector));
            return;
        }
        if (Consumer.trySetManualPause(pauseCommand)) {
            sendPrefixed(player, Phrase.build(Phrase.CONSUMER_TOGGLED, selector));
            return;
        }
        sendPrefixed(player, Phrase.build(Phrase.DATABASE_BUSY));
    }

}
