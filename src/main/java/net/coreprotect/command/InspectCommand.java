package net.coreprotect.command;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.lookup.PageRequest;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class InspectCommand {
    private record ParsedInspectMode(int commandValue, String invalidParameter) {}

    static void updateIndicator(Player player, boolean enabled) {
        CoreProtectRuntime.active().commandState().indicators().update(player, enabled);
    }

    protected static void runCommand(CommandSender player, boolean permission, String[] args) {
        runCommand(player, null, "hp", permission, args);
    }

    protected static void runCommand(CommandSender player, Command command, String label, boolean permission, String[] args) {
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        if (!(player instanceof Player)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_PLAYERS));
            return;
        }

        String safeLabel = resolveSafeLabel(command, label);
        if (tryRunInspectPage(player, command, safeLabel, args)) {
            return;
        }

        ParsedInspectMode parsed = parseInspectMode(args);
        if (parsed.invalidParameter() != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, parsed.invalidParameter()));
            return;
        }

        Map<String, Boolean> inspecting = ConfigHandler.inspecting;
        String playerName = player.getName();
        boolean wasEnabled;
        boolean enabled;
        synchronized (inspecting) {
            wasEnabled = Boolean.TRUE.equals(inspecting.get(playerName));
            enabled = parsed.commandValue() < 0 ? !wasEnabled : parsed.commandValue() == 1;
            inspecting.put(playerName, enabled);
        }
        updateIndicator((Player) player, enabled);
        Phrase phrase = enabled == wasEnabled ? Phrase.INSPECTOR_ERROR : Phrase.INSPECTOR_TOGGLED;
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(phrase, enabled ? Selector.FIRST : Selector.SECOND));
    }

    private static String resolveSafeLabel(Command command, String label) {
        if (label != null && !label.trim().isEmpty()) {
            return label.trim();
        }
        if (command != null && command.getName() != null && !command.getName().trim().isEmpty()) {
            return command.getName().trim();
        }
        return "hp";
    }

    private static boolean tryRunInspectPage(CommandSender player, Command command, String safeLabel, String[] args) {
        if (args == null || args.length < 2) {
            return false;
        }
        String firstArg = args[1] == null ? "" : args[1].trim();
        if (args.length == 2 && firstArg.equals("1")) {
            return false;
        }
        List<String> subArgs = Arrays.asList(args).subList(1, args.length);
        if (!PageRequest.fromArgs(subArgs).pageOnly) {
            return false;
        }
        Command resolvedCommand = command != null ? command : new Command(safeLabel) {
            @Override
            public boolean execute(CommandSender sender, String commandLabel, String[] commandArgs) {
                return false;
            }
        };
        LookupCommand.runPage(player, resolvedCommand, safeLabel, false, subArgs.toArray(new String[0]));
        return true;
    }

    private static ParsedInspectMode parseInspectMode(String[] args) {
        if (args == null || args.length < 2) {
            return new ParsedInspectMode(-1, null);
        }
        if (args.length > 2) {
            return new ParsedInspectMode(-1, args[2] == null ? "" : args[2]);
        }
        String rawArg = args[1] == null ? "" : args[1];
        switch (rawArg.toLowerCase(Locale.ROOT)) {
            case "on":
            case "enable":
            case "true":
            case "1":
                return new ParsedInspectMode(1, null);
            case "off":
            case "disable":
            case "false":
            case "0":
                return new ParsedInspectMode(0, null);
            case "toggle":
                return new ParsedInspectMode(-1, null);
            default:
                return new ParsedInspectMode(-1, rawArg);
        }
    }
}
