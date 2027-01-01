package net.coreprotect.database.logger;

import java.util.List;
import java.util.function.IntSupplier;

import org.bukkit.Location;
import org.bukkit.Material;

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
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class BlockBreakLogger {

    private BlockBreakLogger() {
        throw new IllegalStateException("Database class");
    }

    public static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, Location location, int type, int data, List<Object> meta, String blockData, String overrideData) {
        log(preparedStmt, batchCount, user, location, MaterialUtils.getType(type), type, () -> data, meta, blockData, overrideData);
    }

    public static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, Location location, Material type, int data, List<Object> meta, String blockData, String overrideData) {
        log(preparedStmt, batchCount, user, location, type, 0, () -> data, meta, blockData, overrideData);
    }

    static void log(ConsumerWriteBatch preparedStmt, int batchCount, String user, Location location, Material checkType, int type, IntSupplier data, List<Object> meta, String blockData, String overrideData) {
        try {
            ResolvedBreak broken = resolveBrokenBlock(checkType, blockData);
            if (broken == null || ConfigHandler.isBlacklisted(user, broken.blockKey())) {
                return;
            }
            String effectiveBlockData = normalizeBrokenBlockData(checkType, broken.blockData(), overrideData);

            CoreProtectPreLogEvent event = LoggerPreLog.fire(user, location, CoreProtectPreLogEvent.Action.BLOCK_BREAK, LookupActions.BLOCK_BREAK, checkType, null, null);
            if (event == null || ConfigHandler.isFilterBlacklisted(event.getUser(), broken.blockKey())) {
                return;
            }

            int effectiveData = data.getAsInt();
            insertBrokenBlock(preparedStmt, batchCount, user, location, event, broken.blockKey(), type, effectiveData, meta, effectiveBlockData);
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }
    }

    private record ResolvedBreak(String blockKey, String blockData) {
    }

    private static boolean usesCheckTypeKey(Material checkType) {
        return checkType == Material.PAINTING
                || BukkitAdapter.ADAPTER.isItemFrame(checkType)
                || checkType == Material.ARMOR_STAND
                || checkType == Material.END_CRYSTAL;
    }

    private static String extractBrokenBlockKey(Material checkType, String blockData) {
        String blockKey = CraftEngineFurnitureData.isFurnitureMarker(blockData)
                ? CraftEngineFurnitureData.extractId(blockData)
                : BlockTypeUtils.getBlockDataKey(blockData);
        if (blockKey == null) {
            blockKey = "";
        }
        if (checkType != null && (blockKey.isEmpty() || usesCheckTypeKey(checkType))) {
            return checkType.getKey().toString();
        }
        return blockKey;
    }

    private static boolean isInvalidOrAirBreak(Material checkType, String blockKey) {
        if (checkType == null) {
            return blockKey.isEmpty();
        }
        return (checkType == Material.AIR || checkType == Material.CAVE_AIR) && BlockTypeUtils.isAir(blockKey);
    }

    private static ResolvedBreak resolveBrokenBlock(Material checkType, String initialBlockData) {
        String blockData = initialBlockData;
        String blockKey = extractBrokenBlockKey(checkType, blockData);
        if (checkType != null && !blockKey.isEmpty()) {
            Material blockDataType = MaterialUtils.getType(blockKey);
            if (blockDataType != null && !blockDataType.equals(checkType)) {
                blockKey = checkType.getKey().toString();
                blockData = null;
            }
        }
        if (isInvalidOrAirBreak(checkType, blockKey)) {
            return null;
        }
        return new ResolvedBreak(blockKey, blockData);
    }

    private static String normalizeBrokenBlockData(Material checkType, String blockData, String overrideData) {
        if (checkType == Material.LECTERN && blockData != null) {
            return blockData.replace("has_book=true", "has_book=false");
        }
        if (checkType != null && (checkType == Material.PAINTING || BukkitAdapter.ADAPTER.isItemFrame(checkType))) {
            return overrideData;
        }
        return blockData;
    }

    private static void insertBrokenBlock(
            ConsumerWriteBatch preparedStmt,
            int batchCount,
            String user,
            Location location,
            CoreProtectPreLogEvent event,
            String blockKey,
            int fallbackType,
            int effectiveData,
            List<Object> meta,
            String blockData) throws Exception {
        if (!user.startsWith("#")) {
            String cacheId = location.getBlockX() + "." + location.getBlockY() + "." + location.getBlockZ() + "." + WorldUtils.getWorldId(location.getWorld().getName());
            CacheHandler.spreadCache.remove(cacheId);
        }
        int userId = UserStatement.getId(preparedStmt, event.getUser(), true);
        Location eventLocation = event.getLocation();
        int wid = WorldUtils.getWorldId(eventLocation.getWorld().getName());
        int time = (int) (System.currentTimeMillis() / 1000L);
        int x = eventLocation.getBlockX();
        int y = eventLocation.getBlockY();
        int z = eventLocation.getBlockZ();
        int internalType = !blockKey.isEmpty() ? MaterialUtils.getBlockId(blockKey, true) : fallbackType;
        CacheHandler.breakCache.put(x + "." + y + "." + z + "." + wid, new Object[] { time, event.getUser(), internalType });

        BlockStatement.insert(preparedStmt, batchCount, time, userId, wid, x, y, z, internalType, effectiveData, meta, blockData, LookupActions.BLOCK_BREAK, 0);
    }

}
