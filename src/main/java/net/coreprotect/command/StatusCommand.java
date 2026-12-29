package net.coreprotect.command;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginDescriptionFile;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MemoryConfig;
import net.coreprotect.consumer.BoundedDiskSpillQueue;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.config.MemoryDiagnostics;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.ingest.AuditIngestQueue;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineProvider;
import top.minesunshineone.hyperprotect.status.StatusDetails;
import top.minesunshineone.hyperprotect.status.StorageStatus;
import net.coreprotect.language.Phrase;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.services.UpdateCheckService;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.OperationTiming;
import top.minesunshineone.hyperprotect.runtime.BuildMetadata;

public class StatusCommand {

    public static final long STATUS_COOLDOWN_MILLIS = 3_000L;

    public record PoolMetrics(boolean initialized, int active, int idle, int total, int max) {
        public static final PoolMetrics UNINITIALIZED = new PoolMetrics(false, 0, 0, 0, 0);
    }

    public record StatusSnapshot(
            String commandLabel,
            String editionName,
            String version,
            String initialDbVersion,
            DatabaseType databaseType,
            String tablePrefix,
            boolean databaseOpen,
            boolean persistenceHalted,
            boolean databaseReachable,
            boolean consumerRunning,
            long pendingQueueCount,
            int inMemoryQueueSize,
            int maxInMemoryCapacity,
            long spilledQueueSize,
            long droppedMachineCount,
            PoolMetrics writePool,
            PoolMetrics readPool,
            boolean craftEngineAvailable,
            int ceItemCount,
            int ceBlockCount,
            int ceFurnitureCount,
            int ceTotalIds,
            boolean worldEditInstalled,
            boolean worldEditEnabled,
            boolean farmControlEnabled,
            FarmControlConfig.Mode farmControlMode,
            int farmHotspotCount,
            long farmEventCount,
            long autoPurgeRows,
            int cpuCores,
            long usedHeapBytes,
            long maxHeapBytes,
            PostgresSchema.InitializationResult postgresInit,
            DatabaseCapabilities databaseCapabilities) {

        public StatusSnapshot(
                String commandLabel,
                String editionName,
                String version,
                String initialDbVersion,
                DatabaseType databaseType,
                String tablePrefix,
                boolean databaseOpen,
                boolean persistenceHalted,
                boolean databaseReachable,
                boolean consumerRunning,
                long pendingQueueCount,
                int inMemoryQueueSize,
                int maxInMemoryCapacity,
                long spilledQueueSize,
                long droppedMachineCount,
                PoolMetrics writePool,
                PoolMetrics readPool,
                boolean craftEngineAvailable,
                int ceItemCount,
                int ceBlockCount,
                int ceFurnitureCount,
                int ceTotalIds,
                boolean worldEditInstalled,
                boolean worldEditEnabled,
                boolean farmControlEnabled,
                FarmControlConfig.Mode farmControlMode,
                int farmHotspotCount,
                long farmEventCount,
                long autoPurgeRows,
                int cpuCores,
                long usedHeapBytes,
                long maxHeapBytes,
                PostgresSchema.InitializationResult postgresInit) {
            this(
                    commandLabel,
                    editionName,
                    version,
                    initialDbVersion,
                    databaseType,
                    tablePrefix,
                    databaseOpen,
                    persistenceHalted,
                    databaseReachable,
                    consumerRunning,
                    pendingQueueCount,
                    inMemoryQueueSize,
                    maxInMemoryCapacity,
                    spilledQueueSize,
                    droppedMachineCount,
                    writePool,
                    readPool,
                    craftEngineAvailable,
                    ceItemCount,
                    ceBlockCount,
                    ceFurnitureCount,
                    ceTotalIds,
                    worldEditInstalled,
                    worldEditEnabled,
                    farmControlEnabled,
                    farmControlMode,
                    farmHotspotCount,
                    farmEventCount,
                    autoPurgeRows,
                    cpuCores,
                    usedHeapBytes,
                    maxHeapBytes,
                    postgresInit,
                    null);
        }
    }

