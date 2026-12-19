package net.coreprotect.command;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.lookup.PageRequest;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class InspectCommand {
    private static final ConcurrentMap<UUID, AtomicReference<Object>> indicators = new ConcurrentHashMap<>();

    static void updateIndicator(Player player, boolean enabled) {
        var id = player.getUniqueId();
        if (id == null) return;
        if (!enabled) {
            var slot = indicators.remove(id);
            Object previous = slot == null ? null : slot.get();
            if (previous != null) PaperAdapter.ADAPTER.cancelScheduledTask(previous);
            return;
        }
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) return;
        var slot = new AtomicReference<Object>();
        if (indicators.putIfAbsent(id, slot) != null) return;
        try {
            Object scheduled = PaperAdapter.ADAPTER.scheduleSyncRepeatingTask(plugin, () -> {
                if (indicators.get(id) != slot
                        || !player.isOnline()
                        || !Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName()))
                        || !player.hasPermission("coreprotect.inspect")) {
                    indicators.remove(id, slot);
                    Object active = slot.get();
                    if (active != null) PaperAdapter.ADAPTER.cancelScheduledTask(active);
                }
                else if (Config.getGlobal().INSPECTOR_ACTION_BAR) {
                    PaperAdapter.ADAPTER.sendInspectorActionBar(
                            player,
                            "HyperProtect",
                            " - " + Phrase.build(Phrase.INSPECTOR_TOGGLED, Selector.FIRST));
                }
            }, () -> indicators.remove(id, slot), player, 1L, 40L);
            slot.set(scheduled);
            // A concurrent toggle or entity retirement can win before the scheduler returns.
            if (scheduled != null && indicators.get(id) != slot) {
                PaperAdapter.ADAPTER.cancelScheduledTask(scheduled);
            }
        }
        finally {
            if (slot.get() == null) indicators.remove(id, slot);
        }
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

        String safeLabel = (label == null || label.trim().isEmpty())
                ? (command != null && command.getName() != null && !command.getName().trim().isEmpty() ? command.getName().trim() : "hp")
                : label.trim();

        if (args != null && args.length >= 2) {
            String firstArg = args[1] == null ? "" : args[1].trim();
            boolean numericEnableAlias = args.length == 2 && firstArg.equals("1");
            if (!numericEnableAlias) {
                List<String> subArgs = Arrays.asList(args).subList(1, args.length);
                if (PageRequest.fromArgs(subArgs).pageOnly) {
                    Command resolvedCommand = command != null ? command : new Command(safeLabel) {
                        @Override
                        public boolean execute(CommandSender sender, String commandLabel, String[] commandArgs) {
                            return false;
                        }
                    };
                    LookupCommand.runPage(player, resolvedCommand, safeLabel, false, subArgs.toArray(new String[0]));
                    return;
                }
            }
        }

        int commandValue = -1;
        String invalidParameter = args != null && args.length > 2 ? (args[2] == null ? "" : args[2]) : null;
        if (args != null && args.length == 2) {
            String rawArg = args[1] == null ? "" : args[1];
            switch (rawArg.toLowerCase(Locale.ROOT)) {
                case "on":
                case "enable":
                case "true":
                case "1":
                    commandValue = 1;
                    break;
                case "off":
                case "disable":
                case "false":
                case "0":
                    commandValue = 0;
                    break;
                case "toggle":
                    break;
                default:
                    invalidParameter = rawArg;
            }
        }
        if (invalidParameter != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, invalidParameter));
            return;
        }

        Map<String, Boolean> inspecting = ConfigHandler.inspecting;
        String playerName = player.getName();
        boolean wasEnabled;
        boolean enabled;
        synchronized (inspecting) {
            wasEnabled = Boolean.TRUE.equals(inspecting.get(playerName));
            enabled = commandValue < 0 ? !wasEnabled : commandValue == 1;
            inspecting.put(playerName, enabled);
        }
        updateIndicator((Player) player, enabled);
        Phrase phrase = enabled == wasEnabled ? Phrase.INSPECTOR_ERROR : Phrase.INSPECTOR_TOGGLED;
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(phrase, enabled ? Selector.FIRST : Selector.SECOND));
    }
}
