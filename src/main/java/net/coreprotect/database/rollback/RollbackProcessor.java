package net.coreprotect.database.rollback;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Powerable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.rollback.RollbackBlockHandler.BlockReplayResult;
import net.coreprotect.database.rollback.RollbackUtil.ContainerReplayResult;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineFurnitureData;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineFurnitureRollback;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.PendingBlockChange;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.model.rollback.RollbackUpdateTargets;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.Teleport;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.entity.EntityUtil;
import net.coreprotect.utility.entity.HangingUtil;

public class RollbackProcessor extends Queue {

    private static void normalizeRollbackBlockData(BlockData blockData) {
        if (blockData instanceof Powerable && blockData.getMaterial() == Material.NOTE_BLOCK) {
            ((Powerable) blockData).setPowered(false);
        }
    }

    private static boolean isEntityPlacementMaterial(Material material) {
        return BukkitAdapter.ADAPTER.isItemFrame(material) || material == Material.PAINTING
                || material == Material.ARMOR_STAND || material == Material.END_CRYSTAL;
    }

    /**
     * Process data for a specific chunk
     * 
     * @param finalChunkX
     *            The chunk X coordinate
     * @param finalChunkZ
     *            The chunk Z coordinate
     * @param chunkKey
     *            The chunk lookup key
     * @param blockList
     *            The list of block data to process
     * @param itemList
     *            The list of item data to process
     * @param rollbackType
     *            The rollback type (0=rollback, 1=restore)
     * @param preview
     *            Whether this is a preview (0=no, 1=yes-non-destructive, 2=yes-destructive)
     * @param finalUserString
     *            The username performing the rollback
     * @param finalUser
     *            The user performing the rollback
     * @param bukkitRollbackWorld
     *            The world to process
     * @param blockDataCache
     *            The rollback-scoped BlockData parse cache
     * @param inventoryContext
     *            If not null, player inventory changes are scheduled on each player's entity scheduler as mutations of this rollback context (Folia)
     * @param counters
     *            Counts world changes applied by this chunk
     * @return True if successful, false if there was an error
     */
    public static boolean processChunk(int finalChunkX, int finalChunkZ, long chunkKey, ArrayList<Object[]> blockList, ArrayList<Object[]> itemList, int rollbackType, int preview, String finalUserString, Player finalUser, World bukkitRollbackWorld, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context inventoryContext, RollbackCounters counters) {
        return processChunk(finalChunkX, finalChunkZ, chunkKey, blockList, itemList, rollbackType, preview, finalUserString, finalUser, bukkitRollbackWorld, inventoryRollback, blockDataCache, inventoryContext, counters, null, null);
    }

    static boolean processChunk(int finalChunkX, int finalChunkZ, long chunkKey, ArrayList<Object[]> blockList, ArrayList<Object[]> itemList, int rollbackType, int preview, String finalUserString, Player finalUser, World bukkitRollbackWorld, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context inventoryContext, RollbackCounters counters, RollbackRowSnapshot.Builder snapshotBuilder, RollbackDiagnostics diagnostics) {
        return processChunkSlice(finalChunkX, finalChunkZ, chunkKey, blockList, itemList, rollbackType, preview, finalUserString, finalUser, bukkitRollbackWorld, inventoryRollback, blockDataCache, inventoryContext, counters, snapshotBuilder, diagnostics, Long.MAX_VALUE) == ChunkSliceResult.COMPLETED;
    }

    enum ChunkSliceResult {
        COMPLETED,
        YIELDED,
        FAILED
    }

    /**
     * Processes a chunk with optional intra-chunk time-slicing ({@code deadlineNanos}) so mega-chunks
     * with thousands of edits yield cleanly at the 6ms budget floor without stalling a single tick.
     */
    static ChunkSliceResult processChunkSlice(int finalChunkX, int finalChunkZ, long chunkKey, List<Object[]> blockList, List<Object[]> itemList, int rollbackType, int preview, String finalUserString, Player finalUser, World bukkitRollbackWorld, boolean inventoryRollback, RollbackBlockDataCache blockDataCache, EntitySpawnRollbackHandler.Context inventoryContext, RollbackCounters counters, RollbackRowSnapshot.Builder snapshotBuilder, RollbackDiagnostics diagnostics, long deadlineNanos) {
        ChunkSliceContext ctx = new ChunkSliceContext(finalChunkX, finalChunkZ, rollbackType, preview, finalUserString,
                finalUser, bukkitRollbackWorld, inventoryRollback, Config.getGlobal().ROLLBACK_ITEMS, blockDataCache,
                inventoryContext, counters, snapshotBuilder, diagnostics, deadlineNanos);
        try {
            if (preview > 0 && finalUser == null) {
                clearNullableRows(blockList);
                clearNullableRows(itemList);
                return ChunkSliceResult.COMPLETED;
            }

            List<Object[]> data = blockList != null ? blockList : new ArrayList<>();
            List<Object[]> itemData = itemList != null ? itemList : new ArrayList<>();
            loadChunk(bukkitRollbackWorld, finalChunkX, finalChunkZ, inventoryRollback);

            if (processSignRowsIfPresent(ctx, data)) {
                return ChunkSliceResult.YIELDED;
            }

            boolean yielded = processBlockRowsSlice(ctx, data);
            RollbackBlockHandler.applyBlockChanges(ctx.chunkChanges, preview, finalUser, ctx.chunkChanges::confirmPendingWrite);
            ctx.chunkChanges.publishAppliedRows(finalUserString, rollbackType, counters, snapshotBuilder);
            if (yielded) {
                return ChunkSliceResult.YIELDED;
            }
            if (preview > 0) {
                return ChunkSliceResult.COMPLETED;
            }

            processChunkItemRows(ctx, itemData);
            if (!inventoryRollback) {
                teleportPlayersInChunkSafely(bukkitRollbackWorld, finalChunkX, finalChunkZ);
            }
            return ChunkSliceResult.COMPLETED;
        }
        catch (Exception e) {
            handleChunkSliceFailure(ctx, e);
            return ChunkSliceResult.FAILED;
        }
    }

