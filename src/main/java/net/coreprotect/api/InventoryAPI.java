package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.coreprotect.api.result.InventoryResult;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for normalized player inventory transaction lookups. Tracked entity-container rows match their original or persisted
 * current/final location and expose the persisted current/final location as container-source results.
 */
public class InventoryAPI {

    private InventoryAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<InventoryResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            short[] rollbackTableIds = resolveRollbackTableIds(selected);
            LookupFilter activeFilter = filter.tightenForRollback(connection, rollbackTableIds, true, prefix, type);
            if (activeFilter == null) {
                return;
            }
            LookupRaw.BoundSql bound = buildInventoryLookupQuery(activeFilter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseInventoryResult(connection, results, type));
                }
            }
        });
    }

    private static short[] resolveRollbackTableIds(LookupOptions selected) {
        List<InventoryAction> actions = selected.getInventoryActions();
        if (actions.isEmpty()) {
            return new short[] {
                    LookupRaw.ROLLBACK_TABLE_BLOCK,
                    LookupRaw.ROLLBACK_TABLE_CONTAINER,
                    LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER,
                    LookupRaw.ROLLBACK_TABLE_ITEM
            };
        }
        boolean includeBlock = false;
        boolean includeContainer = false;
        boolean includeItem = false;
        for (InventoryAction action : actions) {
            if (action.sourceId() == InventorySources.BLOCK) {
                includeBlock = true;
            }
            else if (action.sourceId() == InventorySources.CONTAINER) {
                includeContainer = true;
            }
            else if (action.sourceId() == InventorySources.ITEM) {
                includeItem = true;
            }
        }
        List<Short> ids = new ArrayList<>(4);
        if (includeBlock) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_BLOCK));
        }
        if (includeContainer) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_CONTAINER));
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER));
        }
        if (includeItem) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_ITEM));
        }
        short[] result = new short[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            result[i] = ids.get(i).shortValue();
        }
        return result;
    }

    public static LookupRaw.BoundSql buildInventoryLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildInventoryLookupQuery(filter, selected, prefix, type);
    }

    private record InventorySourceSelection(boolean includeBlock, boolean includeContainer, boolean includeItem,
            int[] containerActions, int[] itemActions) {
    }

    private record InventoryQueryContext(LookupFilter filter, TablePrefix prefix, DatabaseType type, boolean isPg,
            boolean useRs, String userColumn, long armLimit) {
    }

    private record PlainArmSpec(String table, String plainCols, String drivenCols, boolean inventoryBlock,
            boolean fixedBlockPlaceAction, int[] actionFilter) {
    }

    static LookupRaw.BoundSql buildInventoryLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        boolean isPg = resolvedType.isPostgreSQL();
        boolean useRs = LookupRaw.useRollbackStateTable(resolvedType);
        String userColumn = resolvedType.getUserColumn();
        InventoryQueryContext qctx = new InventoryQueryContext(filter, prefix, resolvedType, isPg, useRs, userColumn,
                filter.armLimit());
        InventorySourceSelection sources = resolveSourceSelection(selected);

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT * FROM (");
        boolean hasArm = false;
        LookupRaw.BoundSql ecArmBCte = null;

        if (sources.includeBlock()) {
            PlainArmSpec blockSpec = new PlainArmSpec(
                    "block",
                    inventoryPlainSelectCols(InventorySources.BLOCK, "", userColumn, isPg, useRs, "1 AS amount",
                            "meta", LookupRaw.ROLLBACK_TABLE_BLOCK),
                    inventoryPlainSelectCols(InventorySources.BLOCK, "e", userColumn, isPg, useRs, "1 AS amount",
                            "meta", LookupRaw.ROLLBACK_TABLE_BLOCK),
                    true, true, new int[0]);
            appendPlainInventoryArm(sb, false, qctx, blockSpec);
            hasArm = true;
        }

        if (sources.includeContainer()) {
            PlainArmSpec containerSpec = new PlainArmSpec(
                    "container",
                    inventoryPlainSelectCols(InventorySources.CONTAINER, "", userColumn, isPg, useRs, "amount",
                            "metadata", LookupRaw.ROLLBACK_TABLE_CONTAINER),
                    inventoryPlainSelectCols(InventorySources.CONTAINER, "e", userColumn, isPg, useRs, "e.amount",
                            "metadata", LookupRaw.ROLLBACK_TABLE_CONTAINER),
                    false, false, sources.containerActions());
            appendPlainInventoryArm(sb, hasArm, qctx, containerSpec);
            hasArm = true;
            ecArmBCte = appendEntityContainerArms(sb, qctx, sources.containerActions());
        }

        if (sources.includeItem()) {
            PlainArmSpec itemSpec = new PlainArmSpec(
                    "item",
                    inventoryItemSelectCols("", userColumn, isPg, useRs),
                    inventoryItemSelectCols("e", userColumn, isPg, useRs),
                    false, false, sources.itemActions());
            appendPlainInventoryArm(sb, hasArm, qctx, itemSpec);
        }

        sb.append(") AS inventory_lookup ORDER BY time DESC, source DESC, id DESC");
        filter.appendLimit(sb);

        LookupRaw.BoundSql wrapped = LookupFilter.wrapDeferredPgJoins(sb.build(), LookupFilter.MULTI_TABLE_RS_ID, true,
                "metadata", "raw_metadata", "q.time DESC, q.source DESC, q.id DESC", prefix, resolvedType);
        return ecArmBCte != null ? LookupFilter.prependMaterializedCte(wrapped, "hp_inv_ec_arm2_hits", ecArmBCte) : wrapped;
    }

    private static InventorySourceSelection resolveSourceSelection(LookupOptions selected) {
        List<InventoryAction> actions = selected.getInventoryActions();
        if (actions.isEmpty()) {
            return new InventorySourceSelection(true, true, true, new int[0], new int[0]);
        }
        boolean includeBlock = false;
        Set<Integer> containerActions = new LinkedHashSet<>();
        Set<Integer> itemActions = new LinkedHashSet<>();
        for (InventoryAction action : actions) {
            if (action.sourceId() == InventorySources.BLOCK) {
                includeBlock = true;
            }
            else if (action.sourceId() == InventorySources.CONTAINER) {
                containerActions.add(Integer.valueOf(action.id()));
            }
            else if (action.sourceId() == InventorySources.ITEM) {
                itemActions.add(Integer.valueOf(action.id()));
            }
        }
        return new InventorySourceSelection(includeBlock, !containerActions.isEmpty(), !itemActions.isEmpty(),
                toIntArray(containerActions), toIntArray(itemActions));
    }

    private static void appendPlainInventoryArm(LookupRaw.SqlBuilder sb, boolean prependUnion,
            InventoryQueryContext qctx, PlainArmSpec spec) {
        if (prependUnion) {
            sb.append(" UNION ALL ");
        }
        LookupFilter filter = qctx.filter();
        DatabaseType resolvedType = qctx.type();
        TablePrefix prefix = qctx.prefix();
        String table = spec.table();
        boolean driven = filter.isDrivenByRollbackState(table, resolvedType);
        boolean gridLateral = !driven && filter.isGridLateralEligible(table, resolvedType, false, false);
        LookupFilter.KeyLateralSpec keyLateral = (!driven && !gridLateral)
                ? filter.resolveKeyLateral(table, resolvedType, false, spec.inventoryBlock(), null, false)
                : null;

        sb.append('(');
        if (driven) {
            filter.appendRollbackStateDriverOpen(sb, spec.drivenCols(), table, "e", null, true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "e", spec.inventoryBlock(), resolvedType, false);
            appendPlainArmActionFilter(sb, "e", spec, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(qctx.armLimit());
        }
        else if (gridLateral) {
            filter.appendGridLateralOpen(sb, spec.plainCols(), filter.baseTable(table, "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, table, "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", spec.inventoryBlock(), resolvedType, false);
            appendPlainArmActionFilter(sb, "", spec, resolvedType);
            filter.appendLateralClose(sb, "", true);
            sb.append(')');
        }
        else if (keyLateral != null) {
            filter.appendKeyLateralOpen(sb, keyLateral, spec.plainCols(), filter.baseTable(table, "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, table, "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", spec.inventoryBlock(), resolvedType, !keyLateral.isUserKey());
            appendPlainArmActionFilter(sb, "", spec, resolvedType);
            filter.appendLateralClose(sb, "", true);
            sb.append(')');
        }
        else {
            sb.append("SELECT ").append(spec.plainCols()).append(" FROM ").append(filter.baseTable(table, "", prefix)).append(' ');
            filter.appendWhere(sb, table, "", resolvedType);
            filter.appendRollbackWhere(sb, table, "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", spec.inventoryBlock(), resolvedType, false);
            appendPlainArmActionFilter(sb, "", spec, resolvedType);
            sb.append(" ORDER BY time DESC, rowid DESC LIMIT ?)").addLong(qctx.armLimit());
        }
    }

    private static void appendPlainArmActionFilter(LookupRaw.SqlBuilder sb, String alias, PlainArmSpec spec,
            DatabaseType resolvedType) {
        if (spec.fixedBlockPlaceAction()) {
            String qualifier = alias.isEmpty() ? "" : alias + ".";
            sb.append(" AND ").append(qualifier).append("action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
        }
        else if (spec.actionFilter().length > 0) {
            LookupFilter.appendActionWhere(sb, alias, spec.actionFilter(), resolvedType);
        }
    }

    private static LookupRaw.BoundSql appendEntityContainerArms(LookupRaw.SqlBuilder sb, InventoryQueryContext qctx,
            int[] containerActionArr) {
        String entityCols = inventoryEntityContainerSelectCols(qctx.userColumn(), qctx.isPg(), qctx.useRs());
        boolean ecDriven = qctx.filter().isDrivenByRollbackState("entity_container", qctx.type());
        appendEntityContainerOriginalArm(sb, qctx, entityCols, ecDriven, containerActionArr);
        return appendEntityContainerCurrentArm(sb, qctx, entityCols, ecDriven, containerActionArr);
    }

    private static void appendEntityContainerOriginalArm(LookupRaw.SqlBuilder sb, InventoryQueryContext qctx,
            String entityCols, boolean ecDriven, int[] containerActionArr) {
        LookupFilter filter = qctx.filter();
        TablePrefix prefix = qctx.prefix();
        DatabaseType resolvedType = qctx.type();
        String entitySpawnJoin = "INNER JOIN " + prefix.table("entity_spawn")
                + " spawn_rows ON spawn_rows.rowid = entity_rows.entity_spawn_rowid";
        boolean ecGridLateral = !ecDriven && filter.isGridLateralEligible("entity_container", resolvedType, false, false);
        LookupFilter.KeyLateralSpec ecKeyLateral = (!ecDriven && !ecGridLateral)
                ? filter.resolveKeyLateral("entity_container", resolvedType, false, false, null, false)
                : null;

        sb.append(" UNION ALL (");
        if (ecDriven) {
            filter.appendRollbackStateDriverOpen(sb, entityCols, "entity_container", "entity_rows", entitySpawnJoin,
                    true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(qctx.armLimit());
        }
        else if (ecGridLateral) {
            filter.appendGridLateralOpen(sb, entityCols,
                    filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                    "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else if (ecKeyLateral != null) {
            filter.appendKeyLateralOpen(sb, ecKeyLateral, entityCols,
                    filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                    "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, !ecKeyLateral.isUserKey());
            LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else {
            sb.append("SELECT ").append(entityCols).append(" FROM ")
                    .append(filter.baseTable("entity_container", "entity_rows", prefix))
                    .append(' ').append(entitySpawnJoin).append(' ');
            filter.appendEntityContainerOriginalWhere(sb, "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
            sb.append(" ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?)").addLong(qctx.armLimit());
        }
    }

    private static LookupRaw.BoundSql appendEntityContainerCurrentArm(LookupRaw.SqlBuilder sb,
            InventoryQueryContext qctx, String entityCols, boolean ecDriven, int[] containerActionArr) {
        LookupFilter filter = qctx.filter();
        if (!filter.hasWorldFilter()) {
            return null;
        }
        TablePrefix prefix = qctx.prefix();
        DatabaseType resolvedType = qctx.type();
        if (qctx.isPg()) {
            LookupRaw.SqlBuilder cte = new LookupRaw.SqlBuilder();
            cte.append("SELECT ").append(entityCols).append(" FROM ")
                    .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                    .append(filter.baseTable("entity_container", "entity_rows", prefix))
                    .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid");
            if (ecDriven) {
                filter.appendRollbackStateJoinClause(cte, "entity_container", "entity_rows", true, prefix, resolvedType);
            }
            cte.append(' ');
            filter.appendEntityContainerCurrentWhere(cte, "entity_rows", "spawn_rows", resolvedType);
            if (ecDriven) {
                filter.appendRollbackStateEventTimeBounds(cte);
            }
            else {
                filter.appendRollbackWhere(cte, "entity_container", "entity_rows", true, prefix, resolvedType);
            }
            filter.appendMaterialWhere(cte, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(cte, "entity_rows", containerActionArr, resolvedType);
            sb.append(" UNION ALL (SELECT * FROM hp_inv_ec_arm2_hits ORDER BY time DESC, id DESC LIMIT ?)")
                    .addLong(qctx.armLimit());
            return cte.build();
        }
        sb.append(" UNION ALL (SELECT ").append(entityCols).append(" FROM ")
                .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                .append(filter.baseTable("entity_container", "entity_rows", prefix))
                .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid ");
        filter.appendEntityContainerCurrentWhere(sb, "entity_rows", "spawn_rows", resolvedType);
        filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
        filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
        LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
        sb.append(" ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?)").addLong(qctx.armLimit());
        return null;
    }

    private static String inventoryPlainSelectCols(int sourceId, String alias, String userColumn, boolean isPg,
            boolean useRs, String amountExpr, String metaColumn, short rollbackTableId) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringBuilder cols = new StringBuilder();
        cols.append(sourceId).append(" AS source,").append(q).append("rowid AS id,").append(q).append("time,")
                .append(q).append(userColumn).append(',').append(q).append("wid,").append(q).append("x,")
                .append(q).append("y,").append(q).append("z,").append(q).append("type,").append(q).append("data,")
                .append(amountExpr).append(',');
        if (isPg) {
            cols.append(q).append("meta_id,").append(q).append(metaColumn).append(" AS raw_metadata,")
                    .append(q).append("action,").append(useRs ? "0 AS rolled_back," : q + "rolled_back,")
                    .append(rollbackTableId).append("::smallint AS rs_table_id");
        }
        else {
            String metaSelect = "metadata".equals(metaColumn) ? q + "metadata" : q + metaColumn + " AS metadata";
            cols.append(metaSelect).append(',').append(q).append("action,").append(q).append("rolled_back");
        }
        return cols.toString();
    }

    private static String inventoryEntityContainerSelectCols(String userColumn, boolean isPg, boolean useRs) {
        StringBuilder cols = new StringBuilder();
        cols.append(InventorySources.ENTITY_CONTAINER)
                .append(" AS source,entity_rows.rowid AS id,entity_rows.time,entity_rows.").append(userColumn)
                .append(",spawn_rows.current_wid AS wid,spawn_rows.x,spawn_rows.y,spawn_rows.z,entity_rows.type,entity_rows.data,entity_rows.amount,");
        if (isPg) {
            cols.append("entity_rows.meta_id,entity_rows.metadata AS raw_metadata,entity_rows.action,")
                    .append(useRs ? "0 AS rolled_back," : "entity_rows.rolled_back,")
                    .append(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER).append("::smallint AS rs_table_id");
        }
        else {
            cols.append("entity_rows.metadata,entity_rows.action,entity_rows.rolled_back");
        }
        return cols.toString();
    }

    private static String inventoryItemSelectCols(String alias, String userColumn, boolean isPg, boolean useRs) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringBuilder cols = new StringBuilder();
        cols.append(InventorySources.ITEM).append(" AS source,").append(q).append("rowid AS id,").append(q).append("time,")
                .append(q).append(userColumn).append(',').append(q).append("wid,").append(q).append("x,")
                .append(q).append("y,").append(q).append("z,").append(q).append("type,0 AS data,").append(q).append("amount,");
        if (isPg) {
            cols.append(q).append("meta_id,").append(q).append("data AS raw_metadata,")
                    .append(q).append("action,").append(useRs ? "0 AS rolled_back," : q + "rolled_back,")
                    .append(LookupRaw.ROLLBACK_TABLE_ITEM).append("::smallint AS rs_table_id");
        }
        else {
            cols.append(q).append("data AS metadata,").append(q).append("action,").append(q).append("rolled_back");
        }
        return cols.toString();
    }

    private static int[] toIntArray(Set<Integer> values) {
        if (values.isEmpty()) {
            return new int[0];
        }
        int[] result = new int[values.size()];
        int idx = 0;
        for (Integer value : values) {
            result[idx++] = value.intValue();
        }
        return result;
    }

    private static InventoryResult parseInventoryResult(Connection connection, ResultSet results, DatabaseType type) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        int source = results.getInt("source");
        if (source == InventorySources.ENTITY_CONTAINER) {
            source = InventorySources.CONTAINER;
        }

        return new InventoryResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                (int) Math.floor(results.getDouble("x")), (int) Math.floor(results.getDouble("y")), (int) Math.floor(results.getDouble("z")),
                results.getInt("type"), results.getInt("data"), results.getInt("amount"), DatabaseUtils.getBytes(results, "metadata"),
                results.getInt("action"), LookupFilter.readRolledBack(results, type), source
        );
    }
}
