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
import net.coreprotect.command.ui.UiAction;
import net.coreprotect.command.ui.UiBodyLine;
import net.coreprotect.command.ui.UiButton;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiDeliveryMode;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.command.ui.UiNavigation;
import net.coreprotect.command.ui.UiScreen;
import net.coreprotect.command.ui.UiTokenStore;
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
import net.coreprotect.language.Phrase;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.patch.Patch;
import net.coreprotect.services.BuildMetadata;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.SystemUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.VersionUtils;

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

    public static void openFromUi(Player player, String label) {
        if (player == null) {
            return;
        }
        if (!player.hasPermission("coreprotect.status")) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            if (PaperAdapter.ADAPTER != null) {
                PaperAdapter.ADAPTER.closeUi(player);
            }
            return;
        }
        try (UiContext.Scope ignored = UiContext.push(UiFlag.FORCE_UI)) {
            runCommand(player, label, true, new String[] { "status" });
        }
    }

    protected static void runCommand(CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(CommandSender player, String label, boolean permission, String[] args) {
        if (UiContext.current() == UiFlag.DEFAULT && args != null) {
            CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
            if (flagResult.flag != UiFlag.DEFAULT) {
                try (UiContext.Scope ignored = UiContext.push(flagResult.flag)) {
                    runCommand(player, label, permission, flagResult.args);
                }
                return;
            }
            args = flagResult.args;
        }

        String safeLabel = resolveLabel(label, player);
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            closeUiOnForcedUi(player);
            return;
        }
        if (args != null && args.length > 1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, args[1]));
            closeUiOnForcedUi(player);
            return;
        }
        // L2 / H4: Throttle /hp status to prevent thread/query flooding.
        CommandThrottle.Claim claim = CommandThrottle.tryAcquire(player, STATUS_COOLDOWN_MILLIS);
        if (claim == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            closeUiOnForcedUi(player);
            return;
        }

        CoreProtect instance = CoreProtect.getInstance();
        if (instance == null) {
            claim.cancel();
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.CORE_NOT_READY));
            closeUiOnForcedUi(player);
            return;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            claim.cancel();
            closeUiOnForcedUi(player);
            return;
        }
        if (instance.getServer() == null) {
            claim.cancel();
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.SERVER_NOT_READY));
            closeUiOnForcedUi(player);
            return;
        }
        PluginDescriptionFile description = instance.getDescription();
        boolean worldEditEnabled = ConfigHandler.worldeditEnabled;
        boolean worldEditInstalled = instance.getServer().getPluginManager() != null
                && instance.getServer().getPluginManager().getPlugin("WorldEdit") != null;
        World world = player instanceof Player ? ((Player) player).getWorld() : null;
        boolean includesSenderCommand = world != null && Config.getConfig(world).PLAYER_COMMANDS;

        UiFlag capturedFlag = UiContext.current();
        boolean dialogMode = player instanceof Player && UiDeliveryMode.resolve(player, capturedFlag, false) == UiDeliveryMode.DIALOG;
        long requestSeq = dialogMode ? UiTokenStore.nextRequestSeq((Player) player) : 0L;

        boolean submitted = CommandExecutorPool.submitStatus(player, () -> {
            try (UiContext.Scope ignored = UiContext.push(capturedFlag)) {
                StatusSnapshot snapshot = captureLiveSnapshot(safeLabel, description, worldEditEnabled, worldEditInstalled, includesSenderCommand);
                List<String> lines = renderStatusLines(snapshot);
                if (dialogMode) {
                    String titleName = (snapshot.editionName() == null || snapshot.editionName().isEmpty()) ? "HyperProtect" : snapshot.editionName();
                    String titleVersion = (snapshot.version() == null || snapshot.version().isEmpty()) ? "" : " v" + snapshot.version();
                    List<UiBodyLine> body = buildStatusDialogBody(snapshot);
                    dispatchStatusDialog(
                            (Player) player,
                            titleName + titleVersion,
                            body,
                            safeLabel,
                            capturedFlag,
                            requestSeq,
                            () -> {
                                for (String line : lines) {
                                    Chat.sendComponent(player, line);
                                }
                            });
                }
                else {
                    for (String line : lines) {
                        Chat.sendComponent(player, line);
                    }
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

    private static List<UiBodyLine> buildStatusDialogBody(StatusSnapshot s) {
        List<UiBodyLine> body = new ArrayList<>();
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        MemoryConfig mem = MemoryConfig.active();

        body.add(UiBodyLine.row(Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_DB), Color.WHITE + formatDatabaseDisplay(s)));

        if (!s.consumerRunning()) {
            body.add(UiBodyLine.row(Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_QUEUE), Color.RED + Phrase.build(Phrase.STATUS_NOT_RUNNING)));
        }
        else {
            String watermark = formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf);
            String spillText = (s.spilledQueueSize() > 0L || s.droppedMachineCount() > 0L)
                    ? Color.RED + Phrase.build(Phrase.STATUS_QUEUE_SPILLED, nf.format(s.spilledQueueSize()))
                    : Color.GREEN + Phrase.build(Phrase.STATUS_QUEUE_NO_SPILL);
            body.add(UiBodyLine.row(
                    Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_QUEUE),
                    Color.WHITE + Phrase.build(Phrase.STATUS_QUEUE_PENDING, nf.format(s.pendingQueueCount()))
                            + "  " + Color.GREY + Phrase.build(Phrase.STATUS_QUEUE_WATERMARK, Color.WHITE + watermark)
                            + "  " + spillText));
        }

        String heapText = formatHeapBytes(s.usedHeapBytes()) + " / " + formatHeapBytes(s.maxHeapBytes()) + "G";
        body.add(UiBodyLine.row(
                Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_POOLS),
                Color.GREY + Phrase.build(Phrase.STATUS_POOL_WRITE) + " " + formatPoolMetrics(s.writePool()) + "  "
                        + Color.GREY + Phrase.build(Phrase.STATUS_POOL_READ) + " " + formatPoolMetrics(s.readPool())
                        + Color.DARK_GREY + " | " + Color.GREY + Phrase.build(Phrase.STATUS_LABEL_HEAP) + " " + Color.WHITE + heapText));

        String spillBudgetText = mem.diskSpillBytes() <= 0L
                ? Phrase.build(Phrase.STATUS_VALUE_OFF)
                : MemoryConfig.formatCompactSize(mem.diskSpillBytes());
        body.add(UiBodyLine.row(
                Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_MEMORY),
                Color.WHITE + mem.profile().key() + "  "
                        + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_QUEUE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.queueBytes()) + "  "
                        + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_SPILL) + " " + Color.WHITE + spillBudgetText + "  "
                        + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_CACHE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.cacheBytes())));

        String ceText = formatCraftEngineStatus(s);
        String weText = s.worldEditEnabled()
                ? Color.GREEN + "✓"
                : (s.worldEditInstalled()
                        ? Color.YELLOW + Phrase.build(Phrase.STATUS_HOOK_DISABLED)
                        : Color.GREY + Phrase.build(Phrase.STATUS_HOOK_NOT_INSTALLED));
        body.add(UiBodyLine.row(
                Color.AQUA + Phrase.build(Phrase.STATUS_LABEL_HOOKS),
                Color.WHITE + "CraftEngine " + ceText + Color.DARK_GREY + " | " + Color.WHITE + "WE " + weText));
        return body;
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

    static List<String> renderStatusLines(StatusSnapshot s) {
        List<String> lines = new ArrayList<>(8);
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        String name = (s.editionName() == null || s.editionName().isEmpty()) ? "HyperProtect" : s.editionName();
        String versionTag = (s.version() == null || s.version().isEmpty()) ? "" : " " + Color.WHITE + "v" + s.version();
        MemoryConfig mem = MemoryConfig.active();

        lines.add(Color.DARK_GREY + "§m━━━━━━§r " + Color.DARK_AQUA + "§l" + name + "§r" + versionTag + " " + Color.DARK_GREY + "§m━━━━━━§r");

        // 1. Database backend & health
        lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_DB) + Color.WHITE + formatDatabaseDisplay(s));

        // 2. Write queue, watermark & spill
        if (!s.consumerRunning()) {
            lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_QUEUE) + Color.RED + Phrase.build(Phrase.STATUS_NOT_RUNNING));
        }
        else {
            String watermark = formatWatermark(s.inMemoryQueueSize(), s.maxInMemoryCapacity(), nf);
            String spillText;
            if (s.spilledQueueSize() > 0L || s.droppedMachineCount() > 0L) {
                StringBuilder sb = new StringBuilder();
                if (s.spilledQueueSize() > 0L) {
                    sb.append(Color.RED).append(Phrase.build(Phrase.STATUS_QUEUE_SPILLED, nf.format(s.spilledQueueSize())));
                }
                if (s.droppedMachineCount() > 0L) {
                    if (sb.length() > 0) {
                        sb.append(Color.DARK_GREY).append(" / ");
                    }
                    sb.append(Color.RED).append(Phrase.build(Phrase.STATUS_QUEUE_DROPPED, nf.format(s.droppedMachineCount())));
                }
                spillText = sb.toString();
            }
            else {
                spillText = Color.GREEN + Phrase.build(Phrase.STATUS_QUEUE_NO_SPILL);
            }
            lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_QUEUE)
                    + Color.WHITE + Phrase.build(Phrase.STATUS_QUEUE_PENDING, nf.format(s.pendingQueueCount())) + "  "
                    + Color.GREY + Phrase.build(Phrase.STATUS_QUEUE_WATERMARK, Color.WHITE + watermark) + "  " + spillText);
        }

        // 3. Pools & JVM heap
        String heapText = formatHeapBytes(s.usedHeapBytes()) + " / " + formatHeapBytes(s.maxHeapBytes()) + "G";
        lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_POOLS)
                + Color.GREY + Phrase.build(Phrase.STATUS_POOL_WRITE) + " " + formatPoolMetrics(s.writePool()) + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_POOL_READ) + " " + formatPoolMetrics(s.readPool())
                + Color.DARK_GREY + "  |  " + Color.GREY + Phrase.build(Phrase.STATUS_LABEL_HEAP) + " " + Color.WHITE + heapText);

        // 4. Memory budget profile
        String spillBudgetText = mem.diskSpillBytes() <= 0L
                ? Phrase.build(Phrase.STATUS_VALUE_OFF)
                : MemoryConfig.formatCompactSize(mem.diskSpillBytes());
        lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_MEMORY) + Color.WHITE + mem.profile().key() + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_QUEUE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.queueBytes()) + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_SPILL) + " " + Color.WHITE + spillBudgetText + "  "
                + Color.GREY + Phrase.build(Phrase.STATUS_MEMORY_CACHE) + " " + Color.WHITE + MemoryConfig.formatCompactSize(mem.cacheBytes()));

        // 5. Integrations: CraftEngine & WorldEdit
        String ceText = formatCraftEngineStatus(s);
        String weText = s.worldEditEnabled()
                ? Color.GREEN + "✓"
                : (s.worldEditInstalled()
                        ? Color.YELLOW + Phrase.build(Phrase.STATUS_HOOK_DISABLED)
                        : Color.GREY + Phrase.build(Phrase.STATUS_HOOK_NOT_INSTALLED));
        lines.add(Color.AQUA + formatStatusLabel(Phrase.STATUS_LABEL_HOOKS) + Color.WHITE + "CraftEngine " + ceText
                + Color.DARK_GREY + "  |  " + Color.WHITE + "WE " + weText);

        lines.add(Color.DARK_GREY + "§m━━━━━━━━━━━━━━━━━━━━━━━━━━━━━§r");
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

    private static String formatDatabaseDisplay(StatusSnapshot s) {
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

    private static void dispatchStatusDialog(
            Player player,
            String title,
            List<UiBodyLine> body,
            String label,
            UiFlag capturedFlag,
            long requestSeq,
            Runnable chatFallback) {
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            chatFallback.run();
            return;
        }
        Util.SenderConnection connection = Util.captureSenderConnection(player);
        Scheduler.executeEntityTask(plugin, player, () -> {
            if (!connection.isConnected()) {
                return;
            }
            if (CoreProtectRuntime.hasBoundActiveRuntime() && !CoreProtectRuntime.active().isReadyForCommand()) {
                return;
            }
            if (requestSeq > 0L && !UiTokenStore.isLatestRequest(player, requestSeq)) {
                return;
            }
            try (UiContext.Scope ignored = UiContext.push(capturedFlag)) {
                if (!showStatusScreen(player, title, body, label)) {
                    chatFallback.run();
                }
            }
        }, chatFallback);
    }

    private static boolean showStatusScreen(Player player, String title, List<UiBodyLine> body, String label) {
        if (player == null || PaperAdapter.ADAPTER == null || !PaperAdapter.ADAPTER.supportsCommandUi(player)) {
            return false;
        }
        String safeLabel = resolveLabel(label, player);
        UiScreen.Builder screen = UiScreen.builder(title)
                .body(body)
                .columns(2)
                .closeOnAction(false);

        screen.addButton(UiButton.of(Phrase.build(Phrase.UI_ACTION_REFRESH), UiAction.callback((p, r) -> openFromUi(p, safeLabel))));
        if (player.hasPermission("coreprotect.reload")) {
            screen.addButton(UiButton.of(Phrase.build(Phrase.UI_ACTION_RELOAD_CONFIG), UiAction.callback((p, r) -> ReloadCommand.openConfirmation(p, safeLabel))));
        }
        screen.addButton(UiButton.of(Phrase.build(Phrase.UI_ACTION_MENU), UiAction.callback((p, r) -> {
            if (!UiNavigation.openMenu(p, safeLabel)) {
                PaperAdapter.ADAPTER.closeUi(p);
            }
        })));
        screen.exitButton(UiButton.of(Phrase.build(Phrase.UI_ACTION_CLOSE), null, UiButton.DEFAULT_EXIT_WIDTH, null));

        return PaperAdapter.ADAPTER.showUiScreen(player, screen.build());
    }

    private static void closeUiOnForcedUi(CommandSender sender) {
        if (UiContext.current() == UiFlag.FORCE_UI && sender instanceof Player && PaperAdapter.ADAPTER != null) {
            PaperAdapter.ADAPTER.closeUi((Player) sender);
        }
    }

    private static String resolveLabel(String label, CommandSender sender) {
        if (label != null && !label.trim().isEmpty()) {
            return label.trim();
        }
        if (sender instanceof Player) {
            if (sender.hasPermission("coreprotect.co")) {
                return "hp";
            }
            if (sender.hasPermission("coreprotect.core")) {
                return "core";
            }
            if (sender.hasPermission("coreprotect.coreprotect")) {
                return "coreprotect";
            }
        }
        return "hp";
    }

    static String formatHeapBytes(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1_073_741_824.0);
    }
}
