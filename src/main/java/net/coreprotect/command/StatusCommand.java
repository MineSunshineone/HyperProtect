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
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineProvider;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.BuildMetadata;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;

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
            long maxHeapBytes) {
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
        if (args != null && args.length > 1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, args[1]));
            return;
        }
        // L2 / H4: Throttle /hp status to prevent thread/query flooding.
        CommandThrottle.Claim claim = CommandThrottle.tryAcquire(player, STATUS_COOLDOWN_MILLIS);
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
        PluginDescriptionFile description = instance.getDescription();
        boolean worldEditEnabled = ConfigHandler.worldeditEnabled;
        boolean worldEditInstalled = instance.getServer().getPluginManager() != null
                && instance.getServer().getPluginManager().getPlugin("WorldEdit") != null;
        World world = player instanceof Player ? ((Player) player).getWorld() : null;
        boolean includesSenderCommand = world != null && Config.getConfig(world).PLAYER_COMMANDS;
        boolean submitted = CommandExecutorPool.submitStatus(player, () -> {
            try {
                StatusSnapshot snapshot = captureLiveSnapshot(safeLabel, description, worldEditEnabled, worldEditInstalled, includesSenderCommand);
                for (String line : renderStatusLines(snapshot, LocalizedNames.isChineseMode())) {
                    Chat.sendComponent(player, line);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                claim.close();
            }
        });
        if (!submitted) {
            claim.cancel();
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
                runtime.maxMemory());
    }

    static List<String> renderStatusLines(StatusSnapshot s, boolean chinese) {
        List<String> lines = new ArrayList<>(8);
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        String label = (s.commandLabel() == null || s.commandLabel().isEmpty()) ? "hp" : s.commandLabel();
        String name = (s.editionName() == null || s.editionName().isEmpty()) ? "HyperProtect" : s.editionName();
        String versionTag = (s.version() == null || s.version().isEmpty()) ? "" : " " + Color.WHITE + "v" + s.version();
        MemoryConfig mem = MemoryConfig.active();

        if (chinese) {
            lines.add(Color.DARK_GREY + "§m━━━━━━§r " + Color.DARK_AQUA + "§l" + name + "§r" + versionTag + " " + Color.DARK_GREY + "§m━━━━━━§r");

            // 1. Database backend & health
            lines.add(Color.AQUA + "存储  " + Color.WHITE + formatDatabaseDisplay(s, true)
                    + Color.GREY + "  自动清理行数 " + nf.format(s.autoPurgeRows()));

            // 2. Write queue, watermark & spill
            if (!s.consumerRunning()) {
                lines.add(Color.AQUA + "队列  " + Color.RED + "未运行");
            }
            else {
                String watermark = formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf);
                String spillText;
                if (s.spilledQueueSize() > 0L || s.droppedMachineCount() > 0L) {
                    StringBuilder sb = new StringBuilder();
                    if (s.spilledQueueSize() > 0L) {
                        sb.append(Color.RED).append("溢写 ").append(nf.format(s.spilledQueueSize()));
                    }
                    if (s.droppedMachineCount() > 0L) {
                        if (sb.length() > 0) {
                            sb.append(Color.DARK_GREY).append(" / ");
                        }
                        sb.append(Color.RED).append("丢弃 ").append(nf.format(s.droppedMachineCount()));
                    }
                    spillText = sb.toString();
                }
                else {
                    spillText = Color.GREEN + "无溢写";
                }
                lines.add(Color.AQUA + "队列  " + Color.WHITE + nf.format(s.pendingQueueCount()) + " 待刷  "
                        + Color.GREY + "水位 " + Color.WHITE + watermark + "  " + spillText);
            }

            // 3. Pools & JVM heap
            String heapText = formatHeapBytes(s.usedHeapBytes()) + " / " + formatHeapBytes(s.maxHeapBytes()) + "G";
            lines.add(Color.AQUA + "连接  "
                    + Color.GREY + "写 " + formatPoolMetrics(s.writePool(), true) + "  "
                    + Color.GREY + "读 " + formatPoolMetrics(s.readPool(), true)
                    + Color.DARK_GREY + "  |  " + Color.GREY + "堆 " + Color.WHITE + heapText);

            // 4. Memory budget profile
            String spillBudgetText = mem.diskSpillBytes() <= 0L ? "关" : MemoryConfig.formatCompactSize(mem.diskSpillBytes());
            lines.add(Color.AQUA + "内存  " + Color.WHITE + mem.profile().key() + "  "
                    + Color.GREY + "队列 " + Color.WHITE + MemoryConfig.formatCompactSize(mem.queueBytes()) + "  "
                    + Color.GREY + "溢写 " + Color.WHITE + spillBudgetText + "  "
                    + Color.GREY + "缓存 " + Color.WHITE + MemoryConfig.formatCompactSize(mem.cacheBytes()));

            // 5. Integrations: CraftEngine & WorldEdit
            String ceText = formatCraftEngineStatus(s, true);
            String weText = s.worldEditEnabled()
                    ? Color.GREEN + "✓"
                    : (s.worldEditInstalled() ? Color.YELLOW + "未启用" : Color.GREY + "未装");
            lines.add(Color.AQUA + "联动  " + Color.WHITE + "CraftEngine " + ceText
                    + Color.DARK_GREY + "  |  " + Color.WHITE + "WE " + weText);

            lines.add(Color.DARK_GREY + "§m━━━━━━━━━━━━━━━━━━━━━━━━━━━━━§r");
            return lines;
        }

        // Clean English ops panel
        lines.add(Color.DARK_GREY + "§m━━━━━━§r " + Color.DARK_AQUA + "§l" + name + "§r" + versionTag + " " + Color.DARK_GREY + "§m━━━━━━§r");
        lines.add(Color.AQUA + "DB     " + Color.WHITE + formatDatabaseDisplay(s, false)
                + Color.GREY + "  Cleanup rows " + nf.format(s.autoPurgeRows()));

        if (!s.consumerRunning()) {
            lines.add(Color.AQUA + "Queue  " + Color.RED + "Stopped");
        }
        else {
            String watermark = formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf);
            String spillText = (s.spilledQueueSize() > 0L)
                    ? Color.RED + "Spill " + nf.format(s.spilledQueueSize())
                    : Color.GREEN + "OK";
            lines.add(Color.AQUA + "Queue  " + Color.WHITE + nf.format(s.pendingQueueCount()) + " pending  "
                    + Color.WHITE + watermark + "  " + spillText);
        }

        String heapText = formatHeapBytes(s.usedHeapBytes()) + " / " + formatHeapBytes(s.maxHeapBytes()) + "G";
        lines.add(Color.AQUA + "Pools  "
                + Color.GREY + "W " + formatPoolMetrics(s.writePool(), false) + "  "
                + Color.GREY + "R " + formatPoolMetrics(s.readPool(), false)
                + Color.DARK_GREY + "  |  " + Color.GREY + "Heap " + Color.WHITE + heapText);

        String spillBudgetText = mem.diskSpillBytes() <= 0L ? "off" : MemoryConfig.formatCompactSize(mem.diskSpillBytes());
        lines.add(Color.AQUA + "Memory " + Color.WHITE + mem.profile().key() + "  "
                + Color.GREY + "Q " + Color.WHITE + MemoryConfig.formatCompactSize(mem.queueBytes()) + "  "
                + Color.GREY + "S " + Color.WHITE + spillBudgetText + "  "
                + Color.GREY + "C " + Color.WHITE + MemoryConfig.formatCompactSize(mem.cacheBytes()));

        String ceText = formatCraftEngineStatus(s, false);
        String weText = s.worldEditEnabled()
                ? Color.GREEN + "✓"
                : (s.worldEditInstalled() ? Color.YELLOW + "off" : Color.GREY + "-");
        lines.add(Color.AQUA + "Hooks  " + Color.WHITE + "CraftEngine " + ceText
                + Color.DARK_GREY + "  |  " + Color.WHITE + "WE " + weText);

        lines.add(Color.DARK_GREY + "§m━━━━━━━━━━━━━━━━━━━━━━━━━━━━━§r");
        return lines;
    }

    private static String formatDatabaseDisplay(StatusSnapshot s, boolean chinese) {
        String base;
        if (s.databaseType() != null) {
            base = switch (s.databaseType()) {
                case POSTGRESQL_TIMESCALEDB -> "PostgreSQL 17 + TimescaleDB";
                case POSTGRESQL -> "PostgreSQL 17";
                case MYSQL -> "MySQL";
            };
        }
        else {
            base = s.databaseOpen()
                    ? (chinese ? "已初始化" : "Initialized")
                    : (chinese ? "未初始化" : "Not initialized");
        }
        if (s.persistenceHalted()) {
            return base + "  " + Color.RED + (chinese ? "写入暂停" : "Halted");
        }
        if (!s.databaseReachable()) {
            return base + "  " + Color.RED + (chinese ? "连接异常" : "Unreachable");
        }
        return base + "  " + Color.GREEN + (chinese ? "正常" : "OK");
    }

    private static String formatWatermark(int inMemory, int maxCapacity, NumberFormat nf) {
        if (maxCapacity <= 0) {
            return nf.format(inMemory);
        }
        double pct = Math.min(100.0, (inMemory * 100.0) / maxCapacity);
        return nf.format(inMemory) + "/" + nf.format(maxCapacity) + " (" + String.format(Locale.ROOT, "%.1f%%", pct) + ")";
    }

    private static String formatPoolMetrics(PoolMetrics metrics, boolean chinese) {
        if (metrics == null || !metrics.initialized()) {
            return Color.GREY + "-";
        }
        return Color.WHITE + metrics.active() + Color.DARK_GREY + "/" + Color.WHITE + metrics.max();
    }

    private static String formatCraftEngineStatus(StatusSnapshot s, boolean chinese) {
        if (!s.craftEngineAvailable()) {
            return Color.GREY + (chinese ? "未装" : "-");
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
