package net.coreprotect.command;

import java.util.Locale;
import java.util.function.Consumer;

import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.IllegalPluginAccessException;

import net.coreprotect.CoreProtect;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import top.minesunshineone.hyperprotect.cleanup.CleanupService;

final class CleanupCommand implements Subcommand {
    @Override
    public String name() {
        return "cleanup";
    }

    @Override
    public String permission() {
        return "coreprotect.cleanup";
    }

    @Override
    public boolean canUse(CommandSender sender) {
        return sender.hasPermission(permission()) || sender.hasPermission("coreprotect.purge");
    }

    @Override
    public void execute(CommandSender sender, Command command, String label, String[] args) {
        String action = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        if (action.equals("status") && args.length == 2) {
            CleanupService.status().forEach(line -> Chat.sendMessage(sender, line));
        }
        else if (action.equals("stop") && args.length == 2) {
            Chat.sendMessage(sender, CleanupService.stop());
        }
        else if ((action.equals("run") || action.equals("dryrun"))
                && (args.length == 2 || (args.length == 3 && !args[2].isBlank()))) {
            String rule = args.length == 3 ? args[2] : null;
            Chat.sendMessage(sender, CleanupService.submit(rule, action.equals("dryrun"), feedback(sender)));
        }
        else {
            Chat.sendMessage(sender, Color.AQUA + "/" + label + " cleanup <status|stop>");
            Chat.sendMessage(sender, Color.AQUA + "/" + label + " cleanup <dryrun|run> [规则名]");
        }
    }

    private static Consumer<String> feedback(CommandSender sender) {
        CoreProtect plugin = CoreProtect.getInstance();
        Object region = sender instanceof BlockCommandSender block ? block.getBlock().getLocation() : sender;
        return line -> {
            if (plugin != null && plugin.isEnabled()) {
                try {
                    // Entity, block region, or global scheduler on Folia; main thread on Paper.
                    Scheduler.runTask(plugin, () -> Chat.sendMessage(sender, line), region);
                }
                catch (IllegalPluginAccessException ignored) {
                    // The plugin was disabled between the enabled check and scheduling.
                }
            }
        };
    }
}