    private static final class ChunkSliceContext {
        private final int chunkX;
        private final int chunkZ;
        private final int rollbackType;
        private final int preview;
        private final String actor;
        private final Player previewUser;
        private final World world;
        private final boolean inventoryRollback;
        private final boolean clearInventories;
        private final RollbackBlockDataCache blockDataCache;
        private final EntitySpawnRollbackHandler.Context inventoryContext;
        private final RollbackCounters counters;
        private final RollbackRowSnapshot.Builder snapshotBuilder;
        private final RollbackDiagnostics diagnostics;
        private final long deadlineNanos;
        private final ChunkBlockChanges chunkChanges = new ChunkBlockChanges();

        private ChunkSliceContext(
                int chunkX,
                int chunkZ,
                int rollbackType,
                int preview,
                String actor,
                Player previewUser,
                World world,
                boolean inventoryRollback,
                boolean clearInventories,
                RollbackBlockDataCache blockDataCache,
                EntitySpawnRollbackHandler.Context inventoryContext,
                RollbackCounters counters,
                RollbackRowSnapshot.Builder snapshotBuilder,
                RollbackDiagnostics diagnostics,
                long deadlineNanos
        ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.rollbackType = rollbackType;
            this.preview = preview;
            this.actor = actor;
            this.previewUser = previewUser;
            this.world = world;
            this.inventoryRollback = inventoryRollback;
            this.clearInventories = clearInventories;
            this.blockDataCache = blockDataCache;
            this.inventoryContext = inventoryContext;
            this.counters = counters;
            this.snapshotBuilder = snapshotBuilder;
            this.diagnostics = diagnostics;
            this.deadlineNanos = deadlineNanos;
        }
    }

    private static final class DecodedBlockRow {
        private final Object[] row;
        private final int rowX;
        private final int rowY;
        private final int rowZ;
        private final int oldTypeRaw;
        private int rowTypeRaw;
        private final int rowData;
        private final int rowAction;
        private final int rowRolledBack;
        private final int rowWorldId;
        private final String blockDataString;
        private final Material oldTypeMaterial;
        private Material rowType;
        private final List<Object> meta;
        private BlockData blockData;
        private BlockData rawBlockData;
        private final String rowUser;
        private final boolean craftEngineFurniture;

        private DecodedBlockRow(Object[] row, RollbackBlockDataCache blockDataCache) {
            this.row = row;
            this.rowX = (Integer) row[3];
            this.rowY = (Integer) row[4];
            this.rowZ = (Integer) row[5];
            this.oldTypeRaw = (Integer) row[6];
            this.rowTypeRaw = this.oldTypeRaw;
            this.rowData = (Integer) row[7];
            this.rowAction = (Integer) row[8];
            this.rowRolledBack = MaterialUtils.rolledBack((Integer) row[9], false);
            this.rowWorldId = (Integer) row[10];
            byte[] rowMeta = (byte[]) row[12];
            byte[] rowBlockData = (byte[]) row[13];
            this.blockDataString = BlockUtils.byteDataToString(rowBlockData, this.rowTypeRaw);
            this.oldTypeMaterial = MaterialUtils.getType(this.oldTypeRaw);
            this.rowType = this.oldTypeMaterial;
            this.meta = rowMeta != null ? RollbackUtil.deserializeMetadata(rowMeta) : null;
            this.rowUser = ConfigHandler.playerIdCacheReversed.getOrDefault((Integer) row[2], "");
            this.craftEngineFurniture = CraftEngineFurnitureData.isFurnitureMarker(this.blockDataString);
            resolveRowBlockData(this, blockDataCache);
        }

        private static DecodedBlockRow decode(Object[] row, int rollbackType, RollbackBlockDataCache blockDataCache) {
            DecodedBlockRow decoded = new DecodedBlockRow(row, blockDataCache);
            applyRollbackTargetAdjustment(decoded, rollbackType);
            return decoded;
        }
    }

    private static void clearNullableRows(List<Object[]> rows) {
        if (rows != null) {
            rows.clear();
        }
    }

    private static boolean processSignRowsIfPresent(ChunkSliceContext ctx, List<Object[]> data) {
        if (data.isEmpty() || (Integer) data.get(0)[8] != LookupActions.SIGN) {
            return false;
        }
        if (ctx.preview == 0) {
            int processed = RollbackSignHandler.processSlice(ctx.world, data, ctx.rollbackType, ctx.actor,
                    ctx.counters, ctx.snapshotBuilder, ctx.deadlineNanos);
            if (processed < data.size()) {
                data.subList(0, processed).clear();
                return true;
            }
        }
        data.clear();
        return false;
    }

    private static boolean processBlockRowsSlice(ChunkSliceContext ctx, List<Object[]> data) {
        int processedRows = 0;
        boolean yielded = false;
        int totalData = data.size();
        for (int rowIndex = 0; rowIndex < totalData; rowIndex++) {
            if (shouldYieldSlice(processedRows, ctx.deadlineNanos)) {
                yielded = true;
                break;
            }
            Object[] row = data.get(rowIndex);
            processedRows++;
            DecodedBlockRow decoded = DecodedBlockRow.decode(row, ctx.rollbackType, ctx.blockDataCache);
            dispatchDecodedRow(ctx, decoded);
        }
        if (yielded && processedRows < totalData) {
            data.subList(0, processedRows).clear();
        }
        else {
            data.clear();
        }
        return yielded;
    }

    private static boolean shouldYieldSlice(int processedRows, long deadlineNanos) {
        return processedRows > 0 && deadlineNanos != Long.MAX_VALUE && System.nanoTime() >= deadlineNanos;
    }

    private static void resolveRowBlockData(DecodedBlockRow decoded, RollbackBlockDataCache blockDataCache) {
        BlockData parsed = blockDataCache.getSharedParsedBlockData(decoded.blockDataString);
        BlockData raw = parsed != null ? parsed : blockDataCache.getSharedDefaultBlockData(decoded.rowTypeRaw);
        if (decoded.rowType == Material.NOTE_BLOCK) {
            if (parsed instanceof Powerable powerable && powerable.isPowered()) {
                parsed = parsed.clone();
                normalizeRollbackBlockData(parsed);
                raw = parsed;
            }
            else if (raw instanceof Powerable powerable && powerable.isPowered()) {
                raw = raw.clone();
                normalizeRollbackBlockData(raw);
            }
        }
        decoded.blockData = parsed;
        decoded.rawBlockData = raw;
    }

