package net.coreprotect.database;

import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import net.coreprotect.database.LookupRaw.BoundSql;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.utility.DatabaseUtils;

import top.minesunshineone.hyperprotect.lookup.LookupPlanner;
import top.minesunshineone.hyperprotect.lookup.LookupRowDecoder;
import top.minesunshineone.hyperprotect.rollback.RollbackReadBudget;
import top.minesunshineone.hyperprotect.rollback.RollbackRows;

/** Reads only the event identities captured by a prior rollback. Never widens a replay to a live lookup. */
final class SnapshotLookup {
    private SnapshotLookup() {}

    static List<Object[]> performSnapshotLookupRaw(Statement statement, List<Object> restrictList, Map<Object, Boolean> excludeList, List<Integer> actionList, EntityActionFilter entityActionFilter, boolean lookup, Integer entityContainerId, RollbackRowSnapshot snapshot) {
        List<Object[]> list = LookupRaw.replayRows(lookup, actionList);
        if (snapshot == null || snapshot.isEmpty()) {
            return list;
        }

        List<Integer> invalidRollbackActions = LookupRaw.buildInvalidRollbackActions(actionList, entityActionFilter);

        try (QueryGuard.Permit ignored = QueryGuard.acquire()) {
            DatabaseType type = LookupRaw.activeDatabaseType();
            TablePrefix prefix = TablePrefix.current();
            String rolledBackExpr = LookupRaw.useRollbackStateTable(type) ? "0 as rolled_back" : "rolled_back";
            if (actionList.contains(LookupActions.SIGN)) {
                return executeSignSnapshotLookup(statement, restrictList, excludeList, lookup, snapshot, rolledBackExpr, prefix, type, list);
            }
            if (LookupActions.isInventoryLookup(actionList)) {
                return executeInventorySnapshotLookup(statement, lookup, invalidRollbackActions, snapshot, rolledBackExpr, prefix, type, list);
            }
            if (actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER)) {
                return executeContainerSnapshotLookup(statement, actionList, entityContainerId, lookup, invalidRollbackActions, snapshot, rolledBackExpr, prefix, type, list);
            }
            if (actionList.contains(LookupActions.ITEM)) {
                return executeItemSnapshotLookup(statement, lookup, invalidRollbackActions, snapshot, rolledBackExpr, prefix, type, list);
            }
            return executeBlockSnapshotLookup(statement, lookup, invalidRollbackActions, snapshot, rolledBackExpr, prefix, type, list);
        }
        catch (RollbackReadBudget.Exceeded overBudget) {
            throw overBudget;
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
            return null;
        }
    }

    private static List<Object[]> executeSignSnapshotLookup(Statement statement, List<Object> restrictList,
            Map<Object, Boolean> excludeList, boolean lookup, RollbackRowSnapshot snapshot,
            String rolledBackExpr, TablePrefix prefix, DatabaseType type, List<Object[]> list) throws Exception {
        List<?> signIncludes = !lookup ? List.copyOf(restrictList) : List.of();
        List<?> signExcludes = !lookup ? List.copyOf(excludeList.keySet()) : List.of();
        String columns = "rowid as id,time," + type.getUserColumn()
                + ",wid,x,y,z,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8"
                + LookupPlanner.rolledBackExprForSign(rolledBackExpr, lookup);
        for (BoundSql query : SnapshotLookupSql.buildSnapshotQueries("sign", 0, columns, snapshot.signRows(),
                snapshot.hasTimeBounds(), snapshot.minTime(), snapshot.maxTime(), false, true, prefix, type)) {
            try (ResultSet results = query.executeClosingStatement(statement, !lookup)) {
                while (results.next()) {
                    Number resultTime = LookupRaw.toLookupTimeNumber(results.getLong("time"), lookup);
                    list.add(LookupRaw.decodeSignRow(results, resultTime, lookup, signIncludes, signExcludes, type));
                }
            }
        }
        sortSnapshotRows(list, false, type.isPostgreSQL());
        if (!lookup && !list.isEmpty()) {
            SignStatement.loadRollbackStates(statement, list);
        }
        return list;
    }

    private static List<Object[]> executeInventorySnapshotLookup(Statement statement, boolean lookup,
            List<Integer> invalidRollbackActions, RollbackRowSnapshot snapshot, String rolledBackExpr,
            TablePrefix prefix, DatabaseType type, List<Object[]> list) throws Exception {
        String userColumn = type.getUserColumn();
        boolean deferMeta = type.isPostgreSQL();
        boolean hasTimeBounds = snapshot.hasTimeBounds();
        long minTime = snapshot.minTime();
        long maxTime = snapshot.maxTime();
        String blockCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + snapshotMetaSelectExpr("meta", "metadata", deferMeta) + ",data,1 as amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
        String containerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + snapshotMetaSelectExpr("metadata", "metadata", deferMeta) + ",data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
        String entityContainerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + snapshotMetaSelectExpr("metadata", "metadata", deferMeta) + ",data,amount,action," + rolledBackExpr + ",entity_spawn_rowid";
        String itemCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + snapshotMetaSelectExpr("data", "metadata", deferMeta) + ",0 as data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
        querySnapshotBatches(statement, "block", InventorySources.BLOCK, blockCols, snapshot.blockRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        querySnapshotBatches(statement, "container", InventorySources.CONTAINER, containerCols, snapshot.containerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        querySnapshotBatches(statement, "entity_container", InventorySources.ENTITY_CONTAINER, entityContainerCols, snapshot.entityContainerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        querySnapshotBatches(statement, "item", InventorySources.ITEM, itemCols, snapshot.itemRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        sortSnapshotRows(list, true, true);
        return list;
    }

    private static List<Object[]> executeContainerSnapshotLookup(Statement statement, List<Integer> actionList,
            Integer entityContainerId, boolean lookup, List<Integer> invalidRollbackActions,
            RollbackRowSnapshot snapshot, String rolledBackExpr, TablePrefix prefix, DatabaseType type,
            List<Object[]> list) throws Exception {
        String userColumn = type.getUserColumn();
        boolean deferMeta = type.isPostgreSQL();
        boolean hasTimeBounds = snapshot.hasTimeBounds();
        long minTime = snapshot.minTime();
        long maxTime = snapshot.maxTime();
        String metaExpr = snapshotMetaSelectExpr("metadata", "metadata", deferMeta);
        if (entityContainerId == null) {
            String containerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + metaExpr + ",data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
            querySnapshotBatches(statement, "container", 0, containerCols, snapshot.containerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        }
        if (entityContainerId != null || actionList.contains(LookupActions.CONTAINER)) {
            String entityContainerCols = "rowid as id,time," + userColumn + ",wid,x,y,z,type," + metaExpr + ",data,amount,action," + rolledBackExpr + ",entity_spawn_rowid";
            querySnapshotBatches(statement, "entity_container", InventorySources.ENTITY_CONTAINER, entityContainerCols, snapshot.entityContainerRows(), hasTimeBounds, minTime, maxTime, true, lookup, invalidRollbackActions, prefix, type, list);
        }
        sortSnapshotRows(list, true, true);
        return list;
    }

    private static List<Object[]> executeItemSnapshotLookup(Statement statement, boolean lookup,
            List<Integer> invalidRollbackActions, RollbackRowSnapshot snapshot, String rolledBackExpr,
            TablePrefix prefix, DatabaseType type, List<Object[]> list) throws Exception {
        String itemCols = "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,type,"
                + snapshotMetaSelectExpr("data", "metadata", type.isPostgreSQL())
                + ",0 as data,amount,action," + rolledBackExpr + ",0 as entity_spawn_rowid";
        querySnapshotBatches(statement, "item", 0, itemCols, snapshot.itemRows(),
                snapshot.hasTimeBounds(), snapshot.minTime(), snapshot.maxTime(),
                true, lookup, invalidRollbackActions, prefix, type, list);
        sortSnapshotRows(list, false, type.isPostgreSQL());
        return list;
    }

    private static List<Object[]> executeBlockSnapshotLookup(Statement statement, boolean lookup,
            List<Integer> invalidRollbackActions, RollbackRowSnapshot snapshot, String rolledBackExpr,
            TablePrefix prefix, DatabaseType type, List<Object[]> list) throws Exception {
        String blockCols = "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,"
                + snapshotMetaSelectExpr("meta", "meta", type.isPostgreSQL())
                + ",blockdata," + rolledBackExpr;
        querySnapshotBatches(statement, "block", 0, blockCols, snapshot.blockRows(),
                snapshot.hasTimeBounds(), snapshot.minTime(), snapshot.maxTime(),
                false, lookup, invalidRollbackActions, prefix, type, list);
        sortSnapshotRows(list, false, type.isPostgreSQL());
        return list;
    }

    private static String snapshotMetaSelectExpr(String rawColumn, String aliasColumn, boolean deferMeta) {
        if (deferMeta) {
            return "meta_id," + rawColumn + " as raw_metadata";
        }
        return rawColumn.equals(aliasColumn) ? rawColumn : (rawColumn + " as " + aliasColumn);
    }

    private static void querySnapshotBatches(Statement statement, String baseTable, int tblValue, String columns,
            RollbackRowSnapshot.TableRows rows, boolean hasTimeBounds, long minTime, long maxTime, boolean hasTbl,
            boolean lookup, List<Integer> invalidRollbackActions, TablePrefix prefix, DatabaseType type,
            List<Object[]> out) throws Exception {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (BoundSql query : SnapshotLookupSql.buildSnapshotQueries(baseTable, tblValue, columns, rows,
                hasTimeBounds, minTime, maxTime, hasTbl, false, prefix, type)) {
            try (ResultSet results = query.executeClosingStatement(statement, !lookup)) {
                while (results.next()) {
                    long eventTime = results.getLong("time");
                    Number resultTime = LookupRaw.toLookupTimeNumber(eventTime, lookup);
                    long resultId = results.getLong("id");
                    int resultUserId = results.getInt("user");
                    int resultAction = results.getInt("action");
                    int resultRolledBack = LookupRowDecoder.readRolledBack(results, type);
                    int resultType = results.getInt("type");
                    int resultX = results.getInt("x");
                    int resultY = results.getInt("y");
                    int resultZ = results.getInt("z");
                    int resultWorldId = results.getInt("wid");
                    int resultData = results.getInt("data");
                    int resultAmount = -1;
                    int resultTable = 0;
                    int resultEntitySpawnId = 0;
                    byte[] resultMeta = null;
                    byte[] resultBlockData = null;
                    if (hasTbl) {
                        resultAmount = results.getInt("amount");
                        resultMeta = DatabaseUtils.getBytes(results, "metadata");
                        resultTable = results.getInt("tbl");
                        resultEntitySpawnId = results.getInt("entity_spawn_rowid");
                    }
                    else {
                        resultMeta = DatabaseUtils.getBytes(results, "meta");
                        resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
                    }
                    if (!lookup && invalidRollbackActions.contains(resultAction)) {
                        continue;
                    }
                    out.add(new Object[] { resultId, resultTime, resultUserId, resultX, resultY, resultZ, resultType, resultData, resultAction, resultRolledBack, resultWorldId, resultAmount, resultMeta, resultBlockData, resultTable, resultEntitySpawnId });
                }
            }
        }
    }

    private static void sortSnapshotRows(List<Object[]> rows, boolean multiTable, boolean orderByTime) {
        if (rows.size() <= 1) {
            return;
        }
        if (rows instanceof RollbackRows paged) {
            paged.sortSnapshot(multiTable, orderByTime);
            return;
        }
        rows.sort((first, second) -> {
            if (multiTable || orderByTime) {
                int timeCmp = Long.compare(((Number) second[1]).longValue(), ((Number) first[1]).longValue());
                if (timeCmp != 0) {
                    return timeCmp;
                }
                if (multiTable) {
                    int tblCmp = Integer.compare(((Number) second[14]).intValue(), ((Number) first[14]).intValue());
                    if (tblCmp != 0) {
                        return tblCmp;
                    }
                }
            }
            return Long.compare(((Number) second[0]).longValue(), ((Number) first[0]).longValue());
        });
    }
}
