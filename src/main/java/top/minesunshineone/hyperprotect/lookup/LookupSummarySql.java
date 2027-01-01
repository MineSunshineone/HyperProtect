package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPlanner.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendCommonNonLocationPredicates;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendExtraTablePredicates;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendOriginalLocation;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendResolvedOrSubqueryEntitySpawnId;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverFrom;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverFromWithJoin;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverWhere;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendTableWhere;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.isDrivenByRollbackState;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.sourceTable;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.ItemTransactionActions;

/** Database-specific aggregation plans. */
final class LookupSummarySql {
    private LookupSummarySql() {}

    /**
     * PostgreSQL/TimescaleDB per-arm pre-aggregation for {@code hp_block} in {@code #summary}:
     * pushes {@code action IN (0, 1)} (or {@code action = 1} for {@code a:inv}) and aggregates
     * {@code GROUP BY "user", type} inside each table arm BEFORE {@code UNION ALL}, unlocking
     * TimescaleDB {@code Custom Scan (VectorAgg)} on compressed chunks with 0 disk spill.
     */
    static void appendPostgresSummaryBlockArm(SqlBuilder target, boolean needsUnionAll,
            FilterContext ctx, boolean forceBlockPlaceForInventory) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
            ctx.summaryMultipleArms = true;
        }
        String userColumn = ctx.type.getUserColumn();
        target.append("(SELECT ").append(userColumn).append(",type,");
        if (forceBlockPlaceForInventory) {
            target.append("COUNT(*)::bigint AS removed_amount,0::bigint AS placed_amount,-COUNT(*)::bigint AS net_amount,COUNT(*)::bigint AS group_rows");
        }
        else {
            target.append("COUNT(*) FILTER (WHERE action = 0)::bigint AS removed_amount,")
                    .append("COUNT(*) FILTER (WHERE action = 1)::bigint AS placed_amount,")
                    .append("(COUNT(*) FILTER (WHERE action = 1) - COUNT(*) FILTER (WHERE action = 0))::bigint AS net_amount,")
                    .append("COUNT(*)::bigint AS group_rows");
        }
        if (isDrivenByRollbackState("block", ctx)) {
            appendRollbackStateDriverFrom(target, "block", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            appendTableWhere(target, "block", ctx, forceBlockPlaceForInventory, false, true);
        }
        else {
            target.append(" FROM ").append(sourceTable("block", ctx)).append(" WHERE ");
            appendTableWhere(target, "block", ctx, forceBlockPlaceForInventory, false, false);
        }
        target.append(" GROUP BY ").append(userColumn).append(",type)");
    }

    private static String pgSummaryTxnSelectPrefix(FilterContext ctx) {
        String userColumn = ctx.type.getUserColumn();
        String positiveList = ctx.inventoryQuery ? "(0,3,4,10,12)" : "(1,3,4,10,12)";
        return "SELECT " + userColumn + ",type,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN CASE WHEN amount < 0 THEN -amount ELSE 0 END ELSE CASE WHEN amount > 0 THEN amount ELSE 0 END END), 0)::bigint AS removed_amount,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN CASE WHEN amount > 0 THEN amount ELSE 0 END ELSE CASE WHEN amount < 0 THEN -amount ELSE 0 END END), 0)::bigint AS placed_amount,"
                + "COALESCE(SUM(CASE WHEN action IN " + positiveList + " THEN amount ELSE -amount END), 0)::bigint AS net_amount,"
                + "COUNT(*)::bigint AS group_rows";
    }

    static void appendPostgresSummaryTxnArm(SqlBuilder target, boolean needsUnionAll,
            String baseTable, FilterContext ctx, boolean applyItemActionExclude) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
            ctx.summaryMultipleArms = true;
        }
        String userColumn = ctx.type.getUserColumn();
        target.append('(').append(pgSummaryTxnSelectPrefix(ctx));
        if (isDrivenByRollbackState(baseTable, ctx)) {
            appendRollbackStateDriverFrom(target, baseTable, ctx);
            appendRollbackStateDriverWhere(target, baseTable, ctx);
            appendTableWhere(target, baseTable, ctx, false, applyItemActionExclude, true);
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
            appendTableWhere(target, baseTable, ctx, false, applyItemActionExclude, false);
        }
        target.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type)")
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);
    }

    static void appendPostgresSummaryEntityContainerArm(SqlBuilder target, boolean needsUnionAll, FilterContext ctx) {
        boolean splitOnPostgres = ctx.entityContainerLocation && ctx.lookup
                && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
        if (!splitOnPostgres) {
            appendPostgresSummaryTxnArm(target, needsUnionAll, "entity_container", ctx, false);
            return;
        }
        String userColumn = ctx.type.getUserColumn();
        String selectPrefix = pgSummaryTxnSelectPrefix(ctx);
        boolean driven = isDrivenByRollbackState("entity_container", ctx);
        appendPostgresSummaryEntityContainerSpatialArm(target, needsUnionAll, ctx, selectPrefix, userColumn, driven);
        if (!driven && (!ctx.resolvedEntitySpawns.isResolved()
                || distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds()).length > ENTITY_ARM2_LATERAL_MAX_IDS)) {
            appendPostgresSummaryEntityContainerMovedCte(ctx, selectPrefix, userColumn);
            target.append(" UNION ALL (SELECT * FROM hp_ec_arm2_hits)");
            return;
        }
        appendPostgresSummaryEntityContainerMovedInline(target, ctx, selectPrefix, userColumn, driven);
    }

    private static void appendPostgresSummaryEntityContainerSpatialArm(SqlBuilder target, boolean needsUnionAll,
            FilterContext ctx, String selectPrefix, String userColumn, boolean driven) {
        // Arm 1: pure spatial pre-aggregated
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        ctx.summaryMultipleArms = true;
        target.append('(').append(selectPrefix);
        if (driven) {
            appendRollbackStateDriverFrom(target, "entity_container", ctx);
            appendRollbackStateDriverWhere(target, "entity_container", ctx);
            target.append(" AND ");
        }
        else {
            target.append(" FROM ").append(sourceTable("entity_container", ctx)).append(" WHERE ");
        }
        appendOriginalLocation(target, "entity_container", ctx);
        appendExtraTablePredicates(target, "entity_container", ctx, true);
        appendCommonNonLocationPredicates(target, "entity_container", ctx, false, false);
        appendPostgresSummaryTxnGroupBy(target, userColumn, true);
    }

    private static void appendPostgresSummaryEntityContainerMovedCte(FilterContext ctx, String selectPrefix,
            String userColumn) {
        // Arm 2: moved entities pre-aggregated inside MATERIALIZED CTE
        SqlBuilder cte = new SqlBuilder();
        cte.append(selectPrefix).append(" FROM ").append(sourceTable("entity_container", ctx));
        if (ctx.resolvedEntitySpawns.isResolved()) {
            cte.append(" e INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id WHERE ")
                    .addIntArray(distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds()));
        }
        else {
            ctx.needsCandidateCte = true;
            cte.append(" e INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid")
                    .append(" WHERE ");
        }
        appendPostgresSummaryEntityContainerMovedTail(cte, ctx, userColumn, false);
        ctx.addMaterializedCte("hp_ec_arm2_hits", cte.build());
    }

    private static void appendPostgresSummaryEntityContainerMovedInline(SqlBuilder target, FilterContext ctx,
            String selectPrefix, String userColumn, boolean driven) {
        target.append(" UNION ALL (").append(selectPrefix);
        if (driven) {
            appendDrivenSummaryEntityContainerMovedFromWhere(target, ctx);
        }
        else {
            target.append(" FROM ").append(sourceTable("entity_container", ctx)).append(" WHERE ");
            appendResolvedOrSubqueryEntitySpawnId(target, ctx);
        }
        target.append(" AND ");
        appendPostgresSummaryEntityContainerMovedTail(target, ctx, userColumn, true);
    }

    private static void appendDrivenSummaryEntityContainerMovedFromWhere(SqlBuilder target, FilterContext ctx) {
        if (!ctx.resolvedEntitySpawns.isResolved()) {
            ctx.needsCandidateCte = true;
            appendRollbackStateDriverFromWithJoin(target, "entity_container",
                    "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
            appendRollbackStateDriverWhere(target, "entity_container", ctx);
            return;
        }
        int[] spawnIds = distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds());
        if (spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
            appendRollbackStateDriverFromWithJoin(target, "entity_container",
                    "INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id", ctx);
            target.addIntArray(spawnIds);
            appendRollbackStateDriverWhere(target, "entity_container", ctx);
            return;
        }
        appendRollbackStateDriverFrom(target, "entity_container", ctx);
        appendRollbackStateDriverWhere(target, "entity_container", ctx);
        target.append(" AND ");
        appendResolvedOrSubqueryEntitySpawnId(target, ctx);
    }

    private static void appendPostgresSummaryEntityContainerMovedTail(SqlBuilder sb, FilterContext ctx,
            String userColumn, boolean closeParen) {
        sb.append("NOT (");
        appendOriginalLocation(sb, "entity_container", ctx);
        sb.append(')');
        appendExtraTablePredicates(sb, "entity_container", ctx, true);
        appendCommonNonLocationPredicates(sb, "entity_container", ctx, false, false);
        appendPostgresSummaryTxnGroupBy(sb, userColumn, closeParen);
    }

    private static void appendPostgresSummaryTxnGroupBy(SqlBuilder sb, String userColumn, boolean closeParen) {
        sb.append(" AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY ").append(userColumn).append(",type");
        if (closeParen) {
            sb.append(')');
        }
        sb.addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY);
    }

    static BoundSql buildPostgresSummarySql(BoundSql preAggregatedArmsSql, boolean multipleArms,
            boolean countGroups, boolean includeGroupCount, int limitOffset, int limitCount, DatabaseType type) {
        String userColumn = type.getUserColumn();
        SqlBuilder sb = new SqlBuilder();
        if (countGroups) {
            sb.append("SELECT COUNT(*) AS count FROM (");
        }
        else {
            String totalCount = includeGroupCount ? ",COUNT(*) OVER() AS total_count,SUM(group_rows) OVER() AS total_record_rows" : "";
            sb.append("SELECT ").append(userColumn).append(",type,removed_amount,placed_amount,net_amount AS amount")
                    .append(totalCount).append(" FROM (");
        }
        if (multipleArms) {
            sb.append("SELECT ").append(userColumn).append(",type,")
                    .append("SUM(removed_amount)::bigint AS removed_amount,")
                    .append("SUM(placed_amount)::bigint AS placed_amount,")
                    .append("SUM(net_amount)::bigint AS net_amount,")
                    .append("SUM(group_rows)::bigint AS group_rows FROM (")
                    .append(preAggregatedArmsSql)
                    .append(") summary_arms GROUP BY ").append(userColumn).append(",type) summary_groups");
        }
        else {
            sb.append(preAggregatedArmsSql).append(") summary_groups");
        }
        if (!countGroups) {
            sb.append(" ORDER BY ABS(net_amount) DESC,").append(userColumn).append(" ASC,type ASC");
            if (limitOffset > -1 && limitCount > -1) {
                sb.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
        }
        return sb.build();
    }

    static BoundSql buildSummarySql(BoundSql sourceSql, boolean inventoryQuery, boolean countGroups,
            boolean includeGroupCount, int limitOffset, int limitCount, DatabaseType type) {
        String userColumn = type.getUserColumn();
        int blockPositiveAction = inventoryQuery ? LookupActions.BLOCK_BREAK : LookupActions.BLOCK_PLACE;
        int transactionPositiveAction = inventoryQuery ? ItemTransactionActions.REMOVE : ItemTransactionActions.ADD;
        int[] positiveActions = new int[] {
                transactionPositiveAction,
                ItemTransactionActions.PICKUP,
                ItemTransactionActions.REMOVE_ENDER,
                ItemTransactionActions.CREATE,
                ItemTransactionActions.BUY
        };

        SqlBuilder sb = new SqlBuilder();
        if (countGroups) {
            sb.append("SELECT COUNT(*) AS count FROM (");
        }
        else {
            String totalCount = includeGroupCount ? ",COUNT(*) OVER() AS total_count,SUM(group_rows) OVER() AS total_record_rows" : "";
            sb.append("SELECT ").append(userColumn).append(",type,removed_amount,placed_amount,net_amount AS amount")
                    .append(totalCount).append(" FROM (");
        }
        sb.append("SELECT ").append(userColumn).append(",type,SUM(CASE WHEN delta<0 THEN -delta ELSE 0 END) AS removed_amount,")
                .append("SUM(CASE WHEN delta>0 THEN delta ELSE 0 END) AS placed_amount,SUM(delta) AS net_amount,COUNT(*) AS group_rows FROM (")
                .append("SELECT ").append(userColumn).append(",type,CASE WHEN amount=-1 THEN CASE WHEN action=? THEN 1 ELSE -1 END WHEN ")
                .addInt(blockPositiveAction);
        sb.appendIntList("action", positiveActions, false, type);
        sb.append(" THEN amount ELSE -amount END AS delta FROM (").append(sourceSql)
                .append(") summary_source WHERE ((amount=-1 AND action IN (?,?)) OR (amount<>-1 AND action BETWEEN ? AND ?))")
                .addInt(LookupActions.BLOCK_BREAK).addInt(LookupActions.BLOCK_PLACE)
                .addInt(ItemTransactionActions.REMOVE).addInt(ItemTransactionActions.BUY)
                .append(") summary_contributions GROUP BY ").append(userColumn).append(",type) summary_groups");

        if (!countGroups) {
            sb.append(" ORDER BY ABS(net_amount) DESC,").append(userColumn).append(" ASC,type ASC");
            if (limitOffset > -1 && limitCount > -1) {
                sb.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
        }
        return sb.build();
    }
}
