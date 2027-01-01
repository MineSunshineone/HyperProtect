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
                String commandLabel, String editionName, String version, String initialDbVersion,
                DatabaseType databaseType, String tablePrefix, boolean databaseOpen, boolean persistenceHalted,
                boolean databaseReachable, boolean consumerRunning, long pendingQueueCount, int inMemoryQueueSize,
                int maxInMemoryCapacity, long spilledQueueSize, long droppedMachineCount, PoolMetrics writePool,
                PoolMetrics readPool, boolean craftEngineAvailable, int ceItemCount, int ceBlockCount,
                int ceFurnitureCount, int ceTotalIds, boolean worldEditInstalled, boolean worldEditEnabled,
                boolean farmControlEnabled, FarmControlConfig.Mode farmControlMode, int farmHotspotCount, long farmEventCount,
                long autoPurgeRows, int cpuCores, long usedHeapBytes, long maxHeapBytes,
                PostgresSchema.InitializationResult postgresInit) {
            this(commandLabel, editionName, version, initialDbVersion, databaseType, tablePrefix,
                    databaseOpen, persistenceHalted, databaseReachable, consumerRunning, pendingQueueCount,
                    inMemoryQueueSize, maxInMemoryCapacity, spilledQueueSize, droppedMachineCount, writePool, readPool,
                    craftEngineAvailable, ceItemCount, ceBlockCount, ceFurnitureCount, ceTotalIds,
                    worldEditInstalled, worldEditEnabled, farmControlEnabled, farmControlMode, farmHotspotCount,
                    farmEventCount, autoPurgeRows, cpuCores, usedHeapBytes, maxHeapBytes, postgresInit, null);
        }
    }

    protected static void runCommand(CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(CommandSender player, String label, boolean permission, String[] args) {
        String safeLabel = resolveSafeLabel(label);
        if (!permission) {
            sendPrefixed(player, Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        Boolean detailFlag = parseDetailPage(player, args);
        if (detailFlag == null) {
            return;
        }
        boolean detail = detailFlag.booleanValue();
        // L2 / H4: Throttle /hp status to prevent thread/query flooding.
        CommandThrottle.Claim claim = CommandThrottle.tryAcquireStatus(player, detail, STATUS_COOLDOWN_MILLIS);
        if (claim == null) {
            sendPrefixed(player, Phrase.build(Phrase.COMMAND_THROTTLED));
            return;
        }

        CoreProtect instance = resolveReadyInstance(player);
        if (instance == null) {
            claim.cancel();
            return;
        }

        StatusRequestContext ctx = captureRequestContext(player, instance, safeLabel, detail);
        OperationTiming.AsyncTimer timing = OperationTiming.handoff(player, detail ? "/hp status detail" : "/hp status");
        boolean submitted = CommandExecutorPool.submitStatus(player, () -> executeAsyncStatus(player, ctx, claim, timing));
        if (!submitted) {
            claim.cancel();
            timing.finish();
        }
    }

    private record StatusRequestContext(
            String safeLabel,
            boolean detail,
            PluginDescriptionFile description,
            boolean worldEditEnabled,
            boolean worldEditInstalled,
            boolean includesSenderCommand) {
    }

    private static String resolveSafeLabel(String label) {
        return (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
    }

    private static void sendPrefixed(CommandSender player, String message) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }

    private static Boolean parseDetailPage(CommandSender player, String[] args) {
        String page = (args != null && args.length > 1) ? args[1] : "1";
        boolean detail = isDetailPageArg(page);
        if (args != null && args.length > 2) {
            sendPrefixed(player, Phrase.build(Phrase.INVALID_PARAMETER, args[2]));
            return null;
        }
        if (!detail && !"1".equals(page)) {
            sendPrefixed(player, Phrase.build(Phrase.INVALID_PARAMETER, page));
            return null;
        }
        return Boolean.valueOf(detail);
    }

    private static boolean isDetailPageArg(String page) {
        return "detail".equalsIgnoreCase(page) || "details".equalsIgnoreCase(page) || "2".equals(page);
    }

    private static CoreProtect resolveReadyInstance(CommandSender player) {
        CoreProtect instance = CoreProtect.getInstance();
        if (instance == null) {
            sendPrefixed(player, Phrase.build(Phrase.CORE_NOT_READY));
            return null;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            return null;
        }
        if (instance.getServer() == null) {
            sendPrefixed(player, Phrase.build(Phrase.SERVER_NOT_READY));
            return null;
        }
        return instance;
    }

    private static StatusRequestContext captureRequestContext(
            CommandSender player,
            CoreProtect instance,
            String safeLabel,
            boolean detail) {
        boolean worldEditEnabled = ConfigHandler.worldeditEnabled;
        if (detail) {
            return new StatusRequestContext(safeLabel, true, null, worldEditEnabled, false, false);
        }
        PluginDescriptionFile description = instance.getDescription();
        boolean worldEditInstalled = instance.getServer().getPluginManager() != null
                && instance.getServer().getPluginManager().getPlugin("WorldEdit") != null;
        World world = player instanceof Player ? ((Player) player).getWorld() : null;
        boolean includesSenderCommand = world != null && Config.getConfig(world).PLAYER_COMMANDS;
        return new StatusRequestContext(safeLabel, false, description, worldEditEnabled, worldEditInstalled, includesSenderCommand);
    }

    private static void executeAsyncStatus(
            CommandSender player,
            StatusRequestContext ctx,
            CommandThrottle.Claim claim,
            OperationTiming.AsyncTimer timing) {
        try {
            if (!claim.isCurrent()) return;
            List<String> lines = ctx.detail() ? buildDetailLines(ctx.safeLabel()) : buildOverviewLines(ctx);
            if (!claim.isCurrent()) return;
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
    }

    private static StorageStatus captureCurrentStorage(DatabaseType type, boolean detailed) {
        CoreProtectRuntime runtime = CoreProtectRuntime.active();
        boolean canQueryStorage = runtime.hasOpenDatabase()
                && ConfigHandler.databaseReachable
                && !runtime.isDatabaseReopenRequired();
        return canQueryStorage ? runtime.commandState().storageStatus().forCommand(type, ConfigHandler.prefix, detailed) : StorageStatus.UNKNOWN;
    }

    private static List<String> buildDetailLines(String safeLabel) {
        // The storage page needs no hook inventory, player data or general status snapshot.
        DatabaseType type = ConfigHandler.databaseType;
        StorageStatus storage = captureCurrentStorage(type, true);
        return StatusDetails.storagePage(safeLabel, type, storage, MemoryDiagnostics.estimatedCoreBytes(Consumer.getIngestQueue()));
    }

    private static List<String> buildOverviewLines(StatusRequestContext ctx) {
        StorageStatus storage = captureCurrentStorage(ConfigHandler.databaseType, false);
        StatusSnapshot snapshot = captureLiveSnapshot(
                ctx.safeLabel(),
                ctx.description(),
                ctx.worldEditEnabled(),
                ctx.worldEditInstalled(),
                ctx.includesSenderCommand());
        BoundedDiskSpillQueue ingest = snapshot.consumerRunning() ? Consumer.getIngestQueue() : null;
        return renderStatusLines(snapshot, ingest == null ? null : ingest.loadSnapshot(), storage);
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
                    : (long) Consumer.getConsumerSize(Consumer.buffers().active == 1 ? 1 : 0) + currentConsumerSize;
            pendingCount = (long) inMemory + spilled + legacyPending;
            if (pendingCount >= 1L && includesSenderCommand) {
                pendingCount--;
            }
        }

        var pools = ConfigHandler.databaseSnapshot();
        PoolMetrics writePool = readPoolMetrics(pools.write());
        PoolMetrics readPool = readPoolMetrics(pools.read());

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
                pools.initialization(),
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
        appendDatabaseSection(lines, s);

        // 2. Write queue, watermark & spill
        appendQueueSection(lines, s, load, mem, nf);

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
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_HOOKS)
                + Color.WHITE + "CraftEngine " + formatCraftEngineStatus(s)
                + "    " + Color.WHITE + "WE " + formatWorldEditStatus(s));

        lines.add(StatusDetails.storageSummary(storage) + "    " + StatusDetails.navigation(s.commandLabel(), true));
        return lines;
    }

    private static void appendDatabaseSection(List<String> lines, StatusSnapshot s) {
        lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_DB) + Color.WHITE + formatDatabaseDisplay(s));
        PostgresSchema.InitializationResult pgInit = s.postgresInit();
        DatabaseCapabilities caps = resolveCapabilities(s);
        appendPostgresFallbackWarning(lines, s.databaseType(), pgInit);
        if (s.databaseType() == DatabaseType.POSTGRESQL_TIMESCALEDB
                && hasPostgresExtensionState(s)
                && !resolvePgTrgmAvailable(s, caps)) {
            lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_TRGM_MISSING_HINT));
        }
    }

    private static void appendPostgresFallbackWarning(
            List<String> lines,
            DatabaseType databaseType,
            PostgresSchema.InitializationResult pgInit) {
        if (databaseType != DatabaseType.POSTGRESQL || pgInit == null || !pgInit.fellBackFromTimescale()) {
            return;
        }
        if (pgInit.fallbackReason() == PostgresSchema.FallbackReason.EXISTING_NATIVE_PARTITIONS) {
            lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_FALLBACK_WARNING));
        }
        else if (pgInit.fallbackReason() == PostgresSchema.FallbackReason.TIMESCALEDB_UNAVAILABLE) {
            lines.add(Color.YELLOW + "⚠ " + Phrase.build(Phrase.STATUS_PG_FALLBACK_MISSING_TS_WARNING));
        }
    }

    private static boolean hasPostgresExtensionState(StatusSnapshot s) {
        return s.postgresInit() != null
                || (s.databaseCapabilities() != null && s.databaseCapabilities().isPostgreSQL());
    }

    private static void appendQueueSection(
            List<String> lines,
            StatusSnapshot s,
            AuditIngestQueue.Load load,
            MemoryConfig mem,
            NumberFormat nf) {
        if (!s.consumerRunning()) {
            lines.add(Color.GREY + formatStatusLabel(Phrase.STATUS_LABEL_QUEUE) + Color.RED + Phrase.build(Phrase.STATUS_NOT_RUNNING));
            return;
        }
        String watermark = load == null
                ? formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf)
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
        appendQueueLoadDiagnostics(lines, load, mem, nf);
    }

    private static void appendQueueLoadDiagnostics(
            List<String> lines,
            AuditIngestQueue.Load load,
            MemoryConfig mem,
            NumberFormat nf) {
        if (load == null) {
            return;
        }
        if (load.retrying() > 0 || load.reserve() > 0) {
            lines.add(Color.YELLOW + MemoryDiagnostics.queue(load, nf));
        }
        String note = MemoryDiagnostics.restartNote(load.capacity(), mem);
        if (!note.isEmpty()) {
            lines.add(Color.YELLOW + note);
        }
    }

    private static String formatWorldEditStatus(StatusSnapshot s) {
        if (s.worldEditEnabled()) {
            return Color.GREEN + "✓";
        }
        if (s.worldEditInstalled()) {
            return Color.YELLOW + Phrase.build(Phrase.STATUS_HOOK_DISABLED);
        }
        return Color.GREY + Phrase.build(Phrase.STATUS_HOOK_NOT_INSTALLED);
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
        return formatDatabaseBase(s) + "  " + formatDatabaseHealthSuffix(s);
    }

    private static String formatDatabaseHealthSuffix(StatusSnapshot s) {
        if (s.persistenceHalted()) {
            return Color.RED + Phrase.build(Phrase.STATUS_HEALTH_HALTED);
        }
        if (!s.databaseOpen() || !s.databaseReachable()) {
            return Color.RED + Phrase.build(Phrase.STATUS_HEALTH_UNREACHABLE);
        }
        return Color.GREEN + Phrase.build(Phrase.STATUS_HEALTH_OK);
    }

    private static String formatDatabaseBase(StatusSnapshot s) {
        DatabaseType type = s.databaseType();
        if (type == null) {
            return s.databaseOpen()
                    ? Phrase.build(Phrase.STATUS_INITIALIZED)
                    : Phrase.build(Phrase.STATUS_NOT_INITIALIZED);
        }
        DatabaseCapabilities caps = resolveCapabilities(s);
        return switch (type) {
            case POSTGRESQL_TIMESCALEDB -> formatTimescaleDatabaseBase(s, caps);
            case POSTGRESQL -> formatPlainPostgresDatabaseBase(s, caps);
            case MYSQL -> caps.vendor().isMySqlFamily() ? caps.engineDisplayName() : "MySQL";
        };
    }

    private static String formatTimescaleDatabaseBase(StatusSnapshot s, DatabaseCapabilities caps) {
        String engineLabel = caps.isPostgreSQL() ? caps.engineDisplayName() : "PostgreSQL";
        String tsVer = formatTimescaleVersionSuffix(s.postgresInit(), caps);
        String trgmTag = !hasPostgresExtensionState(s)
                ? ""
                : formatPgTrgmTag(resolvePgTrgmAvailable(s, caps), Color.YELLOW);
        return engineLabel + " + TimescaleDB" + tsVer + trgmTag;
    }

    private static String formatTimescaleVersionSuffix(
            PostgresSchema.InitializationResult pgInit,
            DatabaseCapabilities caps) {
        if (caps.timescaleVersion() != null) {
            return " " + caps.timescaleVersion();
        }
        if (pgInit != null && !caps.timescaleAvailable()) {
            return Color.YELLOW + " ✗";
        }
        return "";
    }

    private static String formatPlainPostgresDatabaseBase(StatusSnapshot s, DatabaseCapabilities caps) {
        PostgresSchema.InitializationResult pgInit = s.postgresInit();
        boolean fellBack = pgInit != null && pgInit.fellBackFromTimescale();
        String engineLabel = caps.isPostgreSQL() ? caps.engineDisplayName() : "PostgreSQL";
        String nativeTag = (fellBack ? Color.YELLOW : Color.GREY)
                + " (" + Phrase.build(Phrase.STATUS_DB_NATIVE_TAG) + ")";
        String extTag = formatPlainPostgresExtTag(s, caps, fellBack);
        return engineLabel + nativeTag + extTag;
    }

    private static String formatPlainPostgresExtTag(
            StatusSnapshot s,
            DatabaseCapabilities caps,
            boolean fellBackFromTimescale) {
        if (!hasPostgresExtensionState(s)) {
            return "";
        }
        boolean trgmAvailable = resolvePgTrgmAvailable(s, caps);
        if (fellBackFromTimescale) {
            return " " + Color.DARK_GREY + "[" + Color.GREY + "timescaledb " + Color.YELLOW + "✗"
                    + Color.DARK_GREY + " | " + Color.GREY + "pg_trgm "
                    + (trgmAvailable ? Color.GREEN + "✓" : Color.YELLOW + "✗")
                    + Color.DARK_GREY + "]";
        }
        return formatPgTrgmTag(trgmAvailable, Color.GREY);
    }

    private static String formatPgTrgmTag(boolean trgmAvailable, String missingColor) {
        return " " + Color.DARK_GREY + "[" + Color.GREY + "pg_trgm "
                + (trgmAvailable ? Color.GREEN + "✓" : missingColor + "✗")
                + Color.DARK_GREY + "]";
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