    private static void applyRollbackTargetAdjustment(DecodedBlockRow decoded, int rollbackType) {
        boolean clearBlock = (decoded.rowAction == 1 && rollbackType == 0) || (decoded.rowAction == 0 && rollbackType == 1);
        boolean clearEntity = (decoded.rowAction == 4 && rollbackType == 0) || (decoded.rowAction == 3 && rollbackType == 1);
        if (clearBlock) {
            decoded.rowType = Material.AIR;
            decoded.blockData = null;
            decoded.rowTypeRaw = 0;
        }
        else if (clearEntity) {
            decoded.rowType = null;
            decoded.rowTypeRaw = 0;
        }
    }

    private static void dispatchDecodedRow(ChunkSliceContext ctx, DecodedBlockRow decoded) {
        if (ctx.preview > 0) {
            processPreviewRow(ctx, decoded);
        }
        else if (decoded.craftEngineFurniture) {
            processFurnitureRow(ctx, decoded);
        }
        else if (decoded.rowAction == LookupActions.ENTITY_KILL) {
            processEntityKillRow(ctx, decoded);
        }
        else {
            processStandardBlockRow(ctx, decoded);
        }
    }

    private static void processPreviewRow(ChunkSliceContext ctx, DecodedBlockRow d) {
        if (d.rowAction == LookupActions.ENTITY_KILL) {
            ctx.counters.addEntities(1);
            return;
        }
        if (d.craftEngineFurniture) {
            ctx.counters.addBlocks(1);
            return;
        }
        if (d.rowAction == LookupActions.ENTITY_SPAWN || isEntityPlacementMaterial(d.oldTypeMaterial) || isEntityPlacementMaterial(d.rowType)) {
            return;
        }
        Block block = ctx.world.getBlockAt(d.rowX, d.rowY, d.rowZ);
        if (ctx.preview == 2) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, block, block.getType(), block.getBlockData(), true);
        }
        else {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, block, d.rowType, resolvePreviewBlockData(d), true);
        }
        ctx.counters.addBlocks(1);
    }

    private static BlockData resolvePreviewBlockData(DecodedBlockRow d) {
        if (d.rowType != null || d.blockData != null) {
            return d.blockData;
        }
        String customBlockKey = MaterialUtils.getBlockName(d.rowTypeRaw);
        if (customBlockKey != null && CraftEngineBridge.isCustomBlockId(customBlockKey)) {
            return CraftEngineBridge.getCustomBlockBukkitData(d.blockDataString, customBlockKey);
        }
        return null;
    }

    private static void processFurnitureRow(ChunkSliceContext ctx, DecodedBlockRow d) {
        if (d.rowRolledBack != ctx.rollbackType) {
            return;
        }
        boolean removeFurniture = d.rowType == Material.AIR;
        if (ctx.inventoryContext != null) {
            AtomicBoolean started = new AtomicBoolean();
            var applied = CraftEngineFurnitureRollback.applyAsync(ctx.world, d.blockDataString, d.meta,
                    removeFurniture, ctx.clearInventories, () -> beginDeferredMutation(ctx.inventoryContext, started));
            publishDeferredChange(ctx.inventoryContext, started, applied, d.row, ctx.rollbackType, true, false);
        }
        else if (CraftEngineFurnitureRollback.apply(ctx.world, d.blockDataString, d.meta, removeFurniture, ctx.clearInventories)) {
            ctx.chunkChanges.recordReplay(null, d.row, BlockReplayResult.APPLIED, true);
        }
    }

    private static void processEntityKillRow(ChunkSliceContext ctx, DecodedBlockRow d) {
        if (ctx.rollbackType == 0 && ctx.inventoryContext != null) {
            if (d.rowRolledBack == 0) {
                restoreLegacyKill(ctx.inventoryContext, ctx.world, d.row);
            }
            return;
        }
        AtomicBoolean removalStarted = new AtomicBoolean();
        int entities = RollbackEntityHandler.processEntity(ctx.world, d.oldTypeRaw, d.rowTypeRaw, d.rowData, d.rowAction,
                d.rowRolledBack, d.rowX, d.rowY, d.rowZ, d.rowWorldId, d.rowUser,
                ctx.inventoryContext == null ? null : () -> beginDeferredMutation(ctx.inventoryContext, removalStarted),
                ctx.inventoryContext == null ? null : removal -> publishDeferredChange(ctx.inventoryContext, removalStarted, removal, d.row, ctx.rollbackType, false, true));
        ctx.counters.addEntities(entities);
        if (entities > 0) {
            ctx.chunkChanges.recordReplay(null, d.row, BlockReplayResult.APPLIED, true);
        }
    }

    private static void processStandardBlockRow(ChunkSliceContext ctx, DecodedBlockRow d) {
        Block block = ctx.world.getBlockAt(d.rowX, d.rowY, d.rowZ);
        Material changeType = block.getType();
        BlockData changeBlockData = block.getBlockData();
        PendingBlockChange pending = ctx.chunkChanges.get(block);
        BlockData pendingRaw = pending != null ? pending.blockData() : null;
        BlockData pendingData = pendingRaw != null ? pendingRaw : changeBlockData;
        Material pendingType = pendingRaw != null ? pendingRaw.getMaterial() : changeType;

        boolean changeBlock = true;
        boolean countBlock = !(d.rowRolledBack == 1 && ctx.rollbackType == 0);
        if (d.rowType == pendingType && !isEntityPlacementMaterial(d.oldTypeMaterial) && !CraftEngineBridge.isCustomBlock(block)) {
            changeBlock = !isAlreadyMatchingBlockState(d, pendingData);
            countBlock = false;
        }
        else if (pendingType != Material.AIR && pendingType != Material.CAVE_AIR) {
            countBlock = true;
        }

        BlockData effectiveBlockData = applyPendingWaterlogIfNeeded(d.blockData, d.rowType, pendingType, pendingData);
        ArrayList<Object> metaCopy = d.meta != null ? new ArrayList<>(d.meta) : null;
        BlockReplayResult result = RollbackBlockHandler.processBlockChange(ctx.world, block, d.row, ctx.rollbackType,
                ctx.clearInventories, ctx.chunkChanges, countBlock, d.oldTypeMaterial, pendingType, pendingData,
                ctx.counters, d.rawBlockData, changeType, changeBlock, changeBlockData, metaCopy, effectiveBlockData,
                d.rowUser, d.rowType, d.rowX, d.rowY, d.rowZ, d.rowTypeRaw, d.rowData, d.rowAction, d.rowWorldId,
                d.blockDataString, ctx.inventoryContext);
        ctx.chunkChanges.recordReplay(block, d.row, result, shouldMarkBlockRowApplied(result, d, ctx.rollbackType));
    }

    private static boolean isAlreadyMatchingBlockState(DecodedBlockRow d, BlockData pendingChangeData) {
        BlockData checkData = d.rowType == Material.AIR ? d.blockData : d.rawBlockData;
        if (checkData == null) {
            return d.rowType == Material.AIR;
        }
        if (!isEquivalentRollbackBlockData(checkData, pendingChangeData)) {
            return false;
        }
        return d.rowType != Material.CHEST && d.rowType != Material.TRAPPED_CHEST && !BukkitAdapter.ADAPTER.isCopperChest(d.rowType);
    }

    private static boolean isEquivalentRollbackBlockData(BlockData checkData, BlockData pendingChangeData) {
        return checkData.equals(pendingChangeData)
                || checkData instanceof org.bukkit.block.data.MultipleFacing
                || checkData instanceof org.bukkit.block.data.type.Stairs
                || checkData instanceof org.bukkit.block.data.type.RedstoneWire;
    }

    private static BlockData applyPendingWaterlogIfNeeded(BlockData blockData, Material rowType, Material pendingChangeType, BlockData pendingChangeData) {
        if (pendingChangeType != Material.WATER || rowType == Material.AIR || rowType == Material.CAVE_AIR) {
            return blockData;
        }
        if (blockData instanceof org.bukkit.block.data.Waterlogged && Material.WATER.createBlockData().equals(pendingChangeData)) {
            BlockData cloned = blockData.clone();
            ((org.bukkit.block.data.Waterlogged) cloned).setWaterlogged(true);
            return cloned;
        }
        return blockData;
    }

    private static boolean shouldMarkBlockRowApplied(BlockReplayResult result, DecodedBlockRow d, int rollbackType) {
        if (!result.applied() || d.rowRolledBack != rollbackType) {
            return false;
        }
        if (d.oldTypeMaterial != null && d.rowType != null) {
            return true;
        }
        return isCustomBlockType(d.oldTypeMaterial, d.oldTypeRaw) || isCustomBlockType(d.rowType, d.rowTypeRaw);
    }

    private static boolean isCustomBlockType(Material material, int typeRaw) {
        return material == null && CraftEngineBridge.isCustomBlockId(MaterialUtils.getBlockName(typeRaw));
    }

    private static void processChunkItemRows(ChunkSliceContext ctx, List<Object[]> itemData) {
        if (ctx.inventoryRollback) {
            processInventoryRows(itemData, ctx.rollbackType, ctx.actor, ctx.inventoryContext, ctx.counters, ctx.snapshotBuilder, ctx.diagnostics);
        }
        else {
            ctx.counters.addItems(replayContainerRows(ctx.world, null, itemData, ctx.rollbackType, ctx.actor,
                    () -> ctx.inventoryContext != null && ctx.inventoryContext.isCancelled(), ctx.snapshotBuilder));
        }
        itemData.clear();
    }

    private static void teleportPlayersInChunkSafely(World world, int chunkX, int chunkZ) {
        for (Entity entity : world.getChunkAt(chunkX, chunkZ).getEntities()) {
            if (!(entity instanceof Player player)) {
                continue;
            }
            if (PaperAdapter.ADAPTER != null && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(player)) {
                continue;
            }
            Scheduler.runTask(CoreProtect.getInstance(), () -> teleportIfStillInChunk(player, world, chunkX, chunkZ), player);
        }
    }

    private static void teleportIfStillInChunk(Player player, World world, int chunkX, int chunkZ) {
        Location currentLocation = player.getLocation();
        if (world.equals(currentLocation.getWorld())
                && (currentLocation.getBlockX() >> 4) == chunkX
                && (currentLocation.getBlockZ() >> 4) == chunkZ) {
            Teleport.performSafeTeleport(player, currentLocation, false);
        }
    }

    private static void handleChunkSliceFailure(ChunkSliceContext ctx, Exception e) {
        try {
            ctx.chunkChanges.publishAppliedRows(ctx.actor, ctx.rollbackType, ctx.counters, ctx.snapshotBuilder);
        }
        catch (Exception publicationFailure) {
            e.addSuppressed(publicationFailure);
        }
        if (ctx.diagnostics != null) {
            ctx.diagnostics.report("Chunk rollback processing failed", ctx.world, ctx.chunkX << 4, 0, ctx.chunkZ << 4, e);
        }
        else {
            ErrorReporter.report(e);
        }
    }

    private static final class ChunkBlockChanges extends LinkedHashMap<Block, PendingBlockChange> {
        private static final long serialVersionUID = 1L;

        private final Map<Block, PendingWrite> pendingWrites = new HashMap<>();
        private final List<PendingWrite> supersededWrites = new ArrayList<>();
        private final List<ReplayedBlockRow> rows = new ArrayList<>();

        @Override
        public PendingBlockChange remove(Object block) {
            PendingWrite superseded = pendingWrites.remove(block);
            if (superseded != null) {
                supersededWrites.add(superseded);
            }
            return super.remove(block);
        }

        private void recordReplay(Block block, Object[] row, BlockReplayResult result, boolean publishMarker) {
            if (result.applied()) {
                supersededWrites.forEach(write -> write.applied = true);
            }
            supersededWrites.clear();
            if (result.counted() || publishMarker) {
                PendingWrite write = containsKey(block) ? pendingWrites.computeIfAbsent(block, key -> new PendingWrite()) : null;
                rows.add(new ReplayedBlockRow(row, write, result.counted(), publishMarker));
            }
        }

        private void confirmPendingWrite(Block block) {
            PendingWrite write = pendingWrites.remove(block);
            if (write != null) {
                write.applied = true;
            }
        }

        private void publishAppliedRows(String actor, int rollbackType, RollbackCounters counters, RollbackRowSnapshot.Builder snapshotBuilder) {
            if (rows.isEmpty()) {
                return;
            }
            List<Object[]> applied = new ArrayList<>();
            for (ReplayedBlockRow replay : rows) {
                if (replay.write != null && !replay.write.applied) {
                    continue;
                }
                if (replay.counted) {
                    counters.addBlocks(1);
                }
                if (replay.publishMarker) {
                    applied.add(replay.row);
                }
            }
            rows.clear();
            if (!applied.isEmpty()) {
                Queue.queueRollbackUpdate(actor, null, applied, Process.ROLLBACK_UPDATE, rollbackType);
                if (snapshotBuilder != null) {
                    snapshotBuilder.recordRows(RollbackUpdateTargets.BLOCK, applied);
                }
            }
        }
    }

    private static final class PendingWrite {
        private boolean applied;
    }

    private static final class ReplayedBlockRow {
        private final Object[] row;
        private final PendingWrite write;
        private final boolean counted;
        private final boolean publishMarker;

        private ReplayedBlockRow(Object[] row, PendingWrite write, boolean counted, boolean publishMarker) {
            this.row = row;
            this.write = write;
            this.counted = counted;
            this.publishMarker = publishMarker;
        }
    }

    static void restoreLegacyKill(EntitySpawnRollbackHandler.Context context, World world, Object[] row) {
        int storedTypeId = (Integer) row[6];
        int dataId = (Integer) row[7];
        List<Object> data = context.getLegacyKillData(dataId);
        EntityType type = EntitySpawnTracking.resolveKillType(storedTypeId, data);
        if (type == null || type == EntityType.UNKNOWN || context.isCancelled()) {
            return;
        }

        Location location = new Location(world, (Integer) row[3], (Integer) row[4], (Integer) row[5]);
        AtomicBoolean started = new AtomicBoolean();
        CompletableFuture<Boolean> restored = EntityUtil.restoreLegacyEntity(location, type, data, storedTypeId, () -> beginDeferredMutation(context, started))
                .thenApply(entity -> entity != null);
        publishDeferredChange(context, started, restored, row, 0, false, true);
    }

    static boolean beginDeferredMutation(EntitySpawnRollbackHandler.Context context, AtomicBoolean started) {
        if (!context.beginMutation()) {
            return false;
        }
        started.set(true);
        return true;
    }

    static void publishDeferredChange(EntitySpawnRollbackHandler.Context context, AtomicBoolean started, CompletableFuture<Boolean> change,
            Object[] row, int rollbackType, boolean countBlock, boolean countEntity) {
        CompletableFuture<Boolean> publication = change.handle((applied, error) -> {
            try {
                if (error != null) {
                    context.reportFailure("Deferred rollback change did not finish", null, error);
                    return false;
                }
                if (applied) {
                    Queue.queueRollbackUpdate(context.actor(), null, List.<Object[]>of(row), Process.ROLLBACK_UPDATE, rollbackType);
                    context.recordSnapshotRow(RollbackUpdateTargets.BLOCK, row);
                    if (countBlock) {
                        context.addBlockCount();
                    }
                    if (countEntity) {
                        context.addEntityCount();
                    }
                }
                return true;
            }
            finally {
                if (started.get()) {
                    context.endMutation();
                }
            }
        });
        context.addPending(publication);
    }

    public static int replayContainerRows(World world, Block inspectedBlock, List<Object[]> rows, int rollbackType, String actor, BooleanSupplier cancelled) {
        return replayContainerRows(world, inspectedBlock, rows, rollbackType, actor, cancelled, null);
    }

    public static int replayContainerRows(World world, Block inspectedBlock, List<Object[]> rows, int rollbackType, String actor, BooleanSupplier cancelled, RollbackRowSnapshot.Builder snapshotBuilder) {
        if (rows == null || rows.isEmpty() || isCancelled(cancelled)) {
            return 0;
        }

        Map<ContainerTargetKey, TargetBucket> targets = collectContainerTargetBuckets(inspectedBlock, rows, rollbackType, cancelled);
        if (targets == null || targets.isEmpty()) {
            return 0;
        }

        BucketReplayState state = new BucketReplayState();
        try {
            for (TargetBucket bucket : targets.values()) {
                if (state.aborted || isCancelled(cancelled)) {
                    break;
                }
                replayTargetBucket(world, inspectedBlock, bucket, cancelled, state);
            }
        }
        finally {
            publishContainerRollbackRows(actor, rollbackType, state.applied, snapshotBuilder);
        }
        return state.modified;
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return cancelled != null && cancelled.getAsBoolean();
    }

    private static Map<ContainerTargetKey, TargetBucket> collectContainerTargetBuckets(Block inspectedBlock, List<Object[]> rows, int rollbackType, BooleanSupplier cancelled) {
        Map<ContainerTargetKey, TargetBucket> targets = new LinkedHashMap<>();
        boolean useInspectedBlock = inspectedBlock != null;
        for (Object[] row : rows) {
            if (isCancelled(cancelled)) {
                return null;
            }
            accumulateContainerRow(targets, useInspectedBlock, row, rollbackType);
        }
        return targets;
    }

    private static void accumulateContainerRow(Map<ContainerTargetKey, TargetBucket> targets, boolean useInspectedBlock, Object[] row, int rollbackType) {
        int rowAction = (Integer) row[8];
        int rowAmount = (Integer) row[11];
        if (!isEligibleContainerRow(rowAction, rowAmount, (Integer) row[9], rollbackType)) {
            return;
        }
        int rowTypeRaw = (Integer) row[6];
        byte[] rawMeta = (byte[]) row[12];
        RollbackUtil.ContainerItem decoded = RollbackUtil.decodeContainerItem(rowTypeRaw, 1, rawMeta);
        if (!isValidDecodedContainerTarget(decoded)) {
            return;
        }

        int x = useInspectedBlock ? 0 : (Integer) row[3];
        int y = useInspectedBlock ? 0 : (Integer) row[4];
        int z = useInspectedBlock ? 0 : (Integer) row[5];
        ContainerTargetKey targetKey = new ContainerTargetKey(useInspectedBlock, x, y, z, decoded.armorStand(), decoded.faceData());
        TargetBucket bucket = targets.computeIfAbsent(targetKey, key -> new TargetBucket(key, decoded));

        int itemSlot = decoded.armorStand() ? decoded.slot() : 0;
        ContainerItemKey itemKey = new ContainerItemKey(rowTypeRaw, itemSlot, rawMeta, decoded.stack());
        ItemDeltaAccumulator accumulator = bucket.items.computeIfAbsent(itemKey, key -> new ItemDeltaAccumulator(rowTypeRaw, rawMeta));
        accumulator.netDelta += rowAction == rollbackType ? (long) rowAmount : -(long) rowAmount;
        accumulator.rows.add(row);
    }

    private static boolean isEligibleContainerRow(int rowAction, int rowAmount, int rawRolledBack, int rollbackType) {
        if (rowAmount <= 0 || rowAction < ItemTransactionActions.REMOVE || rowAction > ItemTransactionActions.ADD) {
            return false;
        }
        return MaterialUtils.rolledBack(rawRolledBack, false) == rollbackType;
    }

    private static boolean isValidDecodedContainerTarget(RollbackUtil.ContainerItem decoded) {
        if (decoded == null || decoded.stack() == null) {
            return false;
        }
        if (decoded.armorStand() && (decoded.slot() < 0 || decoded.slot() > 5)) {
            return false;
        }
        return decoded.faceData().isEmpty() || HangingUtil.parseFrameFace(decoded.faceData()) != null;
    }

    private static final class BucketReplayState {
        private final List<Object[]> applied = new ArrayList<>();
        private int modified = 0;
        private boolean aborted = false;
    }

    private static final class PartitionedBucketDeltas {
        private final List<ItemDeltaAccumulator> removals = new ArrayList<>();
        private final List<ItemDeltaAccumulator> additions = new ArrayList<>();
        private final List<Object[]> netZeroRows = new ArrayList<>();

        private static PartitionedBucketDeltas from(TargetBucket bucket) {
            PartitionedBucketDeltas deltas = new PartitionedBucketDeltas();
            for (ItemDeltaAccumulator accumulator : bucket.items.values()) {
                if (accumulator.netDelta < 0L) {
                    deltas.removals.add(accumulator);
                }
                else if (accumulator.netDelta > 0L) {
                    deltas.additions.add(accumulator);
                }
                else {
                    deltas.netZeroRows.addAll(accumulator.rows);
                }
            }
            return deltas;
        }

        private boolean hasMutations() {
            return !removals.isEmpty() || !additions.isEmpty();
        }
    }

    private static void replayTargetBucket(World world, Block inspectedBlock, TargetBucket bucket, BooleanSupplier cancelled, BucketReplayState state) {
        PartitionedBucketDeltas deltas = PartitionedBucketDeltas.from(bucket);
        if (!deltas.hasMutations()) {
            return;
        }

        Block block = inspectedBlock != null ? inspectedBlock : world.getBlockAt(bucket.key.x, bucket.key.y, bucket.key.z);
        RollbackUtil.ContainerTarget target = RollbackUtil.resolveContainer(block, bucket.sampleItem);
        if (target == null) {
            return;
        }
        if (target.container() instanceof Inventory inventory) {
            InventoryChangeListener.flushPendingContainer(inventory, block.getLocation());
        }

        boolean removedAny = applyDeltaAccumulators(target, deltas.removals, ItemTransactionActions.REMOVE, cancelled, state);
        boolean addedAny = applyDeltaAccumulators(target, deltas.additions, ItemTransactionActions.ADD, cancelled, state);
        if (removedAny || addedAny) {
            finalizeBucketReplay(target, deltas.netZeroRows, state);
        }
    }

    private static boolean applyDeltaAccumulators(RollbackUtil.ContainerTarget target, List<ItemDeltaAccumulator> accumulators,
            int action, BooleanSupplier cancelled, BucketReplayState state) {
        boolean anyApplied = false;
        for (ItemDeltaAccumulator delta : accumulators) {
            if (state.aborted || isCancelled(cancelled)) {
                state.aborted = true;
                break;
            }
            long absDelta = action == ItemTransactionActions.REMOVE ? -delta.netDelta : delta.netDelta;
            if (absDelta > Integer.MAX_VALUE) {
                continue;
            }
            RollbackUtil.ContainerItem applyItem = RollbackUtil.decodeContainerItem(delta.typeId, (int) absDelta, delta.sampleMeta);
            if (applyItem == null || applyItem.stack() == null) {
                continue;
            }
            ContainerReplayResult result = RollbackUtil.replayContainerItems(target.type(), target.container(), applyItem.slot(), applyItem.stack(), action);
            if (result.applied()) {
                anyApplied = true;
                state.applied.addAll(delta.rows);
                state.modified += result.modifiedAmount();
            }
        }
        return anyApplied;
    }

    private static void finalizeBucketReplay(RollbackUtil.ContainerTarget target, List<Object[]> netZeroRows, BucketReplayState state) {
        if (target.isCraftEngine() && target.container() instanceof Inventory inventory) {
            CraftEngineBridge.markContainerChanged(target.block(), inventory);
        }
        if (!netZeroRows.isEmpty()) {
            state.applied.addAll(netZeroRows);
        }
    }

    private static void publishContainerRollbackRows(String actor, int rollbackType, List<Object[]> applied, RollbackRowSnapshot.Builder snapshotBuilder) {
        if (applied.isEmpty()) {
            return;
        }
        Queue.queueRollbackUpdate(actor, null, applied, Process.CONTAINER_ROLLBACK_UPDATE, rollbackType);
        if (snapshotBuilder != null) {
            snapshotBuilder.recordRows(RollbackUpdateTargets.CONTAINER, applied);
        }
    }

    private static final class ContainerTargetKey {
        private final boolean useInspectedBlock;
        private final int x;
        private final int y;
        private final int z;
        private final boolean armorStand;
        private final String faceData;

        private ContainerTargetKey(boolean useInspectedBlock, int x, int y, int z, boolean armorStand, String faceData) {
            this.useInspectedBlock = useInspectedBlock;
            this.x = x;
            this.y = y;
            this.z = z;
            this.armorStand = armorStand;
            this.faceData = faceData == null ? "" : faceData;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ContainerTargetKey)) {
                return false;
            }
            ContainerTargetKey other = (ContainerTargetKey) obj;
            return useInspectedBlock == other.useInspectedBlock && x == other.x && y == other.y && z == other.z
                    && armorStand == other.armorStand && faceData.equals(other.faceData);
        }

        @Override
        public int hashCode() {
            return Objects.hash(useInspectedBlock, x, y, z, armorStand, faceData);
        }
    }

    private static final class TargetBucket {
        private final ContainerTargetKey key;
        private final RollbackUtil.ContainerItem sampleItem;
        private final Map<ContainerItemKey, ItemDeltaAccumulator> items = new LinkedHashMap<>();

        private TargetBucket(ContainerTargetKey key, RollbackUtil.ContainerItem sampleItem) {
            this.key = key;
            this.sampleItem = sampleItem;
        }
    }

    private static final class ContainerItemKey {
        private static final byte[] EMPTY_META = new byte[0];

        private final int typeId;
        private final int slot;
        private final byte[] normalizedMeta;
        private final ItemStack sampleStack;

        private ContainerItemKey(int typeId, int slot, byte[] rawMeta, ItemStack sampleStack) {
            this.typeId = typeId;
            this.slot = slot;
            this.normalizedMeta = rawMeta == null || rawMeta.length == 0 ? EMPTY_META : rawMeta;
            this.sampleStack = sampleStack;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ContainerItemKey)) {
                return false;
            }
            ContainerItemKey other = (ContainerItemKey) obj;
            if (typeId != other.typeId || slot != other.slot) {
                return false;
            }
            if (Arrays.equals(normalizedMeta, other.normalizedMeta)) {
                return true;
            }
            return sampleStack != null && other.sampleStack != null && sampleStack.isSimilar(other.sampleStack);
        }

        @Override
        public int hashCode() {
            return Objects.hash(typeId, slot);
        }
    }

    private static final class ItemDeltaAccumulator {
        private final int typeId;
        private final byte[] sampleMeta;
        private final List<Object[]> rows = new ArrayList<>();
        private long netDelta;

        private ItemDeltaAccumulator(int typeId, byte[] sampleMeta) {
            this.typeId = typeId;
            this.sampleMeta = sampleMeta;
        }
    }

    private static void processInventoryRows(List<Object[]> rows, int rollbackType, String actor, EntitySpawnRollbackHandler.Context context, RollbackCounters counters, RollbackRowSnapshot.Builder snapshotBuilder, RollbackDiagnostics diagnostics) {
        Map<Player, List<InventoryRow>> inventoryRows = new LinkedHashMap<>();
        for (Object[] row : rows) {
            collectPlayerInventoryRow(inventoryRows, row, rollbackType);
        }

        for (Entry<Player, List<InventoryRow>> playerRows : inventoryRows.entrySet()) {
            Player player = playerRows.getKey();
            if (ConfigHandler.isFolia && context != null) {
                scheduleInventoryRows(context, actor, player, playerRows.getValue(), rollbackType);
            }
            else {
                counters.addItems(applyInventoryRows(actor, player, playerRows.getValue(), rollbackType, context, snapshotBuilder));
            }
        }
    }

    private static void collectPlayerInventoryRow(Map<Player, List<InventoryRow>> inventoryRows, Object[] row, int rollbackType) {
        if (MaterialUtils.rolledBack((Integer) row[9], true) != rollbackType || (Integer) row[11] <= 0) {
            return;
        }
        int typeId = (Integer) row[6];
        Material type = MaterialUtils.getType(typeId);
        Material inventoryItem = type == null ? null : ItemUtils.inventoryItemFilter(type, (Integer) row[14] == InventorySources.BLOCK);
        if (inventoryItem == null && !isRestorableCustomItem(type, typeId)) {
            return;
        }
        Player player = resolveOnlineRollbackPlayer(ConfigHandler.playerIdCacheReversed.get((Integer) row[2]));
        if (player != null) {
            inventoryRows.computeIfAbsent(player, key -> new ArrayList<>()).add(new InventoryRow(row, inventoryItem, typeId));
        }
    }

    private static boolean isRestorableCustomItem(Material type, int typeId) {
        if (type != null) {
            return false;
        }
        String blockName = MaterialUtils.getBlockName(typeId);
        return blockName != null && !blockName.isEmpty();
    }

    private static Player resolveOnlineRollbackPlayer(String rowUser) {
        if (rowUser == null) {
            return null;
        }
        String uuid = ConfigHandler.uuidCache.get(rowUser.toLowerCase(Locale.ROOT));
        if (uuid == null || uuid.isEmpty()) {
            return null;
        }
        return Bukkit.getServer().getPlayer(UUID.fromString(uuid));
    }

    private static int applyInventoryRows(String actor, Player player, List<InventoryRow> rows, int rollbackType, EntitySpawnRollbackHandler.Context context, RollbackRowSnapshot.Builder snapshotBuilder) {
        if (!player.isOnline()) {
            return 0;
        }

        List<Integer> sortSlots = new ArrayList<>();
        List<Object[]> applied = new ArrayList<>();
        int items = 0;
        try {
            for (InventoryRow inventoryRow : rows) {
                if (context != null && context.isCancelled()) {
                    break;
                }
                ContainerReplayResult result = applyInventoryRow(player, inventoryRow.row, inventoryRow.item, inventoryRow.typeId, rollbackType);
                if (result != null && result.applied()) {
                    int modifiedArmor = result.modifiedArmorSlot();
                    if (modifiedArmor > -1 && !sortSlots.contains(modifiedArmor)) {
                        sortSlots.add(modifiedArmor);
                    }
                    applied.add(inventoryRow.row);
                    items += result.modifiedAmount();
                }
            }
            if (!sortSlots.isEmpty()) {
                RollbackItemHandler.sortContainerItems(player.getInventory(), sortSlots);
            }
        }
        finally {
            publishInventoryRows(actor, applied, rollbackType, snapshotBuilder);
        }
        return items;
    }

    private static ContainerReplayResult applyInventoryRow(Player player, Object[] row, Material inventoryItem, int typeId, int rollbackType) {
        int rowAction = (Integer) row[8];
        int inventoryAction = ItemTransactionActions.getInventoryActionId(rowAction);
        int action = rollbackType == 0 ? (inventoryAction ^ 1) : inventoryAction;
        int amount = (Integer) row[11];
        byte[] rawMeta = (byte[]) row[12];
        RollbackUtil.ContainerItem item = inventoryItem != null
                ? RollbackUtil.decodeContainerItem(new ItemStack(inventoryItem, amount), rawMeta)
                : RollbackUtil.decodeContainerItem(typeId, amount, rawMeta);
        if (item == null || item.stack() == null) {
            return null;
        }
        PlayerInventory inventory = player.getInventory();
        if (rowAction != ItemTransactionActions.REMOVE_ENDER && rowAction != ItemTransactionActions.ADD_ENDER) {
            return RollbackUtil.replayContainerItems(null, inventory, item.slot(), item.stack(), action);
        }
        return replayEnderChestTransfer(inventory, player.getEnderChest(), item, action);
    }

    private static ContainerReplayResult replayEnderChestTransfer(PlayerInventory inventory, Inventory ender, RollbackUtil.ContainerItem item, int action) {
        Inventory source = action == ItemTransactionActions.ADD ? ender : inventory;
        Inventory destination = action == ItemTransactionActions.ADD ? inventory : ender;
        ItemStack[] sourceContents = ItemUtils.getContainerState(source instanceof PlayerInventory ? source.getContents() : source.getStorageContents());
        ContainerReplayResult removed = RollbackUtil.replayContainerItems(null, source, item.slot(), item.stack(), ItemTransactionActions.REMOVE);
        if (!removed.applied() || removed.modifiedAmount() == 0) {
            return null;
        }

        ContainerReplayResult added = null;
        try {
            added = RollbackUtil.replayContainerItems(null, destination, item.slot(), item.stack(), ItemTransactionActions.ADD);
            return added;
        }
        finally {
            if (added == null || !added.applied()) {
                restoreInventoryContents(source, sourceContents);
            }
        }
    }

    private static void restoreInventoryContents(Inventory inventory, ItemStack[] contents) {
        if (inventory instanceof PlayerInventory) {
            inventory.setContents(contents);
        }
        else {
            inventory.setStorageContents(contents);
        }
    }

    private static void publishInventoryRows(String actor, List<Object[]> rows, int rollbackType, RollbackRowSnapshot.Builder snapshotBuilder) {
        Map<Integer, List<Object[]>> updates = new LinkedHashMap<>();
        for (Object[] row : rows) {
            updates.computeIfAbsent((Integer) row[14], key -> new ArrayList<>()).add(row);
        }
        for (Entry<Integer, List<Object[]>> update : updates.entrySet()) {
            int target = update.getKey();
            if (target == InventorySources.ENTITY_CONTAINER) {
                Queue.queueEntityContainerRollbackUpdate(actor, (Location) null, update.getValue(), rollbackType, true);
                if (snapshotBuilder != null) {
                    snapshotBuilder.recordRows(RollbackUpdateTargets.ENTITY_CONTAINER, update.getValue());
                }
                continue;
            }
            int process;
            int snapshotTarget;
            if (target == RollbackUpdateTargets.INVENTORY_ITEM) {
                process = Process.INVENTORY_ROLLBACK_UPDATE;
                snapshotTarget = RollbackUpdateTargets.INVENTORY_ITEM;
            }
            else if (target == RollbackUpdateTargets.CONTAINER) {
                process = Process.INVENTORY_CONTAINER_ROLLBACK_UPDATE;
                snapshotTarget = RollbackUpdateTargets.INVENTORY_CONTAINER;
            }
            else {
                process = Process.BLOCK_INVENTORY_ROLLBACK_UPDATE;
                snapshotTarget = RollbackUpdateTargets.BLOCK_INVENTORY;
            }
            Queue.queueRollbackUpdate(actor, null, update.getValue(), process, rollbackType);
            if (snapshotBuilder != null) {
                snapshotBuilder.recordRows(snapshotTarget, update.getValue());
            }
        }
    }

    private static void scheduleInventoryRows(EntitySpawnRollbackHandler.Context context, String actor, Player player, List<InventoryRow> rows, int rollbackType) {
        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        Runnable task = () -> {
            // Nothing is changed once the rollback is cancelled, and cleanup waits for a started mutation to finish
            if (!context.beginMutation()) {
                completion.complete(false);
                return;
            }

            boolean succeeded = false;
            try {
                context.addItemCount(applyInventoryRows(actor, player, rows, rollbackType, context, context.snapshotBuilder()));
                succeeded = true;
            }
            catch (Exception e) {
                context.cancel();
                context.reportFailure("Deferred player inventory rollback failed", null, e);
            }
            finally {
                context.endMutation();
                completion.complete(succeeded);
            }
        };

        // A player who logged out is skipped, like an offline player on the inline path
        Runnable retired = () -> completion.complete(true);
        if (!PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), player, task, retired)) {
            retired.run();
        }
        context.addPending(completion);
    }

    private static void loadChunk(World world, int chunkX, int chunkZ, boolean inventoryRollback) {
        if (inventoryRollback || world == null) {
            return;
        }

        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            world.getChunkAt(chunkX, chunkZ);
        }
    }

    private static final class InventoryRow {
        private final Object[] row;
        private final Material item;
        private final int typeId;

        private InventoryRow(Object[] row, Material item, int typeId) {
            this.row = row;
            this.item = item;
            this.typeId = typeId;
        }
    }

}
