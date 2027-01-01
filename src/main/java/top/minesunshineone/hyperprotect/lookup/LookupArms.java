package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPlanner.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendCommonNonLocationPredicates;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendEntityActionClause;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendEntitySpawnDatabaseLocation;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendExtraTablePredicates;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendOriginalLocation;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendResolvedOrSubqueryBlockSpawn;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendResolvedOrSubqueryEntitySpawnId;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverFrom;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverFromWithJoin;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendRollbackStateDriverWhere;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.appendTableWhere;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.isDrivenByRollbackState;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.placedEntityTypeIdArray;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.sourceTable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.LookupRollbackState;

/** Per-table SELECT arms, bounded lateral probes and UNION assembly. */
final class LookupArms {
    private LookupArms() {}

    static void appendSingleSelectFromAndWhere(SqlBuilder target, int tblValue, String cols,
            String baseTable, String indexHint, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude) {
        target.append("SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        if (isDrivenByRollbackState(baseTable, ctx)) {
            if ("entity_container".equals(baseTable) && ctx.entityContainerLocation && !ctx.lookup
                    && !ctx.resolvedEntitySpawns.isResolved()) {
                ctx.needsCandidateCte = true;
                appendRollbackStateDriverFromWithJoin(target, baseTable,
                        "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                appendExtraTablePredicates(target, baseTable, ctx, true);
                appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
            }
            else {
                appendRollbackStateDriverFrom(target, baseTable, ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                appendTableWhere(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, true);
            }
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(' ').append(indexHint).append("WHERE ");
            appendTableWhere(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, false);
        }
    }

    static BoundSql prependNearCandidateCte(BoundSql query, FilterContext ctx) {
        if (!ctx.needsCandidateCte && ctx.materializedCtes.isEmpty()) {
            return query;
        }
        SqlBuilder with = new SqlBuilder();
        boolean first = true;
        if (ctx.needsCandidateCte) {
            with.append("WITH hp_near_candidates AS MATERIALIZED (SELECT rowid AS nc_rowid,block_rowid AS nc_block_rowid FROM ")
                    .append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
            appendEntitySpawnDatabaseLocation(with, ctx);
            with.append("))");
            first = false;
        }
        for (NamedCte cte : ctx.materializedCtes) {
            with.append(first ? "WITH " : ", ");
            with.append(cte.name()).append(" AS MATERIALIZED (").append(cte.query()).append(')');
            first = false;
        }
        with.append(' ').append(query);
        return with.build();
    }

    static boolean isSingleOrMultiCellGridLookup(FilterContext ctx) {
        if (!ctx.type.isPostgreSQL() || !ctx.lookup || ctx.count || ctx.summary
                || !ctx.restrictWorld || ctx.locationWorldId <= 0 || ctx.radius == null) {
            return false;
        }
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        long spanGx = (long) maxGx - (long) minGx + 1L;
        long spanGz = (long) maxGz - (long) minGz + 1L;
        return spanGx >= 1L && spanGz >= 1L
                && spanGx <= GRID_LATERAL_MAX_CELLS
                && spanGz <= GRID_LATERAL_MAX_CELLS
                && spanGx * spanGz <= GRID_LATERAL_MAX_CELLS;
    }

    private static boolean isMultiCellGridLookup(FilterContext ctx) {
        if (!isSingleOrMultiCellGridLookup(ctx)) {
            return false;
        }
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        long spanGx = (long) maxGx - (long) minGx + 1L;
        long spanGz = (long) maxGz - (long) minGz + 1L;
        return spanGx * spanGz > 1L;
    }

    private static boolean isRareBlockAction(int action) {
        return action == LookupActions.INTERACTION
                || action == LookupActions.ENTITY_KILL
                || action == LookupActions.ENTITY_SPAWN;
    }

    private static boolean targetsOnlyRareBlockActions(FilterContext ctx) {
        if (!ctx.validAction || !ctx.standardActionLookup || ctx.resolvedActions.length == 0) {
            return false;
        }
        for (int action : ctx.resolvedActions) {
            if (!isRareBlockAction(action)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasSelectiveLeadingIndexFilter(FilterContext ctx) {
        return ctx.includedUserIds.length > 0
                || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0
                || ctx.includeEntityArr.length > 0
                || targetsOnlyRareBlockActions(ctx);
    }

    static boolean isGridTableLateralEligible(String baseTable, FilterContext ctx, long armLimit) {
        return armLimit > 0L
                && isMultiCellGridLookup(ctx)
                && supportsGridPruning(ctx.type, baseTable)
                && !isDrivenByRollbackState(baseTable, ctx)
                && !hasSelectiveLeadingIndexFilter(ctx)
                && !("entity_container".equals(baseTable) && ctx.entityContainerId != null);
    }

    static LateralKeySpec resolveMultiKeyLateralSpec(String baseTable, FilterContext ctx, long armLimit) {
        if (!isPostgresNonSpatialPagedLookup(ctx, armLimit) || isBlockedFromMultiKeyLateral(baseTable, ctx)) {
            return null;
        }
        LateralKeySpec userSpec = resolveMultiUserLateralSpec(ctx);
        if (userSpec != null) {
            return userSpec;
        }
        return resolveMultiTypeLateralSpec(baseTable, ctx);
    }

    private static boolean isPostgresNonSpatialPagedLookup(FilterContext ctx, long armLimit) {
        return ctx.type.isPostgreSQL()
                && ctx.lookup
                && !ctx.count
                && !ctx.summary
                && ctx.radius == null
                && armLimit > 0L;
    }

    private static boolean isBlockedFromMultiKeyLateral(String baseTable, FilterContext ctx) {
        if (isDrivenByRollbackState(baseTable, ctx) || ctx.usernameLookup || targetsOnlyRareBlockActions(ctx)) {
            return true;
        }
        if ("entity_container".equals(baseTable) && ctx.entityContainerId != null) {
            return true;
        }
        return ctx.actionList.contains(LookupActions.INSPECT_CONTAINER)
                && ctx.entityContainerId == null
                && ctx.sourceBounds != null;
    }

    private static LateralKeySpec resolveMultiUserLateralSpec(FilterContext ctx) {
        if (ctx.includedUserIds.length < 2 || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0 || ctx.includeEntityArr.length > 0) {
            return null;
        }
        int[] distinctUsers = distinctInts(ctx.includedUserIds);
        if (distinctUsers.length >= 2 && distinctUsers.length <= MULTI_KEY_LATERAL_MAX_VALUES) {
            return new LateralKeySpec(LateralKeyMode.USER, ctx.type.getUserColumn(), distinctUsers);
        }
        return null;
    }

    private static LateralKeySpec resolveMultiTypeLateralSpec(String baseTable, FilterContext ctx) {
        if (ctx.includedUserIds.length > 0 || !ctx.restrictTypes || !supportsGridPruning(ctx.type, baseTable)) {
            return null;
        }
        int[] candidateTypes = resolveLateralCandidateTypes(baseTable, ctx);
        if (candidateTypes.length >= 2 && candidateTypes.length <= MULTI_KEY_LATERAL_MAX_VALUES) {
            return new LateralKeySpec(LateralKeyMode.TYPE, "type", candidateTypes);
        }
        return null;
    }

    private static int[] resolveLateralCandidateTypes(String baseTable, FilterContext ctx) {
        if (!"block".equals(baseTable)) {
            return distinctInts(ctx.includeBlockArr);
        }
        if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length > 0) {
            return unionIntArrays(ctx.includeBlockArr, ctx.includeEntityArr);
        }
        if (ctx.includeBlockArr.length > 0) {
            return distinctInts(ctx.includeBlockArr);
        }
        return distinctInts(ctx.includeEntityArr);
    }

    static void appendLateralKeyArm(SqlBuilder target, int tblValue, String innerCols, String baseTable,
            FilterContext ctx, LateralKeySpec keySpec, long armLimit, boolean forceBlockPlaceForInventory,
            boolean applyItemActionExclude, boolean unionCursorMode, boolean appendOuterOrderLimit) {
        target.append("SELECT ").append(Integer.toString(tblValue))
                .append(" as tbl,t.* FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(keySpec.values())
                .append(innerCols).append(" FROM ").append(sourceTable(baseTable, ctx))
                .append(" WHERE ").append(keySpec.column()).append(" = k.v");
        if (ctx.restrictWorld) {
            target.append(" AND ");
            appendOriginalLocation(target, baseTable, ctx);
        }
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, keySpec.mode(), false);
        if (ctx.cursor != null && !ctx.count && !ctx.summary) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, tblValue, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        target.append(" ORDER BY time DESC, rowid DESC LIMIT ?) AS t").addLong(armLimit);
        if (appendOuterOrderLimit) {
            target.append(" ORDER BY t.time DESC, t.id DESC LIMIT ?").addLong(armLimit);
        }
    }

    static List<BoundSql> resolveMultiRareActionClauses(FilterContext ctx, long armLimit) {
        if (!isEligibleForMultiRareActionUnion(ctx, armLimit)) {
            return Collections.emptyList();
        }
        List<BoundSql> clauses = ctx.entityActionFilter == EntityActionFilter.DEFAULT
                ? buildDefaultRareActionClauses(ctx.resolvedActions)
                : buildFilteredRareActionClauses(ctx);
        return clauses.size() >= 2 ? clauses : Collections.emptyList();
    }

    private static boolean isEligibleForMultiRareActionUnion(FilterContext ctx, long armLimit) {
        if (!isPostgresNonSpatialPagedLookup(ctx, armLimit) || isDrivenByRollbackState("block", ctx)) {
            return false;
        }
        if (ctx.includedUserIds.length > 0 || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0 || ctx.includeEntityArr.length > 0) {
            return false;
        }
        return ctx.validAction && ctx.standardActionLookup;
    }

    private static List<BoundSql> buildDefaultRareActionClauses(int[] resolvedActions) {
        boolean hasInteraction = false;
        boolean hasKill = false;
        boolean hasSpawn = false;
        for (int act : resolvedActions) {
            if (act == LookupActions.INTERACTION) {
                hasInteraction = true;
            }
            else if (act == LookupActions.ENTITY_KILL) {
                hasKill = true;
            }
            else if (act == LookupActions.ENTITY_SPAWN) {
                hasSpawn = true;
            }
            else {
                return Collections.emptyList();
            }
        }
        List<BoundSql> clauses = new ArrayList<>(3);
        if (hasInteraction) {
            clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.INTERACTION).build());
        }
        if (hasKill) {
            clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.ENTITY_KILL).build());
        }
        if (hasSpawn) {
            clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.ENTITY_SPAWN).build());
        }
        return clauses;
    }

    private static List<BoundSql> buildFilteredRareActionClauses(FilterContext ctx) {
        boolean hasInteraction = false;
        for (int act : ctx.resolvedActions) {
            if (act == LookupActions.INTERACTION) {
                hasInteraction = true;
            }
            else if (act != LookupActions.ENTITY_KILL && act != LookupActions.ENTITY_SPAWN) {
                return Collections.emptyList();
            }
        }
        int[] placedEntityTypes = placedEntityTypeIdArray();
        boolean includePlacedSpawn = ctx.entityActionFilter.includesPlacedSpawn(ctx.actionList, false);
        boolean includeSpawnedEntity = ctx.entityActionFilter.includesSpawnedEntity(ctx.actionList, false);
        boolean includeVehicleKill = ctx.entityActionFilter.includesVehicleKill(ctx.actionList, false);
        boolean includeKilledEntity = ctx.entityActionFilter.includesKilledEntity(ctx.actionList, false);
        List<BoundSql> clauses = new ArrayList<>(3);
        if (hasInteraction) {
            clauses.add(new SqlBuilder().append("action = ?").addInt(LookupActions.INTERACTION).build());
        }
        if (includeVehicleKill || includeKilledEntity) {
            SqlBuilder killClause = new SqlBuilder();
            appendEntityActionClause(killClause, LookupActions.ENTITY_KILL, includeVehicleKill, includeKilledEntity, placedEntityTypes, ctx.type);
            clauses.add(killClause.build());
        }
        if (includePlacedSpawn || includeSpawnedEntity) {
            SqlBuilder spawnClause = new SqlBuilder();
            appendEntityActionClause(spawnClause, LookupActions.ENTITY_SPAWN, includePlacedSpawn, includeSpawnedEntity, placedEntityTypes, ctx.type);
            clauses.add(spawnClause.build());
        }
        return clauses;
    }

    static void appendMultiRareActionUnion(SqlBuilder target, boolean needsLeadingUnionAll, String cols,
            FilterContext ctx, List<BoundSql> rareActionClauses, long armLimit, boolean unionCursorMode) {
        String table = sourceTable("block", ctx);
        for (int i = 0; i < rareActionClauses.size(); i++) {
            if (needsLeadingUnionAll || i > 0) {
                target.append(" UNION ALL ");
            }
            target.append("(SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(" WHERE ")
                    .append(rareActionClauses.get(i));
            if (ctx.restrictWorld) {
                target.append(" AND ");
                appendOriginalLocation(target, "block", ctx);
            }
            appendExtraTablePredicates(target, "block", ctx, true);
            appendCommonNonLocationPredicates(target, "block", ctx, false, false, LateralKeyMode.NONE, true);
            if (ctx.cursor != null && !ctx.count && !ctx.summary) {
                target.append(" AND ");
                if (unionCursorMode) {
                    appendUnionArmCursor(target, 0, "time", "rowid", ctx.cursor, ctx.type);
                }
                else {
                    appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
                }
            }
            target.append(" ORDER BY time DESC, rowid DESC LIMIT ?)").addLong(armLimit);
        }
    }

    static boolean hasGridHeapFilters(FilterContext ctx) {
        return ctx.includedUserIds.length > 0
                || ctx.excludedUserIds.length > 0
                || ctx.hasExcludeUsersFilter
                || ctx.restrictTypes
                || ctx.includeBlockArr.length > 0
                || ctx.includeEntityArr.length > 0
                || ctx.excludeBlockArr.length > 0
                || ctx.excludeEntityArr.length > 0
                || ctx.hasExcludeMaterial
                || ctx.hasExcludeEntity
                || ctx.validAction
                || (ctx.rollbackState != null && ctx.rollbackState != LookupRollbackState.ANY);
    }

    private static void appendLateralSpatialPredicate(SqlBuilder sb, FilterContext ctx) {
        sb.append("wid = ? AND grid_x = gx.v AND grid_z = gz.v AND x >= ? AND x <= ? AND z >= ? AND z <= ?")
                .addInt(ctx.locationWorldId)
                .addInt(ctx.radius[1]).addInt(ctx.radius[2])
                .addInt(ctx.radius[5]).addInt(ctx.radius[6]);
        if (ctx.radius[3] != null && ctx.radius[4] != null) {
            if (ctx.radius[3].intValue() == ctx.radius[4].intValue()) {
                sb.append(" AND y = ?").addInt(ctx.radius[3].intValue());
            }
            else {
                sb.append(" AND y >= ? AND y <= ?").addInt(ctx.radius[3].intValue()).addInt(ctx.radius[4].intValue());
            }
        }
    }

    /**
     * Emits a multi-cell PostgreSQL {@code CROSS JOIN LATERAL} query over discrete {@code (grid_x, grid_z)}
     * pairs so each grid cell uses an ordered {@code (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)}
     * scan stopping at {@code LIMIT armLimit} instead of scanning all rows across all cells for a Top-N sort.
     */
    static void appendLateralGridArm(SqlBuilder target, int tblValue, String innerCols, String baseTable,
            FilterContext ctx, long armLimit, boolean forceBlockPlaceForInventory, boolean applyItemActionExclude,
            boolean unionCursorMode, boolean appendOuterOrderLimit) {
        int minGx = ctx.radius[1] >> 7;
        int maxGx = ctx.radius[2] >> 7;
        int minGz = ctx.radius[5] >> 7;
        int maxGz = ctx.radius[6] >> 7;
        int[] gxValues = rangeArray(minGx, maxGx - minGx + 1);
        int[] gzValues = rangeArray(minGz, maxGz - minGz + 1);
        target.append("SELECT ").append(Integer.toString(tblValue))
                .append(" as tbl,t.* FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(gxValues).addIntArray(gzValues)
                .append(innerCols).append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
        appendLateralSpatialPredicate(target, ctx);
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
        if (ctx.cursor != null && !ctx.count && !ctx.summary) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, tblValue, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        target.append(" ORDER BY time DESC, rowid DESC LIMIT ?) AS t").addLong(armLimit);
        if (appendOuterOrderLimit) {
            target.append(" ORDER BY t.time DESC, t.id DESC LIMIT ?").addLong(armLimit);
        }
    }

    static String qualifyOuterOrder(String queryOrder) {
        if (queryOrder == null || queryOrder.isEmpty()) {
            return "";
        }
        if (queryOrder.contains("rs.event_time") || queryOrder.contains("time")) {
            if (queryOrder.contains("tbl")) {
                return " ORDER BY q.time DESC, q.tbl DESC, q.id DESC";
            }
            return " ORDER BY q.time DESC, q.id DESC";
        }
        return queryOrder.replace("rowid", "q.id").replace(" id", " q.id");
    }

    static String selectColumnsForSingleTable(String queryTable, boolean messageCoordinates, String userColumn, String rolledBackCol,
            boolean deferMeta, boolean summary, boolean lookup, boolean count) {
        if (count) {
            return "1 as hit";
        }
        switch (queryTable) {
            case "container":
                return summary
                        ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + rolledBackCol + ",amount," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",0 as entity_spawn_rowid");
            case "chat":
            case "command":
                return "rowid as id,time," + userColumn + ",message" + (messageCoordinates ? ",wid,x,y,z" : "");
            case "session":
                return "rowid as id,time," + userColumn + ",wid,x,y,z,action";
            case "username_log":
                return "rowid as id,time,uuid," + userColumn;
            case "sign":
                return "rowid as id,time," + userColumn + ",wid,x,y,z,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8"
                        + rolledBackExprForSign(rolledBackCol, lookup);
            case "item":
                return summary
                        ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid");
            default:
                return summary
                        ? (userColumn + ",type,-1 as amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,action,type,data," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta") + ",blockdata," + rolledBackCol);
        }
    }

    static void appendUnionArm(SqlBuilder target, boolean needsUnionAll, int tblValue, String cols,
            String baseTable, String indexHint, FilterContext ctx, long unionLimit, boolean applyItemActionExclude) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        if (isGridTableLateralEligible(baseTable, ctx, unionLimit)) {
            target.append('(');
            appendLateralGridArm(target, tblValue, cols, baseTable, ctx, unionLimit, false, applyItemActionExclude, true, true);
            target.append(')');
            return;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec(baseTable, ctx, unionLimit);
        if (keySpec != null) {
            target.append('(');
            appendLateralKeyArm(target, tblValue, cols, baseTable, ctx, keySpec, unionLimit, false, applyItemActionExclude, true, true);
            target.append(')');
            return;
        }
        boolean driven = isDrivenByRollbackState(baseTable, ctx);
        target.append('(');
        appendSingleSelectFromAndWhere(target, tblValue, cols, baseTable, indexHint, ctx, false, applyItemActionExclude);
        if (ctx.cursor != null && !ctx.summary) {
            target.append(" AND ");
            appendUnionArmCursor(target, tblValue, driven ? "rs.event_time" : "time", driven ? "rs.event_rowid" : "rowid", ctx.cursor, ctx.type);
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (unionLimit > 0L) {
            target.append(driven ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?" : " ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
        }
        target.append(')');
    }

    /**
     * Emits {@code entity_container} or {@code entity_interaction} UNION arm(s).
     * On PostgreSQL/TimescaleDB with spatial filtering, splits {@code spatial OR entity_spawn_rowid IN (...)}
     * into two disjoint {@code UNION ALL} arms (or a single pure-spatial arm when 0 entities matched in
     * {@code hp_entity_spawn}) so Hypercore {@code (wid, grid_x, grid_z)} segment pushdown is never blocked by {@code OR}.
     */
    static void appendEntityArmInUnion(SqlBuilder target, boolean needsUnionAll, int tblValue, String cols,
            String baseTable, FilterContext ctx, long unionLimit) {
        if (!shouldSplitPostgresEntityArm(baseTable, ctx)) {
            appendUnionArm(target, needsUnionAll, tblValue, cols, baseTable, "", ctx, unionLimit, false);
            return;
        }
        boolean driven = isDrivenByRollbackState(baseTable, ctx);
        appendPostgresEntitySpatialArm(target, needsUnionAll, tblValue, cols, baseTable, ctx, driven, unionLimit);
        appendPostgresEntityMovedArm(target, tblValue, cols, baseTable, ctx, driven, unionLimit);
    }

    private static boolean shouldSplitPostgresEntityArm(String baseTable, FilterContext ctx) {
        if (!ctx.type.isPostgreSQL()) {
            return false;
        }
        boolean entityLocation = "entity_container".equals(baseTable)
                ? ctx.entityContainerLocation
                : ctx.entityInteractionLocation;
        if (!entityLocation || (!ctx.lookup && !"entity_interaction".equals(baseTable))) {
            return false;
        }
        return !ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns();
    }

    private static void appendPostgresEntitySpatialArm(SqlBuilder target, boolean needsUnionAll, int tblValue,
            String cols, String baseTable, FilterContext ctx, boolean driven, long unionLimit) {
        // Arm 1: pure spatial (keeps Hypercore wid/grid_x/grid_z segment pushdown & multi-cell/multi-key LATERAL index scan)
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        if (isGridTableLateralEligible(baseTable, ctx, unionLimit)) {
            target.append('(');
            appendLateralGridArm(target, tblValue, cols, baseTable, ctx, unionLimit, false, false, true, true);
            target.append(')');
            return;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec(baseTable, ctx, unionLimit);
        if (keySpec != null) {
            target.append('(');
            appendLateralKeyArm(target, tblValue, cols, baseTable, ctx, keySpec, unionLimit, false, false, true, true);
            target.append(')');
            return;
        }
        target.append("(SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        if (driven) {
            appendRollbackStateDriverFrom(target, baseTable, ctx);
            appendRollbackStateDriverWhere(target, baseTable, ctx);
            target.append(" AND ");
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
        }
        appendOriginalLocation(target, baseTable, ctx);
        appendExtraTablePredicates(target, baseTable, ctx, true);
        appendCommonNonLocationPredicates(target, baseTable, ctx, false, false);
        appendSplitArmCursorAndLimit(target, tblValue, ctx, driven, unionLimit, true);
    }

    private static void appendPostgresEntityMovedArm(SqlBuilder target, int tblValue, String cols,
            String baseTable, FilterContext ctx, boolean driven, long unionLimit) {
        // Arm 2: moved entities matched via entity_spawn_rowid, excluding Arm 1's spatial box.
        String cteName = "entity_container".equals(baseTable) ? "hp_ec_arm2_hits" : "hp_ei_arm2_hits";
        if (!ctx.resolvedEntitySpawns.isResolved()) {
            if (!driven) {
                appendEntityArm2MaterializedCte(ctx, cteName, tblValue, cols, baseTable, null);
                appendMaterializedCteUnionSelect(target, cteName, ctx, unionLimit);
                return;
            }
            appendDrivenUnresolvedEntityMovedArm(target, tblValue, cols, baseTable, ctx, unionLimit);
            return;
        }
        int[] spawnIds = distinctInts(ctx.resolvedEntitySpawns.entitySpawnRowIds());
        if (!driven && spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
            // >16 pre-resolved IDs: join unnest(?::int[]) AS s(id) inside MATERIALIZED CTE (forces Hash Join!)
            appendEntityArm2MaterializedCte(ctx, cteName, tblValue, cols, baseTable, spawnIds);
            appendMaterializedCteUnionSelect(target, cteName, ctx, unionLimit);
            return;
        }
        appendInlineResolvedEntityMovedArm(target, tblValue, cols, baseTable, ctx, driven, spawnIds, unionLimit);
    }

    private static void appendDrivenUnresolvedEntityMovedArm(SqlBuilder target, int tblValue, String cols,
            String baseTable, FilterContext ctx, long unionLimit) {
        // driven == true (ROLLED_BACK restore) overflow: INNER JOIN hp_near_candidates instead of = ANY(ARRAY(...))
        ctx.needsCandidateCte = true;
        target.append(" UNION ALL (SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        appendRollbackStateDriverFromWithJoin(target, baseTable,
                "INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid", ctx);
        appendRollbackStateDriverWhere(target, baseTable, ctx);
        appendEntityMovedCommonPredicates(target, baseTable, ctx);
        appendSplitArmCursorAndLimit(target, tblValue, ctx, true, unionLimit, true);
    }

    private static void appendInlineResolvedEntityMovedArm(SqlBuilder target, int tblValue, String cols,
            String baseTable, FilterContext ctx, boolean driven, int[] spawnIds, long unionLimit) {
        // 1..16 pre-resolved IDs: single-pass entity_spawn_rowid = ? / = ANY(?::int[]) so compressed
        // TimescaleDB Hypercore chunks are scanned once instead of N times via CROSS JOIN LATERAL.
        target.append(" UNION ALL (SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols);
        if (driven) {
            if (spawnIds.length > ENTITY_ARM2_LATERAL_MAX_IDS) {
                appendRollbackStateDriverFromWithJoin(target, baseTable,
                        "INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id", ctx);
                target.addIntArray(spawnIds);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
            }
            else {
                appendRollbackStateDriverFrom(target, baseTable, ctx);
                appendRollbackStateDriverWhere(target, baseTable, ctx);
                target.append(" AND ");
                appendResolvedOrSubqueryEntitySpawnId(target, ctx);
            }
        }
        else {
            target.append(" FROM ").append(sourceTable(baseTable, ctx)).append(" WHERE ");
            appendResolvedOrSubqueryEntitySpawnId(target, ctx);
        }
        appendEntityMovedCommonPredicates(target, baseTable, ctx);
        appendSplitArmCursorAndLimit(target, tblValue, ctx, driven, unionLimit, true);
    }

    private static void appendEntityMovedCommonPredicates(SqlBuilder sb, String baseTable, FilterContext ctx) {
        sb.append(" AND NOT (");
        appendOriginalLocation(sb, baseTable, ctx);
        sb.append(')');
        appendExtraTablePredicates(sb, baseTable, ctx, true);
        appendCommonNonLocationPredicates(sb, baseTable, ctx, false, false);
    }

    private static void appendMaterializedCteUnionSelect(SqlBuilder target, String cteName,
            FilterContext ctx, long armLimit) {
        target.append(" UNION ALL (SELECT * FROM ").append(cteName);
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (armLimit > 0L) {
            target.append(" ORDER BY time DESC, id DESC LIMIT ?").addLong(armLimit);
        }
        target.append(')');
    }

    private static void appendSplitArmCursorAndLimit(SqlBuilder target, int tblValue, FilterContext ctx,
            boolean driven, long armLimit, boolean unionCursorMode) {
        if (ctx.cursor != null && !ctx.summary) {
            target.append(" AND ");
            String timeCol = driven ? "rs.event_time" : "time";
            String idCol = driven ? "rs.event_rowid" : "rowid";
            if (unionCursorMode) {
                appendUnionArmCursor(target, tblValue, timeCol, idCol, ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, timeCol, idCol, null, ctx.cursor, ctx.type);
            }
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (armLimit > 0L) {
            String armOrder = driven
                    ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?"
                    : " ORDER BY time DESC, id DESC LIMIT ?";
            target.append(armOrder).addLong(armLimit);
        }
        target.append(')');
    }

    private static void appendEntityArm2MaterializedCte(FilterContext ctx, String cteName, int tblValue, String cols,
            String baseTable, int[] preResolvedSpawnIds) {
        SqlBuilder cte = new SqlBuilder();
        cte.append("SELECT ").append(Integer.toString(tblValue)).append(" as tbl,").append(cols)
                .append(" FROM ").append(sourceTable(baseTable, ctx));
        if (preResolvedSpawnIds != null) {
            cte.append(" e INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id WHERE ")
                    .addIntArray(preResolvedSpawnIds);
            cte.append("NOT (");
        }
        else {
            ctx.needsCandidateCte = true;
            cte.append(" e INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid")
                    .append(" WHERE NOT (");
        }
        appendOriginalLocation(cte, baseTable, ctx);
        cte.append(')');
        appendExtraTablePredicates(cte, baseTable, ctx, true);
        appendCommonNonLocationPredicates(cte, baseTable, ctx, false, false);
        if (ctx.cursor != null && !ctx.summary) {
            cte.append(" AND ");
            appendUnionArmCursor(cte, tblValue, "time", "rowid", ctx.cursor, ctx.type);
        }
        ctx.addMaterializedCte(cteName, cte.build());
    }

    static void appendBlockArmInUnion(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long unionLimit, boolean forceBlockPlaceForInventory) {
        if (ctx.multiArmSplitBlock && ctx.type.isPostgreSQL()) {
            appendPostgresSplitBlockArms(target, needsUnionAll, cols, ctx, unionLimit, forceBlockPlaceForInventory, true);
            return;
        }
        boolean noBlockArm2 = !ctx.entitySpawnLocation
                || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks());
        if (noBlockArm2 && tryAppendSpecializedBlockSpatialArm(target, needsUnionAll, cols, ctx,
                unionLimit, forceBlockPlaceForInventory, true)) {
            return;
        }
        appendFallbackBlockUnionArm(target, needsUnionAll, cols, ctx, unionLimit, forceBlockPlaceForInventory);
    }

    private static boolean tryAppendSpecializedBlockSpatialArm(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long armLimit, boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        if (isGridTableLateralEligible("block", ctx, armLimit)) {
            if (needsUnionAll) {
                target.append(" UNION ALL ");
            }
            target.append('(');
            appendLateralGridArm(target, 0, cols, "block", ctx, armLimit, forceBlockPlaceForInventory, false, unionCursorMode, true);
            target.append(')');
            return true;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec("block", ctx, armLimit);
        if (keySpec != null) {
            if (needsUnionAll) {
                target.append(" UNION ALL ");
            }
            target.append('(');
            appendLateralKeyArm(target, 0, cols, "block", ctx, keySpec, armLimit, forceBlockPlaceForInventory, false, unionCursorMode, true);
            target.append(')');
            return true;
        }
        if (!forceBlockPlaceForInventory) {
            List<BoundSql> rareActionClauses = resolveMultiRareActionClauses(ctx, armLimit);
            if (!rareActionClauses.isEmpty()) {
                appendMultiRareActionUnion(target, needsUnionAll, cols, ctx, rareActionClauses, armLimit, unionCursorMode);
                return true;
            }
        }
        return false;
    }

    private static void appendFallbackBlockUnionArm(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long unionLimit, boolean forceBlockPlaceForInventory) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        boolean driven = !ctx.multiArmSplitBlock && isDrivenByRollbackState("block", ctx);
        target.append('(');
        appendBlockSelect(target, cols, ctx, forceBlockPlaceForInventory, true);
        if (ctx.cursor != null && !(ctx.count && ctx.multiArmSplitBlock)) {
            target.append(ctx.multiArmSplitBlock ? " WHERE " : " AND ");
            appendUnionArmCursor(target, 0, driven ? "rs.event_time" : "time",
                    resolveBlockUnionCursorIdColumn(driven, ctx.multiArmSplitBlock), ctx.cursor, ctx.type);
        }
        if (ctx.count) {
            target.append(" LIMIT ?").addInt(ctx.countLimit);
        }
        else if (unionLimit > 0L) {
            target.append(driven ? " ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?" : " ORDER BY time DESC, id DESC LIMIT ?").addLong(unionLimit);
        }
        target.append(')');
    }

    private static String resolveBlockUnionCursorIdColumn(boolean driven, boolean multiArmSplitBlock) {
        if (driven) {
            return "rs.event_rowid";
        }
        return multiArmSplitBlock ? "id" : "rowid";
    }

    /**
     * Emits two direct {@code UNION ALL} arms for {@code hp_block} on PostgreSQL/TimescaleDB:
     * Arm 1 (spatial original location, using multi-cell/multi-key {@code LATERAL} or multi rare-action {@code UNION ALL} when eligible)
     * and Arm 2 (entity_spawn moved entities isolated in a {@code MATERIALIZED} CTE with segmentby-safe paired joins so {@code action = 13}
     * with outer {@code ORDER BY time DESC LIMIT k} never hijacks {@code hp_block_rare_action_idx}).
     */
    static void appendPostgresSplitBlockArms(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, long armLimit, boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        boolean driven = isDrivenByRollbackState("block", ctx);
        // Arm 1: original spatial location
        if (!tryAppendSpecializedBlockSpatialArm(target, needsUnionAll, cols, ctx,
                armLimit, forceBlockPlaceForInventory, unionCursorMode)) {
            appendPostgresBlockSpatialFallbackArm(target, needsUnionAll, cols, ctx, driven,
                    armLimit, forceBlockPlaceForInventory, unionCursorMode);
        }
        // Arm 2: moved entity spawns. Isolate inside a MATERIALIZED CTE (no ORDER BY / LIMIT inside CTE)
        // so PostgreSQL resolves candidate rowids via PK/segmentby index instead of scanning hp_block_rare_action_idx.
        if (!driven) {
            appendBlockArm2MaterializedCte(ctx, cols, forceBlockPlaceForInventory, unionCursorMode);
            appendMaterializedCteUnionSelect(target, "hp_block_arm2_hits", ctx, armLimit);
            return;
        }
        appendDrivenPostgresBlockMovedArm(target, cols, ctx, armLimit, forceBlockPlaceForInventory, unionCursorMode);
    }

    private static void appendPostgresBlockSpatialFallbackArm(SqlBuilder target, boolean needsUnionAll, String cols,
            FilterContext ctx, boolean driven, long armLimit, boolean forceBlockPlaceForInventory,
            boolean unionCursorMode) {
        if (needsUnionAll) {
            target.append(" UNION ALL ");
        }
        target.append("(SELECT 0 as tbl,").append(cols);
        if (driven) {
            appendRollbackStateDriverFrom(target, "block", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            target.append(" AND ");
        }
        else {
            target.append(" FROM ").append(sourceTable("block", ctx)).append(" WHERE ");
        }
        appendBlockSplitArmWhere(target, ctx, true, forceBlockPlaceForInventory);
        appendSplitArmCursorAndLimit(target, 0, ctx, driven, armLimit, unionCursorMode);
    }

    private static void appendDrivenPostgresBlockMovedArm(SqlBuilder target, String cols, FilterContext ctx,
            long armLimit, boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        target.append(" UNION ALL (SELECT 0 as tbl,").append(cols);
        // The rollback-state driver already has the authoritative (event_time, event_rowid).
        if (ctx.resolvedEntitySpawns.isResolved()) {
            appendRollbackStateDriverFrom(target, "block", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            target.append(" AND ");
            appendBlockSplitArmWhere(target, ctx, false, forceBlockPlaceForInventory);
        }
        else {
            ctx.needsCandidateCte = true;
            appendRollbackStateDriverFromWithJoin(target, "block",
                    "INNER JOIN (SELECT DISTINCT nc_block_rowid FROM hp_near_candidates WHERE nc_block_rowid IS NOT NULL) c ON e.rowid=c.nc_block_rowid", ctx);
            appendRollbackStateDriverWhere(target, "block", ctx);
            target.append(" AND e.action = ?").addInt(LookupActions.ENTITY_SPAWN);
            if (ctx.lookup) {
                target.append(" AND NOT (");
                appendOriginalLocation(target, "block", ctx);
                target.append(')');
            }
            appendCommonNonLocationPredicates(target, "block", ctx, forceBlockPlaceForInventory, false);
        }
        appendSplitArmCursorAndLimit(target, 0, ctx, true, armLimit, unionCursorMode);
    }

    private static void appendBlockArm2MaterializedCte(FilterContext ctx, String cols,
            boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        String table = sourceTable("block", ctx);
        SqlBuilder cte = new SqlBuilder().append("SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(" b ");
        if (ctx.resolvedEntitySpawns.isResolved()) {
            // A tracking identity can be created before its block log, or imported afterwards.
            // COALESCE runs the rowid-index probe only if the cheap (time,rowid) probe missed.
            SqlBuilder keys = new SqlBuilder().append("SELECT h.link_id, COALESCE("
                    + "(SELECT f.time FROM ").append(table).append(" f WHERE f.rowid=h.link_id "
                    + "AND f.time BETWEEN NULLIF(h.hint_time,0)-1 AND h.hint_time+1 LIMIT 1), "
                    + "(SELECT f.time FROM ").append(table).append(" f WHERE f.rowid=h.link_id LIMIT 1)) AS link_time "
                    + "FROM unnest(?::bigint[], ?::bigint[]) AS h(link_id,hint_time)")
                    .addLongArray(ctx.resolvedEntitySpawns.spawnBlockRowIds()).addLongArray(ctx.resolvedEntitySpawns.blockTimeHints());
            ctx.addMaterializedCte("hp_linked_block_keys", keys.build());
            cte.append("INNER JOIN hp_linked_block_keys k ON b.rowid=k.link_id AND b.time=k.link_time");
        }
        else {
            // Large or overflowed candidate sets use a set join, not one probe per identity.
            ctx.needsCandidateCte = true;
            cte.append("INNER JOIN (SELECT DISTINCT nc_block_rowid FROM hp_near_candidates WHERE nc_block_rowid IS NOT NULL) c "
                    + "ON b.rowid=c.nc_block_rowid");
        }
        cte.append(" WHERE b.action = ?").addInt(LookupActions.ENTITY_SPAWN);
        if (ctx.lookup) {
            cte.append(" AND NOT (");
            appendOriginalLocation(cte, "block", ctx);
            cte.append(')');
        }
        appendCommonNonLocationPredicates(cte, "block", ctx, forceBlockPlaceForInventory, false);
        appendBlockArm2CursorIfNeeded(cte, ctx, unionCursorMode);
        ctx.addMaterializedCte("hp_block_arm2_hits", cte.build());
    }

    private static void appendBlockArm2CursorIfNeeded(SqlBuilder cte, FilterContext ctx, boolean unionCursorMode) {
        if (ctx.cursor != null && !ctx.summary) {
            cte.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(cte, 0, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(cte, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
    }

    static void appendBlockSelect(SqlBuilder target, String cols, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        if (!ctx.multiArmSplitBlock) {
            appendSingleSelectFromAndWhere(target, 0, cols, "block", ctx.blockIndexHint, ctx, forceBlockPlaceForInventory, false);
            return;
        }
        // Split original-location vs current-entity-spawn-location arms so spatial & PK indexes both apply.
        String table = sourceTable("block", ctx);
        String currentIndex = ctx.type.isMySQL() ? "USE INDEX(PRIMARY) " : "";
        target.append("SELECT * FROM (");
        appendNonPgSplitBlockSubArm(target, cols, table, ctx.blockIndexHint, ctx, true, forceBlockPlaceForInventory, unionCursorMode);
        target.append(" UNION ALL ");
        appendNonPgSplitBlockSubArm(target, cols, table, currentIndex, ctx, false, forceBlockPlaceForInventory, unionCursorMode);
        target.append(") AS coreprotect_block");
    }

    private static void appendNonPgSplitBlockSubArm(SqlBuilder target, String cols, String table, String indexHint,
            FilterContext ctx, boolean originalArm, boolean forceBlockPlaceForInventory, boolean unionCursorMode) {
        if (ctx.count) {
            target.append('(');
        }
        target.append("SELECT 0 as tbl,").append(cols).append(" FROM ").append(table).append(' ')
                .append(indexHint).append("WHERE ");
        appendBlockSplitArmWhere(target, ctx, originalArm, forceBlockPlaceForInventory);
        if (ctx.count && ctx.cursor != null) {
            target.append(" AND ");
            if (unionCursorMode) {
                appendUnionArmCursor(target, 0, "time", "rowid", ctx.cursor, ctx.type);
            }
            else {
                appendKeysetPredicate(target, "time", "rowid", null, ctx.cursor, ctx.type);
            }
        }
        if (ctx.count) {
            target.append(" LIMIT ?) ").addInt(ctx.countLimit);
        }
    }

    private static void appendBlockSplitArmWhere(SqlBuilder sb, FilterContext ctx, boolean originalArm, boolean forceBlockPlaceForInventory) {
        if (originalArm) {
            sb.append('(');
            appendOriginalLocation(sb, "block", ctx);
            if (ctx.lookup) {
                if (!ctx.type.isPostgreSQL()) {
                    sb.append(" AND action IS NOT NULL");
                }
            }
            else {
                sb.append(" AND action <> ?").addInt(LookupActions.ENTITY_SPAWN);
            }
            sb.append(')');
        }
        else {
            sb.append("(action = ? AND ").addInt(LookupActions.ENTITY_SPAWN);
            appendResolvedOrSubqueryBlockSpawn(sb, ctx);
            if (ctx.lookup) {
                sb.append(" AND NOT (");
                appendOriginalLocation(sb, "block", ctx);
                sb.append(')');
            }
            sb.append(')');
        }
        appendCommonNonLocationPredicates(sb, "block", ctx, forceBlockPlaceForInventory, false);
    }
}
