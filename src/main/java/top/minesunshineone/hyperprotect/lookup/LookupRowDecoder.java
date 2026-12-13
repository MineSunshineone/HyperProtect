package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPlanner.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.utility.DatabaseUtils;

/** Decode JDBC rows at the legacy lookup/replay boundary. */
public final class LookupRowDecoder {
    private LookupRowDecoder() {}

    public static Object[] readStandardLookupRow(ResultSet results, long eventTime, long resultId,
            List<Integer> actionList, List<Integer> invalidRollbackActions, boolean lookup, DatabaseType type) throws SQLException {
        Number resultTime = lookup ? (Number) Long.valueOf(eventTime) : Integer.valueOf(Math.toIntExact(eventTime));
        int resultData = 0;
        int resultAmount = -1;
        int resultTable = 0;
        int resultEntitySpawnId = 0;
        byte[] resultMeta = null;
        byte[] resultBlockData = null;
        int resultUserId = results.getInt("user");
        int resultAction = results.getInt("action");
        int resultRolledBack = readRolledBack(results, type);
        int resultType = results.getInt("type");
        int resultX = results.getInt("x");
        int resultY = results.getInt("y");
        int resultZ = results.getInt("z");
        int resultWorldId = results.getInt("wid");

        if ((lookup && actionList.isEmpty()) || actionList.contains(LookupActions.INTERACTION) || actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER) || actionList.contains(LookupActions.ITEM)) {
            resultData = results.getInt("data");
            resultAmount = results.getInt("amount");
            resultMeta = DatabaseUtils.getBytes(results, "metadata");
            resultTable = results.getInt("tbl");
            resultEntitySpawnId = results.getInt("entity_spawn_rowid");
        }
        else {
            resultData = results.getInt("data");
            resultMeta = DatabaseUtils.getBytes(results, "meta");
            resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
        }

        boolean valid = lookup || !invalidRollbackActions.contains(resultAction);
        if (!valid) {
            return null;
        }
        return new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, resultType, resultData, resultAction, resultRolledBack, resultWorldId, resultAmount, resultMeta, resultBlockData, resultTable, resultEntitySpawnId };
    }

    public static int readRolledBack(ResultSet results, DatabaseType type) throws SQLException {
        if (useRollbackStateTable(type)) {
            return results.getInt("effective_rolled_back");
        }
        return results.getInt("rolled_back");
    }
}
