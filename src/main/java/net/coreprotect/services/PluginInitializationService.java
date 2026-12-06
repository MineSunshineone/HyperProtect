package net.coreprotect.services;

import java.io.File;
import java.util.Locale;

import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.Bukkit;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.CommandHandler;
import net.coreprotect.command.PurgeCommand;
import net.coreprotect.command.TabHandler;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.cleanup.CleanupService;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.language.Language;
import net.coreprotect.language.Phrase;
import net.coreprotect.listener.ListenerHandler;
import net.coreprotect.listener.player.inspector.BaseInspector;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.NetworkHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.thread.TickTimeMonitor;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.VersionUtils;

/**
 * Service responsible for plugin initialization tasks
 */
public class PluginInitializationService {

    private static final int BSTATS_PLUGIN_ID = 35912;

    private static volatile Metrics metrics;

    private PluginInitializationService() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Initializes plugin components and configurations
     *
     * @param plugin
     *            The CoreProtect plugin instance
     * @return true if initialization was successful, false otherwise
     */
    public static boolean initializePlugin(CoreProtect plugin) {
        CoreProtectRuntime runtime = plugin != null ? plugin.getRuntime() : null;
        if (runtime == null) {
            runtime = CoreProtectRuntime.forPlugin(plugin);
        }

        boolean start;
        try {
            CoreProtectRuntime.bindActive(runtime);
            ErrorReporter.enable();

            // Load language phrases
            Language.loadPhrases();

            // Capture primary-thread server port and cached license before startup checks
            NetworkHandler.setServerPort(plugin.getServer().getPort());
            NetworkHandler.loadCachedLicense();

            // Perform version checks
            start = VersionCheckService.performVersionChecks();
            if (!start) {
                runtime.markEnableFailed();
                ErrorReporter.abortOnStartupFailure();
                CoreProtectRuntime.unbindActive(runtime);
                return false;
            }

            if (!runtime.beginEnable()) {
                runtime.markEnableFailed();
                ErrorReporter.abortOnStartupFailure();
                CoreProtectRuntime.unbindActive(runtime);
                return false;
            }

            EntitySpawnTracking.clearSession();

            // Initialize core components
            PurgeCommand.resetShutdownCancellation();
            Consumer.initialize();

            // Register commands
            registerCommands(plugin);

            // Ensure data directory exists
            createDataDirectory();

            // Initialize configuration
            start = ConfigHandler.performInitialization(true);
            if (start) {
                runtime.markEnabled();
                new ListenerHandler(plugin);
            }
            else {
                EntitySpawnTracking.clearSession();
                runtime.markEnableFailed();
                ErrorReporter.abortOnStartupFailure();
                CoreProtectRuntime.unbindActive(runtime);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            EntitySpawnTracking.clearSession();
            runtime.markEnableFailed();
            ErrorReporter.abortOnStartupFailure();
            CoreProtectRuntime.unbindActive(runtime);
            return false;
        }
        catch (Error e) {
            EntitySpawnTracking.clearSession();
            runtime.markEnableFailed();
            ErrorReporter.abortOnStartupFailure();
            CoreProtectRuntime.unbindActive(runtime);
            throw e;
        }

        if (start) {
            // Display startup messages
            displayStartupMessages(plugin);

            // Start background services
            startBackgroundServices(plugin);

            // Start metrics
            enableMetrics(plugin);
        }

        return start;
    }

    /**
     * Registers plugin commands
     *
     * @param plugin
     *            The CoreProtect plugin instance
     */
    private static void registerCommands(JavaPlugin plugin) {
        TabHandler tabHandler = new TabHandler();
        CommandHandler executor = CommandHandler.getInstance();
        for (String name : new String[] { "hp", "hyperprotect", "co", "core", "coreprotect" }) {
            var command = plugin.getCommand(name);
            if (command != null) {
                command.setExecutor(executor);
                command.setTabCompleter(tabHandler);
            }
        }
    }

    /**
     * Creates the plugin data directory if it doesn't exist
     */
    private static void createDataDirectory() {
        File dataDirectory = new File(ConfigHandler.path);
        if (!dataDirectory.exists()) {
            dataDirectory.mkdirs();
        }
    }

    /**
     * Displays startup messages in the console
     *
     * @param plugin
     *            The CoreProtect plugin instance
     */
    private static void displayStartupMessages(JavaPlugin plugin) {
        ChatUtils.sendConsoleComponentStartup(Bukkit.getServer().getConsoleSender(), Phrase.build(Phrase.ENABLE_SUCCESS, ConfigHandler.EDITION_NAME));

        if (ConfigHandler.databaseType.isMySQL()) {
            Chat.console(Phrase.build(Phrase.USING_MYSQL));
        }
        else {
            Chat.console(Phrase.build(Phrase.USING_DATABASE, ConfigHandler.databaseType.getDisplayName()));
        }
    }

    /**
     * Starts background services
     *
     * @param plugin
     *            The CoreProtect plugin instance
     */
    private static void startBackgroundServices(CoreProtect plugin) {
        // Configure update check service and start network handler
        UpdateCheckService.configure(Config.getGlobal().CHECK_UPDATES, VersionUtils.getPluginVersion());
        Scheduler.scheduleSyncDelayedTask(plugin, () -> {
            try {
                NetworkHandler.startThread(new NetworkHandler(true, true));
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }, 0);

        // Start tick time monitor (only used where native tick timings are unavailable)
        TickTimeMonitor.initialize(plugin);

        // Start cache cleanup thread
        CacheHandler.startThread();

        // Start inspector lookup threads
        BaseInspector.startLookups();

        Consumer.startConsumer();
        CleanupService.start();
        EntitySpawnTracking.initializeLoadedEntities();
    }

    /**
     * Enables bStats metrics reporting for HyperProtect
     *
     * @param plugin
     *            The HyperProtect plugin instance
     */
    private static void enableMetrics(JavaPlugin plugin) {
        try {
            Metrics instance = new Metrics(plugin, BSTATS_PLUGIN_ID);
            instance.addCustomChart(new SimplePie("database_type", () -> {
                DatabaseType dbType = ConfigHandler.databaseType;
                return dbType != null ? dbType.getDisplayName() : "Unknown";
            }));
            instance.addCustomChart(new SimplePie("server_platform", () -> ConfigHandler.isFolia ? "Folia" : "Paper"));
            instance.addCustomChart(new SimplePie("craftengine_integration", () -> CraftEngineBridge.isAvailable() ? "Enabled" : "Disabled"));
            instance.addCustomChart(new SimplePie("plugin_language", () -> {
                Config global = Config.getGlobal();
                String lang = global != null ? global.LANGUAGE : null;
                if (lang == null || lang.isBlank()) {
                    return "unknown";
                }
                return lang.trim().toLowerCase(Locale.ROOT);
            }));
            metrics = instance;
        }
        catch (Exception e) {
            // Failed to connect to bStats server or something else went wrong
        }
    }

    /**
     * Stops the bStats scheduler so its thread does not outlive a disable
     */
    public static void disableMetrics() {
        Metrics current = metrics;
        metrics = null;
        if (current == null) {
            return;
        }

        try {
            current.shutdown();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }
}
