package net.coreprotect.services;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
import net.coreprotect.config.ConfigFile;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.language.Language;
import net.coreprotect.language.LanguageService;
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

            // Load language phrases and pre-load configured language before startup checks
            Language.loadPhrases();
            preloadConfiguredLanguage(plugin);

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
                new ListenerHandler(plugin);

                // Start background services (starts Consumer last so pre-consumer failures stay clean)
                startBackgroundServices(plugin);

                // Mark runtime activated only after listeners and background services are live
                runtime.markEnabled();
                net.coreprotect.database.Database.scheduleDeferredIndexMaintenance();
                displayStartupMessages(plugin);

                // Start metrics
                enableMetrics(plugin);
            }
            else {
                cleanupFailedStartup(runtime);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            cleanupFailedStartup(runtime);
            return false;
        }
        catch (Error e) {
            cleanupFailedStartup(runtime);
            throw e;
        }

        return start;
    }

    private static void preloadConfiguredLanguage(CoreProtect plugin) {
        try {
            Path dataDirectory = (ConfigHandler.path != null && !ConfigHandler.path.isBlank())
                    ? Paths.get(ConfigHandler.path)
                    : (plugin != null && plugin.getDataFolder() != null ? plugin.getDataFolder().toPath() : null);
            if (dataDirectory == null) {
                return;
            }
            Path configPath = dataDirectory.resolve(ConfigFile.CONFIG);
            if (!Files.isRegularFile(configPath)) {
                return;
            }
            String configuredLanguage = readConfiguredLanguage(configPath);
            if (configuredLanguage != null && !configuredLanguage.isBlank()) {
                LanguageService.loadLocal(dataDirectory, configuredLanguage, null);
            }
        }
        catch (Throwable ignored) {
            // Never let a malformed or unreadable config.yml prevent startup checks
        }
    }

    static String readConfiguredLanguage(Path configPath) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
            boolean firstLine = true;
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (firstLine) {
                    firstLine = false;
                    line = stripLeadingBom(line);
                }
                String rawValue = extractTopLevelLanguageRawValue(line);
                if (rawValue != null) {
                    return parseYamlScalarValue(rawValue);
                }
            }
        }
        return null;
    }

    private static String stripLeadingBom(String line) {
        if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
            return line.substring(1);
        }
        return line;
    }

    private static String extractTopLevelLanguageRawValue(String line) {
        if (line.isEmpty() || Character.isWhitespace(line.charAt(0)) || line.startsWith("#")) {
            return null;
        }
        int colon = line.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        String key = line.substring(0, colon).strip();
        return "language".equalsIgnoreCase(key) ? line.substring(colon + 1) : null;
    }

    private static String parseYamlScalarValue(String rawValue) {
        int valueStart = skipLeadingWhitespace(rawValue);
        int commentIdx = findYamlComment(rawValue, valueStart);
        String uncommented = commentIdx >= 0 ? rawValue.substring(0, commentIdx) : rawValue;
        String value = unquoteYamlScalar(uncommented.strip());
        return value.isEmpty() ? null : value;
    }

    private static int skipLeadingWhitespace(String text) {
        int index = 0;
        while (index < text.length() && Character.isWhitespace(text.charAt(index))) {
            index++;
        }
        return index;
    }

    private static String unquoteYamlScalar(String value) {
        if (value.length() >= 2 && hasMatchingQuotes(value)) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    private static boolean hasMatchingQuotes(String value) {
        return (value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'"));
    }

    private static int findYamlComment(String line, int start) {
        int scanStart = start;
        if (start < line.length() && isYamlQuote(line.charAt(start))) {
            scanStart = findClosingQuote(line, start) + 1;
        }
        for (int index = scanStart; index < line.length(); index++) {
            if (line.charAt(index) == '#' && (index == start || Character.isWhitespace(line.charAt(index - 1)))) {
                return index;
            }
        }
        return -1;
    }

    private static boolean isYamlQuote(char character) {
        return character == '\'' || character == '"';
    }

    private static int findClosingQuote(String line, int quoteIndex) {
        char quote = line.charAt(quoteIndex);
        for (int index = quoteIndex + 1; index < line.length(); index++) {
            char character = line.charAt(index);
            if (quote == '"' && character == '\\') {
                index++;
            }
            else if (character == quote) {
                if (quote == '\'' && index + 1 < line.length() && line.charAt(index + 1) == quote) {
                    index++;
                }
                else {
                    return index;
                }
            }
        }
        return line.length();
    }

    private static void cleanupFailedStartup(CoreProtectRuntime runtime) {
        EntitySpawnTracking.clearSession();
        if (!Consumer.isRunning()) {
            Consumer.shutdownCleanup();
        }
        runtime.markEnableFailed();
        TickTimeMonitor.shutdown();
        CacheHandler.stopThread(2000L);
        NetworkHandler.stopThreads(2000L);
        UpdateCheckService.reset();
        BaseInspector.shutdown();
        ErrorReporter.abortOnStartupFailure();
        CoreProtectRuntime.unbindActive(runtime);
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

        var capabilities = ConfigHandler.getDatabaseCapabilities();
        String storageSummary = (capabilities.serverVersion().isKnown() || capabilities.isTimescaleActive() || capabilities.isMariaDb())
                ? capabilities.fullEngineSummary()
                : ConfigHandler.databaseType.getDisplayName();
        Chat.console(Phrase.build(Phrase.USING_DATABASE, storageSummary));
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

        EntitySpawnTracking.initializeLoadedEntities();
        Consumer.startConsumer();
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
        catch (Exception | LinkageError e) {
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