    protected static void runCommand(CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(CommandSender player, String label, boolean permission, String[] args) {
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String page = args != null && args.length > 1 ? args[1] : "1";
        boolean detail = "detail".equalsIgnoreCase(page) || "details".equalsIgnoreCase(page) || "2".equals(page);
        if ((args != null && args.length > 2) || (!detail && !"1".equals(page))) {
            String invalid = args != null && args.length > 2 ? args[2] : page;
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, invalid));
            return;
        }
        // L2 / H4: Throttle /hp status to prevent thread/query flooding.
        CommandThrottle.Claim claim = CommandThrottle.tryAcquireStatus(player, detail, STATUS_COOLDOWN_MILLIS);
        if (claim == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return;
        }

        CoreProtect instance = CoreProtect.getInstance();
        if (instance == null) {
            claim.cancel();
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.CORE_NOT_READY));
            return;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            claim.cancel();
            return;
        }
        if (instance.getServer() == null) {
            claim.cancel();
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.SERVER_NOT_READY));
            return;
        }
        PluginDescriptionFile description = detail ? null : instance.getDescription();
        boolean worldEditEnabled = ConfigHandler.worldeditEnabled;
        boolean worldEditInstalled = !detail && instance.getServer().getPluginManager() != null
                && instance.getServer().getPluginManager().getPlugin("WorldEdit") != null;
        World world = !detail && player instanceof Player ? ((Player) player).getWorld() : null;
        boolean includesSenderCommand = world != null && Config.getConfig(world).PLAYER_COMMANDS;
        OperationTiming.AsyncTimer timing = OperationTiming.handoff(player, detail ? "/hp status detail" : "/hp status");
        boolean submitted = CommandExecutorPool.submitStatus(player, () -> {
            try {
                List<String> lines;
                if (detail) {
                    // The storage page needs no hook inventory, player data or general status snapshot.
                    DatabaseType type = ConfigHandler.databaseType;
                    CoreProtectRuntime runtime = CoreProtectRuntime.active();
                    StorageStatus storage = runtime.hasOpenDatabase() && ConfigHandler.databaseReachable && !runtime.isDatabaseReopenRequired()
                            ? StorageStatus.capture(type, ConfigHandler.prefix, true) : StorageStatus.UNKNOWN;
                    lines = StatusDetails.storagePage(safeLabel, type, storage, MemoryDiagnostics.estimatedCoreBytes(Consumer.getIngestQueue()));
                }
                else {
                    CoreProtectRuntime runtime = CoreProtectRuntime.active();
                    boolean canQueryStorage = runtime.hasOpenDatabase()
                            && ConfigHandler.databaseReachable
                            && !runtime.isDatabaseReopenRequired();
                    StorageStatus storage = canQueryStorage
                            ? StorageStatus.capture(ConfigHandler.databaseType, ConfigHandler.prefix, false)
                            : StorageStatus.UNKNOWN;
                    StatusSnapshot snapshot = captureLiveSnapshot(safeLabel, description, worldEditEnabled, worldEditInstalled, includesSenderCommand);
                    BoundedDiskSpillQueue ingest = snapshot.consumerRunning() ? Consumer.getIngestQueue() : null;
                    lines = renderStatusLines(snapshot, ingest == null ? null : ingest.loadSnapshot(), storage);
                }
                for (String line : lines) {
                    Chat.sendComponent(player, line);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                claim.close();
                timing.finish();
            }
        });
        if (!submitted) {
            claim.cancel();
            timing.finish();
        }
    }

    static StatusSnapshot captureLiveSnapshot(
            String commandLabel,
            PluginDescriptionFile description,
            boolean worldEditEnabled,
            boolean worldEditInstalled,
            boolean includesSenderCommand) {
        String version = description != null && description.getVersion() != null
                ? description.getVersion()
                : BuildMetadata.pluginVersion();
        if (version == null) {
            version = "";
        }

        DatabaseType databaseType = ConfigHandler.databaseType;
        String firstVersion = databaseType == null ? "" : Patch.getFirstVersion();
        String prefix = ConfigHandler.prefix == null ? "" : ConfigHandler.prefix;

        boolean consumerRunning = Consumer.isRunning();
        long pendingCount = 0L;
        int inMemory = 0;
        int maxCapacity = 0;
        long spilled = 0L;
        long droppedMachine = 0L;
        if (consumerRunning) {
            BoundedDiskSpillQueue ingest = Consumer.getIngestQueue();
            if (ingest != null) {
                inMemory = ingest.inMemorySize();
                maxCapacity = ingest.maxInMemoryCapacity();
                spilled = ingest.spilledSize();
                droppedMachine = ingest.droppedMachineCount();
            }
            int currentConsumerSize = Process.getCurrentConsumerSize();
            long legacyPending = currentConsumerSize == 0
                    ? (long) Consumer.getConsumerSize(0) + Consumer.getConsumerSize(1)
                    : (long) Consumer.getConsumerSize(Consumer.currentConsumer == 1 ? 1 : 0) + currentConsumerSize;
            pendingCount = (long) inMemory + spilled + legacyPending;
            if (pendingCount >= 1L && includesSenderCommand) {
                pendingCount--;
            }
        }

        PoolMetrics writePool = readPoolMetrics(ConfigHandler.hikariDataSource);
        PoolMetrics readPool = readPoolMetrics(ConfigHandler.readOnlyHikariDataSource);

        boolean ceAvailable = CraftEngineBridge.isAvailable();
        CraftEngineProvider.LoadedCounts ceCounts = CraftEngineBridge.loadedCounts();
        int ceTotalIds = ceAvailable ? CraftEngineBridge.loadedIds().size() : 0;

        FarmControlEngine farmEngine = FarmControlEngine.active();
        FarmControlConfig farmConfig = farmEngine.config();

        Runtime runtime = Runtime.getRuntime();
        return new StatusSnapshot(
                commandLabel,
                ConfigHandler.EDITION_NAME,
                version,
                firstVersion,
                databaseType,
                prefix,
                CoreProtectRuntime.active().hasOpenDatabase(),
                Consumer.isPersistenceHalted(),
                ConfigHandler.databaseReachable && !CoreProtectRuntime.active().isDatabaseReopenRequired(),
                consumerRunning,
                pendingCount,
                inMemory,
                maxCapacity,
                spilled,
                droppedMachine,
                writePool,
                readPool,
                ceAvailable,
                ceCounts.items(),
                ceCounts.blocks(),
                ceCounts.furniture(),
                ceTotalIds,
                worldEditInstalled,
                worldEditEnabled,
                farmConfig.isEnabled(),
                farmConfig.getMode(),
                farmEngine.trackedHotspotCount(),
                farmEngine.totalSuppressedCount(),
                ConfigHandler.autoPurgeRowsPurged.get(),
                runtime.availableProcessors(),
                runtime.totalMemory() - runtime.freeMemory(),
                runtime.maxMemory(),
                ConfigHandler.postgresInitResult,
                StorageStatus.displayCapabilities(databaseType, prefix));
    }

    static List<String> renderStatusLines(StatusSnapshot s) {
        return renderStatusLines(s, null);
    }

    static List<String> renderStatusLines(StatusSnapshot s, AuditIngestQueue.Load load) {
        return renderStatusLines(s, load, StorageStatus.UNKNOWN);
    }

    private static List<String> renderStatusLines(StatusSnapshot s, AuditIngestQueue.Load load, StorageStatus storage) {
        List<String> lines = new ArrayList<>(14);
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        String name = (s.editionName() == null || s.editionName().isEmpty()) ? "HyperProtect" : s.editionName();
        String versionTag = (s.version() == null || s.version().isEmpty()) ? "" : "v" + s.version();
        MemoryConfig mem = MemoryConfig.active();

        lines.add(StatusDetails.heading(name, versionTag));

        lines.add(StatusDetails.versions(UpdateCheckService.releaseStatus(), s.initialDbVersion()));

        // 1. Database backend & health
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_DB) + Color.WHITE + formatDatabaseDisplay(s));
        PostgresSchema.InitializationResult pgInit = s.postgresInit();
        DatabaseCapabilities caps = resolveCapabilities(s);
        if (s.databaseType() == DatabaseType.POSTGRESQL && pgInit != null && pgInit.fellBackFromTimescale()) {
            if (pgInit.fallbackReason() == PostgresSchema.FallbackReason.EXISTING_NATIVE_PARTITIONS) {
                lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_FALLBACK_WARNING));
            }
            else if (pgInit.fallbackReason() == PostgresSchema.FallbackReason.TIMESCALEDB_UNAVAILABLE) {
                lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_FALLBACK_MISSING_TS_WARNING));
            }
        }
        boolean hasPgExtensionState = pgInit != null
                || (s.databaseCapabilities() != null && s.databaseCapabilities().isPostgreSQL());
        if (s.databaseType() == DatabaseType.POSTGRESQL_TIMESCALEDB
                && hasPgExtensionState
                && !resolvePgTrgmAvailable(s, caps)) {
            lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_TRGM_MISSING_HINT));
        }

        // 2. Write queue, watermark & spill
        if (!s.consumerRunning()) {
            lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_QUEUE) + Color.RED + Phrase.build(Phrase.STATUS_NOT_RUNNING));
        }
        else {
            String watermark = load == null ? formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf)
                    : formatWatermark(load.mainUsed(), load.capacity(), nf);
            StringBuilder queue = new StringBuilder(Color.GREY).append(formatStatusLabel(Phrase.STATUS_LABEL_QUEUE))
                    .append(Color.WHITE).append(Phrase.build(Phrase.STATUS_QUEUE_PENDING, nf.format(s.pendingQueueCount())))
                    .append("  ").append(Color.GREY).append(Phrase.build(Phrase.STATUS_QUEUE_WATERMARK, Color.WHITE + watermark));
            if (s.spilledQueueSize() > 0L) {
                queue.append("  ").append(Color.YELLOW).append(Phrase.build(Phrase.STATUS_QUEUE_SPILLED, nf.format(s.spilledQueueSize())));
            }
            if (s.droppedMachineCount() > 0L) {
                queue.append("  ").append(Color.RED).append(Phrase.build(Phrase.STATUS_QUEUE_DROPPED, nf.format(s.droppedMachineCount())));
            }
            lines.add(queue.toString());
            if (load != null) {
                if (load.retrying() > 0 || load.reserve() > 0) {
                    lines.add(Color.YELLOW + MemoryDiagnostics.queue(load, nf));
                }
                String note = MemoryDiagnostics.restartNote(load.capacity(), mem);
                if (!note.isEmpty()) lines.add(Color.YELLOW + note);
            }
        }

        // 3. Pools and JVM-visible resources
        String heapText = formatHeapBytes(s.usedHeapBytes()) + " / " + formatHeapBytes(s.maxHeapBytes()) + "G";
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_POOLS)
                + Color.GREY + Phrase.build(Phrase.STATUS_POOL_WRITE) + " " + formatPoolMetrics(s.writePool()) + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_POOL_READ) + " " + formatPoolMetrics(s.readPool()));
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_SYSTEM)
                + Color.WHITE + Phrase.build(Phrase.STATUS_CPU, nf.format(s.cpuCores()))
                + "    " + Color.GREY + Phrase.build(Phrase.STATUS_LABEL_HEAP) + " " + Color.WHITE + heapText);

        // 4. Memory budget profile
        String spillBudgetText = mem.diskSpillBytes() <= 0L
                ? Phrase.build(Phrase.STATUS_VALUE_OFF)
                : MemoryConfig.formatCompactSize(mem.diskSpillBytes());
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_MEMORY) + Color.WHITE + mem.profile().key() + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_QUEUE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.queueBytes()) + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_SPILL) + " " + Color.WHITE + spillBudgetText + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_CACHE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.cacheBytes()));
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_MEMORY_ROLLBACK) + Color.WHITE
                + MemoryDiagnostics.rollback(mem, s.maxHeapBytes(), s.usedHeapBytes()));

        // 5. Integrations: CraftEngine & WorldEdit
        String ceText = formatCraftEngineStatus(s);
        String weText = s.worldEditEnabled()
                ? Color.GREEN + "✓"
                : (s.worldEditInstalled()
                        ? Color.YELLOW + Phrase.build(Phrase.STATUS_HOOK_DISABLED)
                        : Color.GREY + Phrase.build(Phrase.STATUS_HOOK_NOT_INSTALLED));
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_HOOKS) + Color.WHITE + "CraftEngine " + ceText
                + "    " + Color.WHITE + "WE " + weText);

        lines.add(StatusDetails.storageSummary(storage) + "    " + StatusDetails.navigation(s.commandLabel(), true));
        return lines;
    }

    private static String formatStatusLabel(Phrase labelPhrase) {
        String label = Phrase.build(labelPhrase);
        boolean ascii = true;
        for (int i = 0; i < label.length(); i++) {
            if (label.charAt(i) >= 128) {
                ascii = false;
                break;
            }
        }
        if (ascii && label.length() < 7) {
            return label + " ".repeat(7 - label.length());
        }
        return label + "  ";
    }

    private static DatabaseCapabilities resolveCapabilities(StatusSnapshot s) {
        DatabaseCapabilities liveCaps = s.databaseCapabilities();
        PostgresSchema.InitializationResult pgInit = s.postgresInit();
        DatabaseCapabilities initCaps = pgInit != null ? pgInit.capabilities() : null;
        if (liveCaps != null) {
            if (liveCaps.serverVersion().isKnown() || initCaps == null || !initCaps.serverVersion().isKnown()) {
                return liveCaps;
            }
            return liveCaps.toBuilder().serverVersion(initCaps.serverVersion()).build();
        }
        if (initCaps != null) {
            return initCaps;
        }
        return DatabaseCapabilities.forFallback(s.databaseType());
    }

    private static boolean resolvePgTrgmAvailable(StatusSnapshot s, DatabaseCapabilities caps) {
        if (s.databaseCapabilities() != null && s.databaseCapabilities().isPostgreSQL()) {
            return s.databaseCapabilities().pgTrgmAvailable();
        }
        return s.postgresInit() != null ? s.postgresInit().trgmExtensionAvailable() : caps.pgTrgmAvailable();
    }

    private static String formatDatabaseDisplay(StatusSnapshot s) {
        String base;
        PostgresSchema.InitializationResult pgInit = s.postgresInit();
        DatabaseCapabilities caps = resolveCapabilities(s);
        if (s.databaseType() != null) {
            base = switch (s.databaseType()) {
                case POSTGRESQL_TIMESCALEDB -> {
                    String engineLabel = caps.isPostgreSQL() ? caps.engineDisplayName() : "PostgreSQL";
                    String tsVer = caps.timescaleVersion() != null ? " " + caps.timescaleVersion()
                            : (pgInit != null && !caps.timescaleAvailable() ? Color.YELLOW + " ✗" : "");
                    boolean hasPgExtensionState = pgInit != null
                            || (s.databaseCapabilities() != null && s.databaseCapabilities().isPostgreSQL());
                    String trgmTag = !hasPgExtensionState ? ""
                            : " " + Color.DARK_GREY + "[" + Color.GREY + "pg_trgm "
                                    + (resolvePgTrgmAvailable(s, caps) ? Color.GREEN + "✓" : Color.YELLOW + "✗")
                                    + Color.DARK_GREY + "]";
                    yield engineLabel + " + TimescaleDB" + tsVer + trgmTag;
                }
                case POSTGRESQL -> {
                    String engineLabel = caps.isPostgreSQL() ? caps.engineDisplayName() : "PostgreSQL";
                    String nativeTag = (pgInit != null && pgInit.fellBackFromTimescale() ? Color.YELLOW : Color.GREY)
                            + " (" + Phrase.build(Phrase.STATUS_DB_NATIVE_TAG) + ")";
                    boolean hasPgExtensionState = pgInit != null
                            || (s.databaseCapabilities() != null && s.databaseCapabilities().isPostgreSQL());
                    boolean trgmAvailable = resolvePgTrgmAvailable(s, caps);
                    String extTag;
                    if (!hasPgExtensionState) {
                        extTag = "";
                    }
                    else if (pgInit != null && pgInit.fellBackFromTimescale()) {
                        extTag = " " + Color.DARK_GREY + "[" + Color.GREY + "timescaledb " + Color.YELLOW + "✗"
                                + Color.DARK_GREY + " | " + Color.GREY + "pg_trgm "
                                + (trgmAvailable ? Color.GREEN + "✓" : Color.YELLOW + "✗")
                                + Color.DARK_GREY + "]";
                    }
                    else {
                        extTag = " " + Color.DARK_GREY + "[" + Color.GREY + "pg_trgm "
                                + (trgmAvailable ? Color.GREEN + "✓" : Color.GREY + "✗")
                                + Color.DARK_GREY + "]";
                    }
                    yield engineLabel + nativeTag + extTag;
                }
                case MYSQL -> caps.vendor().isMySqlFamily() ? caps.engineDisplayName() : "MySQL";
            };
        }
        else {
            base = s.databaseOpen()
                    ? Phrase.build(Phrase.STATUS_INITIALIZED)
                    : Phrase.build(Phrase.STATUS_NOT_INITIALIZED);
        }
        if (s.persistenceHalted()) {
            return base + "  " + Color.RED + Phrase.build(Phrase.STATUS_HEALTH_HALTED);
        }
        if (!s.databaseReachable()) {
            return base + "  " + Color.RED + Phrase.build(Phrase.STATUS_HEALTH_UNREACHABLE);
        }
        return base + "  " + Color.GREEN + Phrase.build(Phrase.STATUS_HEALTH_OK);
    }

    private static String formatWatermark(int inMemory, int maxCapacity, NumberFormat nf) {
        if (maxCapacity <= 0) {
            return nf.format(inMemory);
        }
        double pct = Math.min(100.0, (inMemory * 100.0) / maxCapacity);
        return nf.format(inMemory) + "/" + nf.format(maxCapacity) + " (" + String.format(Locale.ROOT, "%.1f%%", pct) + ")";
    }

    private static String formatPoolMetrics(PoolMetrics metrics) {
        if (metrics == null || !metrics.initialized()) {
            return Color.GREY + "-";
        }
        return Color.WHITE + metrics.active() + Color.DARK_GREY + "/" + Color.WHITE + metrics.max();
    }

    private static String formatCraftEngineStatus(StatusSnapshot s) {
        if (!s.craftEngineAvailable()) {
            return Color.GREY + Phrase.build(Phrase.STATUS_HOOK_NOT_INSTALLED);
        }
        if (s.ceItemCount() > 0 || s.ceBlockCount() > 0 || s.ceFurnitureCount() > 0) {
            return Color.GREEN + "✓" + Color.DARK_GREY + " (" + Color.WHITE + s.ceItemCount()
                    + Color.DARK_GREY + "/" + Color.WHITE + s.ceBlockCount()
                    + Color.DARK_GREY + "/" + Color.WHITE + s.ceFurnitureCount() + Color.DARK_GREY + ")";
        }
        if (s.ceTotalIds() > 0) {
            return Color.GREEN + "✓" + Color.DARK_GREY + " (" + Color.WHITE + s.ceTotalIds() + Color.DARK_GREY + ")";
        }
        return Color.GREEN + "✓";
    }

    private static PoolMetrics readPoolMetrics(HikariDataSource dataSource) {
        if (dataSource == null || dataSource.isClosed()) {
            return PoolMetrics.UNINITIALIZED;
        }
        try {
            HikariPoolMXBean mx = dataSource.getHikariPoolMXBean();
            int max = dataSource.getMaximumPoolSize();
            if (mx == null) {
                return new PoolMetrics(true, 0, 0, 0, max);
            }
            return new PoolMetrics(true, mx.getActiveConnections(), mx.getIdleConnections(), mx.getTotalConnections(), max);
        }
        catch (Throwable ignored) {
            return PoolMetrics.UNINITIALIZED;
        }
    }

    static String formatHeapBytes(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1_073_741_824.0);
    }
}
