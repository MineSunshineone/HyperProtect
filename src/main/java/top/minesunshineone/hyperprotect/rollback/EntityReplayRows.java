package top.minesunshineone.hyperprotect.rollback;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

/** Compatibility decoder for persisted replay rows; keep region scheduling independent of field positions. */
public final class EntityReplayRows {
    private EntityReplayRows() {}

    public static boolean isEligible(Object[] row, int rollbackType) {
        return isEligible(row, rollbackType, false);
    }

    private static boolean isEligible(Object[] row, int rollbackType, boolean inventoryRollback) {
        int rolledBack = MaterialUtils.rolledBack((Integer) row[9], inventoryRollback);
        return (rollbackType == 0 && rolledBack == 0) || (rollbackType == 1 && rolledBack == 1);
    }

    public static Map<Integer, List<Object[]>> groupContainerRows(List<Object[]> rows, int rollbackType, boolean inventoryRollback) {
        Map<Integer, List<Object[]>> result = new HashMap<>();
        for (Object[] row : rows) {
            if (row.length <= 15 || !(row[15] instanceof Integer) || (Integer) row[15] <= 0 || !isEligible(row, rollbackType, inventoryRollback)) {
                continue;
            }
            result.computeIfAbsent((Integer) row[15], key -> new ArrayList<>()).add(row);
        }
        if (rollbackType == 1) {
            for (List<Object[]> transactions : result.values()) {
                Collections.reverse(transactions);
            }
        }
        return result;
    }

    public static long rowTime(Object[] row) {
        return row != null && row.length > 1 && row[1] instanceof Number ? ((Number) row[1]).longValue() : -1L;
    }

    public static byte[] serializeKillState(List<Object> killData) {
        if (killData.size() <= 2 || !(killData.get(2) instanceof List<?>)) {
            return null;
        }

        @SuppressWarnings("unchecked")
        List<Object> state = (List<Object>) killData.get(2);
        return EntityStatement.serializeData(state);
    }

    public static Location getRowLocation(Object[] row) {
        World world = Bukkit.getWorld(WorldUtils.getWorldName((Integer) row[10]));
        return world == null ? null : new Location(world, (Integer) row[3], (Integer) row[4], (Integer) row[5]);
    }
}
