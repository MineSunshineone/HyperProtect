package net.coreprotect.services;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.command.PurgeCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.language.Phrase;
import net.coreprotect.listener.entity.VehicleDestroyListener;
import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.listener.player.PlayerQuitListener;
import net.coreprotect.listener.player.inspector.BaseInspector;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.NetworkHandler;
import net.coreprotect.thread.TickTimeMonitor;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.Teleport;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.VersionUtils;

/**
 * Service responsible for handling plugin shutdown operations
 */
public class ShutdownService {

    private static final long ALERT_INTERVAL_MS = 30 * 1000; // 30 seconds
    private static final long MAX_SHUTDOWN_WAIT_MS = 15 * 60 * 1000; // 15 minutes
    private static final long DB_UNREACHABLE_TIMEOUT_MS = 5 * 60 * 1000; // 5 minutes

    private ShutdownService() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Safely shuts down the plugin, ensuring all data is saved
     *
     * @param plugin
     *            The CoreProtect plugin instance
     */
    public static void safeShutdown(Plugin plugin) {
        CoreProtectRuntime runtime = plugin instanceof CoreProtect ? ((CoreProtect) plugin).getRuntime() : null;
        if (runtime != null && runtime != CoreProtectRuntime.installed()) {
            closeRetired(runtime);
            return;
        }
        boolean wasActive = wasPluginActive(runtime);
        boolean loggingComplete = false;
        try {
            beginShutdownDrain(runtime);
            try {
                loggingComplete = drainAndAwaitShutdown(plugin, runtime, wasActive);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                loggingComplete = false;
            }
            catch (Exception e) {
                loggingComplete = false;
                ErrorReporter.report(e);
            }
            finally {
                finishShutdownServices(runtime);
            }

            if (wasActive && loggingComplete) {
                Chat.console(Phrase.build(Phrase.DISABLE_SUCCESS, "HyperProtect v" + plugin.getDescription().getVersion()));
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    // A replacement owns the listeners, network, command pool and global flags. Only stop our resources.
    static void closeRetired(CoreProtectRuntime runtime) {
        Consumer.blockDatabaseReloadForShutdown(runtime.consumerState());
        CacheHandler.stopThread(runtime, 2000L);
        Consumer.closeStorageAfterShutdown(runtime.consumerState());
    }

    private static boolean wasPluginActive(CoreProtectRuntime runtime) {
        boolean runtimeActive = runtime != null && runtime.wasEverActivated();
        return runtimeActive || ConfigHandler.serverRunning || ConfigHandler.converterRunning || Consumer.isRunning();
    }

    private static void beginShutdownDrain(CoreProtectRuntime runtime) {
        if (runtime != null) {
            runtime.beginShutdown();
            runtime.runtimeFlags().setShutdownDrainRunning(true);
        }
        if (runtime == null || runtime == CoreProtectRuntime.installed()) ConfigHandler.shutdownDrainRunning = true;
    }

    private static boolean drainAndAwaitShutdown(Plugin plugin, CoreProtectRuntime runtime, boolean wasActive) throws InterruptedException {
        Consumer.blockDatabaseReloadForShutdown();
        if (ConfigHandler.worldeditEnabled) {
            VersionUtils.unloadWorldEdit();
        }
        PluginInitializationService.disableMetrics();

        // Log disconnections of online players if server is stopping
        queueStoppingServerDisconnections(plugin.getServer());

        // Revert any temporary teleport blocks
        revertTeleportBlocks();

        if (ConfigHandler.serverRunning) {
            EntitySpawnTracking.queueLoadedLocationsForShutdown();
        }

        int incompleteContainers = flushListenerQueues(plugin);

        long shutdownTime = System.currentTimeMillis();
        top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.requestStop();
        PurgeCommand.cancelForShutdown();
        waitForMaintenanceCompletion(shutdownTime);
        markServerStopped(runtime);
        Consumer.signalPriorityDataAvailable();
        long nextAlertTime = System.currentTimeMillis() + ALERT_INTERVAL_MS;

        if (wasActive && !Consumer.isPersistenceHalted()) {
            Chat.console(Phrase.build(Phrase.FINISHING_LOGGING));
        }

        return waitForPendingOperations(shutdownTime, nextAlertTime) && incompleteContainers == 0;
    }

    private static void queueStoppingServerDisconnections(Server server) {
        boolean serverStopping = server != null && PaperAdapter.ADAPTER != null && PaperAdapter.ADAPTER.isStopping(server);
        if (ConfigHandler.serverRunning && serverStopping) {
            for (Player player : server.getOnlinePlayers()) {
                PlayerQuitListener.queuePlayerQuit(player);
            }
        }
    }

    private static int flushListenerQueues(Plugin plugin) {
        VehicleDestroyListener.flushPendingRemovalsForShutdown();
        EntityInteractionListener.flushPendingInteractions();
        int incompleteContainers = InventoryChangeListener.flushPendingTransactionsForShutdown();
        if (incompleteContainers != 0) {
            plugin.getLogger().warning(Phrase.build(Phrase.SHUTDOWN_INCOMPLETE_CONTAINERS, Integer.toString(incompleteContainers)));
        }
        return incompleteContainers;
    }

    private static void markServerStopped(CoreProtectRuntime runtime) {
        if (runtime == null || runtime == CoreProtectRuntime.installed()) ConfigHandler.serverRunning = false;
        if (runtime != null) {
            runtime.runtimeFlags().setServerRunning(false);
        }
    }

    private static void finishShutdownServices(CoreProtectRuntime runtime) {
        if (runtime != null && runtime != CoreProtectRuntime.installed()) {
            closeRetired(runtime);
            return;
        }
        ConfigHandler.shutdownDrainRunning = false;
        ConfigHandler.serverRunning = false;
        if (runtime != null) {
            runtime.runtimeFlags().setShutdownDrainRunning(false);
            runtime.runtimeFlags().setServerRunning(false);
        }
        TickTimeMonitor.shutdown();
        CacheHandler.stopThread(2000L);
        NetworkHandler.stopThreads(2000L);
        UpdateCheckService.reset();
        BaseInspector.shutdown();
        CommandExecutorPool.shutdown();
        ConfigHandler.performDisable();
    }

    /**
     * Waits for pending operations (consumer tasks or conversions) to complete
     *
     * @param shutdownTime
     *            The time when shutdown began
     * @param nextAlertTime
     *            The time for the next status message
     */
    static boolean waitForPendingOperations(long shutdownTime, long nextAlertTime) throws InterruptedException {
        while (hasPendingShutdownOperation()) {
            long currentTime = System.currentTimeMillis();

            if (!ConfigHandler.databaseReachable && (currentTime - shutdownTime) >= DB_UNREACHABLE_TIMEOUT_MS) {
                Chat.console(Phrase.build(Phrase.DATABASE_UNREACHABLE));
                return false;
            }
            if ((currentTime - shutdownTime) >= MAX_SHUTDOWN_WAIT_MS) {
                Chat.console(Phrase.build(Phrase.LOGGING_TIME_LIMIT));
                return false;
            }
            if (currentTime >= nextAlertTime) {
                if (!ConfigHandler.converterRunning) {
                    long consumerCount = Consumer.getPendingQueueSize() + Process.getCurrentConsumerSize();
                    Chat.console(Phrase.build(Phrase.LOGGING_ITEMS, String.format("%,d", consumerCount)));
                }
                nextAlertTime = currentTime + ALERT_INTERVAL_MS;
            }
            Thread.sleep(100);
        }
        if (Consumer.isPersistenceHalted()) {
            return false;
        }
        if (Consumer.hasPendingConsumerData()) {
            Chat.console(Phrase.build(Phrase.DATABASE_QUEUE_LOSS));
            return false;
        }
        return true;
    }

    static void waitForMaintenanceCompletion(long shutdownTime) throws InterruptedException {
        long nextAlertTime = shutdownTime + ALERT_INTERVAL_MS;
        while (hasActiveMaintenanceOperation()) {
            long currentTime = System.currentTimeMillis();
            if (!ConfigHandler.databaseReachable && (currentTime - shutdownTime) >= DB_UNREACHABLE_TIMEOUT_MS) {
                Chat.console(Phrase.build(Phrase.DATABASE_UNREACHABLE));
                return;
            }
            if ((currentTime - shutdownTime) >= MAX_SHUTDOWN_WAIT_MS) {
                Chat.console(Phrase.build(Phrase.LOGGING_TIME_LIMIT));
                return;
            }
            if (currentTime >= nextAlertTime) {
                long consumerCount = Consumer.getPendingQueueSize() + Process.getCurrentConsumerSize();
                Chat.console(Phrase.build(Phrase.LOGGING_ITEMS, String.format("%,d", consumerCount)));
                nextAlertTime = currentTime + ALERT_INTERVAL_MS;
            }
            Thread.sleep(100);
        }
    }

    private static boolean hasPendingShutdownOperation() {
        return Consumer.isRunning() || ConfigHandler.converterRunning || hasActiveMaintenanceOperation();
    }

    private static boolean hasActiveMaintenanceOperation() {
        return ConfigHandler.purgeRunning
                || ConfigHandler.migrationRunning
                || Consumer.isBackgroundPurgeRunning()
                || PurgeCommand.isPurgeWorkerRunning()
                || Consumer.isDatabaseReloadRunning();
    }

    /**
     * Reverts any blocks that were temporarily changed during player teleports
     */
    private static void revertTeleportBlocks() {
        if (Teleport.revertBlocks.isEmpty()) {
            return;
        }
        try {
            Teleport.revertAllBlocks();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }
}
