package net.coreprotect.database.logger;

import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

import org.bukkit.Material;
import org.bukkit.Location;
import org.bukkit.block.BlockState;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.event.CoreProtectPreLogEvent;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineFurnitureData;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockTypeUtils;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class BlockPlaceLogger {

    private BlockPlaceLogger() {
        throw new IllegalStateException("Database class");
    }

    public static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, BlockState block, int replacedType, int replacedData, Material forceType, int forceData, boolean force, List<Object> meta, String blockData, String replaceBlockData) {
        log(preparedStmt, batchCount, user, block, MaterialUtils.getType(replacedType), replacedData, forceType, () -> forceData, force, meta, blockData, replaceBlockData);
    }

    public static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, BlockState block, Material replacedType, int replacedData, Material forceType, int forceData, boolean force, List<Object> meta, String blockData, String replaceBlockData) {
        log(preparedStmt, batchCount, user, block, replacedType, replacedData, forceType, () -> forceData, force, meta, blockData, replaceBlockData);
    }

    static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, BlockState block, Material replacedType, int replacedData, Material forceType, IntSupplier forceData, boolean force, List<Object> meta, String blockData, String replaceBlockData) {
        try {
            ResolvedPlacement placement = resolvePlacedTarget(user, block, forceType, force, blockData);
            if (placement == null || ConfigHandler.isBlacklisted(user, placement.blockKey())) {
                return;
            }

            PopulationDecision population = evaluateChunkPopulation(user, block, placement.type());
            if (population.suppressLog()) {
                return;
            }

            CoreProtectPreLogEvent event = LoggerPreLog.fire(
                    user, block.getLocation(), CoreProtectPreLogEvent.Action.BLOCK_PLACE, LookupActions.BLOCK_PLACE, placement.type(), null, null);
            if (event == null || ConfigHandler.isFilterBlacklisted(event.getUser(), placement.blockKey())) {
                return;
            }
            int data = placement.useForceData() ? forceData.getAsInt() : 0;
            population.applyClearIfNeeded();

            insertPlacedBlock(preparedStmt, batchCount, event, placement, data, replacedType, replacedData, replaceBlockData, meta);
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }
    }

    private record ForcedPlacement(Material type, boolean useForceData) {
    }

    private record ResolvedPlacement(Material type, String blockKey, String blockData, boolean useForceData) {
    }

    private record PopulationDecision(
            boolean suppressLog, boolean clearPopulation, Map<Long, Long> populatedChunks, long chunkKey, Long populatedAt) {

        void applyClearIfNeeded() {
            if (clearPopulation) {
                populatedChunks.remove(chunkKey, populatedAt);
            }
        }
    }

    private static boolean isFluidMaterial(Material material) {
        return material == Material.WATER || material == Material.LAVA;
    }

    private static String resolveInitialBlockData(BlockState block, Material forceType, String blockData) {
        if (blockData != null || isFluidMaterial(forceType)) {
            return blockData;
        }
        String resolved = block.getBlockData().getAsString();
        return BlockTypeUtils.isAir(BlockTypeUtils.getBlockDataKey(resolved)) ? null : resolved;
    }

    private static String extractInitialBlockKey(String blockData) {
        String blockKey = CraftEngineFurnitureData.isFurnitureMarker(blockData)
                ? CraftEngineFurnitureData.extractId(blockData)
                : BlockTypeUtils.getBlockDataKey(blockData);
        return blockKey == null ? "" : blockKey;
    }

    private static boolean requiresForcedEntityOrBlockData(Material type) {
        return BukkitAdapter.ADAPTER.isItemFrame(type)
                || type == Material.SPAWNER
                || type == Material.PAINTING
                || BlockUtils.isSkull(type)
                || type == Material.ARMOR_STAND
                || type == Material.END_CRYSTAL;
    }

    private static ForcedPlacement resolveForcedPlacement(String user, Material currentType, Material forceType, boolean force) {
        if (forceType == null) {
            return new ForcedPlacement(currentType, false);
        }
        if (force) {
            boolean useForceData = requiresForcedEntityOrBlockData(forceType) || user.startsWith("#");
            return new ForcedPlacement(forceType, useForceData);
        }
        if (currentType == null || !currentType.equals(forceType)) {
            return new ForcedPlacement(forceType, true);
        }
        return new ForcedPlacement(currentType, false);
    }

    private static ResolvedPlacement resolvePlacedTarget(
            String user, BlockState block, Material forceType, boolean force, String initialBlockData) {
        String blockData = resolveInitialBlockData(block, forceType, initialBlockData);
        String blockKey = extractInitialBlockKey(blockData);
        ForcedPlacement forced = resolveForcedPlacement(user, block.getType(), forceType, force);
        Material type = forced.type();

        if (forceType != null && type != null && !blockKey.isEmpty()) {
            Material blockDataType = MaterialUtils.getType(blockKey);
            if (blockDataType != null && !blockDataType.equals(type)) {
                blockKey = type.getKey().toString();
                blockData = null;
            }
        }
        String finalKey = finalizePlacedBlockKey(type, blockKey);
        if (finalKey == null || isPlacedAir(type, finalKey)) {
            return null;
        }
        return new ResolvedPlacement(type, finalKey, blockData, forced.useForceData());
    }

    private static String finalizePlacedBlockKey(Material type, String blockKey) {
        if (blockKey.isEmpty()) {
            return type == null ? null : type.getKey().toString();
        }
        if (type != null && (type == Material.PAINTING || BukkitAdapter.ADAPTER.isItemFrame(type))) {
            return type.getKey().toString();
        }
        return blockKey;
    }

    private static boolean isPlacedAir(Material type, String blockKey) {
        return type != null && (type == Material.AIR || type == Material.CAVE_AIR) && BlockTypeUtils.isAir(blockKey);
    }

    private static PopulationDecision evaluateChunkPopulation(String user, BlockState block, Material type) {
        long chunkKey = (block.getX() >> 4) & 0xffffffffL | ((block.getZ() >> 4) & 0xffffffffL) << 32;
        Map<Long, Long> populatedChunks = ConfigHandler.populatedChunks.get(block.getWorld().getUID());
        Long populatedAt = populatedChunks == null ? null : populatedChunks.get(chunkKey);
        if (populatedAt == null) {
            return new PopulationDecision(false, false, populatedChunks, chunkKey, null);
        }
        int naturalSpreadDelay = getNaturalPopulationDelaySeconds(user);
        if (naturalSpreadDelay > 0) {
            long timeSincePopulation = (System.currentTimeMillis() / 1000L) - populatedAt;
            if (timeSincePopulation <= naturalSpreadDelay) {
                return new PopulationDecision(true, false, populatedChunks, chunkKey, populatedAt);
            }
            return new PopulationDecision(false, timeSincePopulation > 240, populatedChunks, chunkKey, populatedAt);
        }
        return new PopulationDecision(false, isFluidMaterial(type), populatedChunks, chunkKey, populatedAt);
    }

    private static int getNaturalPopulationDelaySeconds(String user) {
        if (user.equals("#water")) {
            return 60;
        }
        if (user.equals("#lava") || user.equals("#vine")) {
            return 240;
        }
        return 0;
    }

    private static void insertPlacedBlock(
            ConsumerWriteBatch preparedStmt,
            int batchCount,
            CoreProtectPreLogEvent event,
            ResolvedPlacement placement,
            int data,
            Material replacedType,
            int replacedData,
            String replaceBlockData,
            List<Object> meta) throws Exception {
        int userId = UserStatement.getId(preparedStmt, event.getUser(), true);
        Location eventLocation = event.getLocation();
        int wid = WorldUtils.getWorldId(eventLocation.getWorld().getName());
        int time = (int) (System.currentTimeMillis() / 1000L);

        int x = eventLocation.getBlockX();
        int y = eventLocation.getBlockY();
        int z = eventLocation.getBlockZ();
        CacheHandler.lookupCache.put(x + "." + y + "." + z + "." + wid, new Object[] { time, event.getUser(), placement.type() });

        int internalType = MaterialUtils.getBlockId(placement.blockKey(), true);
        int replacedInternalType = MaterialUtils.getBlockId(replaceBlockData, replacedType, true);
        if (replacedInternalType > 0 && !BlockTypeUtils.isAir(MaterialUtils.getBlockName(replacedInternalType))) {
            BlockStatement.insert(preparedStmt, batchCount, time, userId, wid, x, y, z, replacedInternalType, replacedData, null, replaceBlockData, LookupActions.BLOCK_BREAK, 0);
        }

        BlockStatement.insert(preparedStmt, batchCount, time, userId, wid, x, y, z, internalType, data, meta, placement.blockData(), LookupActions.BLOCK_PLACE, 0);
    }

}
