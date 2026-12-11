package net.coreprotect.command;

import org.bukkit.command.CommandSender;

import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.cleanup.CleanupService;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.OperationTiming;

public class ReloadCommand {

    protected static void runCommand(final CommandSender player, boolean permission, String[] args) {
        if (permission) {
            if (args != null && args.length > 1) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, args[1]));
                return;
            }
            if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
                return;
            }
            if (ConfigHandler.purgeRunning) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
                return;
            }
            if (Consumer.isDatabaseReloadRunning()) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.RELOAD_IN_PROGRESS));
                return;
            }
            if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
                return;
            }
            LookupThrottle.Claim claim = LookupThrottle.acquire(player, 100);
            if (claim == null) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
                return;
            }

            OperationTiming.AsyncTimer timing = OperationTiming.handoff(player, "/hp reload");
            try {
                new Thread(() -> {
                    try {
                        performReload(player, claim::close);
                    }
                    catch (Exception e) {
                        ErrorReporter.report(e);
                    }
                    finally {
                        claim.close();
                        timing.finish();
                    }
                }).start();
            }
            catch (RuntimeException | Error e) {
                claim.close();
                timing.finish();
                throw e;
            }
        }
        else {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
        }
    }

    static boolean performReload(CommandSender player) throws InterruptedException {
        return performReload(player, null);
    }

    static boolean performReload(CommandSender player, Runnable beforeCompletionOutput) throws InterruptedException {
        boolean reloaded = CoreProtectRuntime.active().performLegacyReload(player, beforeCompletionOutput);
        if (reloaded) CleanupService.reload();
        return reloaded;
    }
}
