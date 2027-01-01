package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupPlanner.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.SignLookupText;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.utility.EntitySpawnTracking;

/** Shared spatial, actor, action, entity and rollback predicates. */
final class LookupPredicates {
    private LookupPredicates() {}

    static String rolledBackOutputColumn(boolean pgRollbackState, boolean drivenByRollback) {
        if (drivenByRollback) {
            return "rs.rolled_back as effective_rolled_back";
        }
        return pgRollbackState ? "0 as rolled_back" : "rolled_back";
    }

    static String resolvedMetaColumnForTable(String baseTable) {
        if ("block".equals(baseTable)) {
            return "meta";
        }
        if ("container".equals(baseTable) || "entity_container".equals(baseTable) || "item".equals(baseTable)) {
            return "metadata";
        }
        return null;
    }

    static boolean isDrivenByRollbackState(String baseTable, FilterContext ctx) {
        return useRollbackStateTable(ctx.type)
                && ctx.rollbackState == LookupRollbackState.ROLLED_BACK
                && rollbackStateTableId(baseTable) >= 0;
    }

    static void appendRollbackStateDriverFrom(SqlBuilder sb, String baseTable, FilterContext ctx) {
        sb.append(" FROM ").append(ctx.prefix.table("rollback_state"))
                .append(" rs INNER JOIN ").append(sourceTable(baseTable, ctx))
                .append(" e ON e.time = rs.event_time AND e.rowid = rs.event_rowid WHERE ");
    }

    static void appendRollbackStateDriverFromWithJoin(SqlBuilder sb, String baseTable, String extraJoinSql, FilterContext ctx) {
        sb.append(" FROM ").append(ctx.prefix.table("rollback_state"))
                .append(" rs INNER JOIN ").append(sourceTable(baseTable, ctx))
                .append(" e ON e.time = rs.event_time AND e.rowid = rs.event_rowid ")
                .append(extraJoinSql).append(" WHERE ");
    }

    static void appendRollbackStateDriverWhere(SqlBuilder sb, String baseTable, FilterContext ctx) {
        short tableId = rollbackStateTableId(baseTable);
        short[] rolledValues = ctx.actionList.contains(LookupActions.ITEM) ? new short[] { 2, 3 } : new short[] { 1, 3 };
        sb.append("rs.table_id = ? AND ").addShort(tableId);
        sb.appendShortList("rs.rolled_back", rolledValues, false, ctx.type);
        if (ctx.rolledBackBounds != null && ctx.rolledBackBounds.hasTightenedBounds()) {
            sb.append(" AND rs.event_time >= ? AND rs.event_time <= ? AND e.time >= ? AND e.time <= ?")
                    .addLong(ctx.rolledBackBounds.minTimeInclusive())
                    .addLong(ctx.rolledBackBounds.maxTimeInclusive())
                    .addLong(ctx.rolledBackBounds.minTimeInclusive())
                    .addLong(ctx.rolledBackBounds.maxTimeInclusive());
        }
        else {
            if (ctx.startTime > 0L) {
                sb.append(" AND rs.event_time > ?").addLong(ctx.startTime);
            }
            if (ctx.endTime > 0L) {
                sb.append(" AND rs.event_time <= ?").addLong(ctx.endTime);
            }
        }
    }

    static String sourceTable(String baseTable, FilterContext ctx) {
        return ctx.prefix.table(baseTable);
    }

    static void appendTableWhere(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude, boolean hasPrefixPredicate) {
        int startLen = sb.length();
        boolean prefixWritten = appendTableLocationPredicate(sb, baseTable, ctx, hasPrefixPredicate);
        appendExtraTablePredicates(sb, baseTable, ctx, prefixWritten);
        if (!prefixWritten && sb.length() == startLen) {
            sb.append("1=1");
        }
        appendCommonNonLocationPredicates(sb, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude);
    }

    private static boolean appendTableLocationPredicate(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean prefixWritten) {
        if ("block".equals(baseTable) && ctx.entitySpawnLocation) {
            appendAndIf(sb, prefixWritten);
            appendBlockEntitySpawnLocationWhere(sb, ctx);
            return true;
        }
        if ("entity_container".equals(baseTable) && ctx.entityContainerLocation) {
            appendAndIf(sb, prefixWritten);
            appendEntityContainerLocationWhere(sb, ctx);
            return true;
        }
        if ("entity_interaction".equals(baseTable) && ctx.entityInteractionLocation) {
            appendAndIf(sb, prefixWritten);
            appendEntityInteractionLocationWhere(sb, ctx);
            return true;
        }
        if (ctx.restrictWorld || ctx.radius != null) {
            appendAndIf(sb, prefixWritten);
            appendOriginalLocation(sb, baseTable, ctx);
            return true;
        }
        return prefixWritten;
    }

    private static void appendAndIf(SqlBuilder sb, boolean needAnd) {
        if (needAnd) {
            sb.append(" AND ");
        }
    }

    private static void appendBlockEntitySpawnLocationWhere(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()) {
            // 0 matching entity_spawn rows with block_rowid: pure spatial predicate with no OR or Arm 2!
            if (ctx.lookup) {
                appendOriginalLocation(sb, "block", ctx);
            }
            else {
                sb.append('(');
                appendOriginalLocation(sb, "block", ctx);
                sb.append(" AND action <> ?)").addInt(LookupActions.ENTITY_SPAWN);
            }
            return;
        }
        sb.append("((action = ? AND ").addInt(LookupActions.ENTITY_SPAWN);
        if (ctx.lookup) {
            sb.append('(');
            appendOriginalLocation(sb, "block", ctx);
            sb.append(" OR ");
            appendResolvedOrSubqueryBlockSpawn(sb, ctx);
            sb.append(')');
        }
        else {
            appendResolvedOrSubqueryBlockSpawn(sb, ctx);
        }
        sb.append(") OR (action <> ? AND ").addInt(LookupActions.ENTITY_SPAWN);
        appendOriginalLocation(sb, "block", ctx);
        sb.append("))");
    }

    private static void appendEntityContainerLocationWhere(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved()) {
            if (!ctx.resolvedEntitySpawns.hasEntitySpawns()) {
                if (ctx.lookup) {
                    appendOriginalLocation(sb, "entity_container", ctx);
                }
                else {
                    sb.append("1=0");
                }
            }
            else if (ctx.lookup) {
                sb.append('(');
                appendOriginalLocation(sb, "entity_container", ctx);
                sb.append(" OR ");
                appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
                sb.append(')');
            }
            else {
                appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
            }
            return;
        }
        if (ctx.lookup) {
            sb.append('(');
            appendOriginalLocation(sb, "entity_container", ctx);
            sb.append(" OR ");
            appendEntitySpawnContainerRowIdIn(sb, ctx);
            sb.append(')');
        }
        else {
            appendEntitySpawnContainerRowIdIn(sb, ctx);
        }
    }

    private static void appendEntityInteractionLocationWhere(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL() && ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasEntitySpawns()) {
            appendOriginalLocation(sb, "entity_interaction", ctx);
            return;
        }
        sb.append('(');
        appendOriginalLocation(sb, "entity_interaction", ctx);
        sb.append(" OR ");
        appendResolvedOrSubqueryEntitySpawnId(sb, ctx);
        sb.append(')');
    }

    static void appendExtraTablePredicates(SqlBuilder sb, String baseTable, FilterContext ctx, boolean hasPrefixPredicate) {
        boolean needAnd = hasPrefixPredicate;
        if (ctx.radius == null && ctx.actionList.contains(LookupActions.INSPECT_CONTAINER) && ctx.entityContainerId == null && ctx.sourceBounds != null) {
            if (needAnd) {
                sb.append(" AND ");
            }
            int x1 = ctx.sourceBounds[1];
            int x2 = ctx.sourceBounds[2];
            int z1 = ctx.sourceBounds[5];
            int z2 = ctx.sourceBounds[6];
            int y = ctx.location.getBlockY();
            if (ctx.type.isPostgreSQL()) {
                sb.append("wid = ? AND ").addInt(ctx.locationWorldId);
                sb.appendIntList("x", x1 == x2 ? new int[] { x1 } : new int[] { x1, x2 }, false, ctx.type);
                sb.append(" AND ");
                sb.appendIntList("z", z1 == z2 ? new int[] { z1 } : new int[] { z1, z2 }, false, ctx.type);
                sb.append(" AND y = ?").addInt(y);
            }
            else {
                sb.append("wid = ? AND (x = ? OR x = ?) AND (z = ? OR z = ?) AND y = ?")
                        .addInt(ctx.locationWorldId).addInt(x1).addInt(x2).addInt(z1).addInt(z2).addInt(y);
            }
            if (supportsGridPruning(ctx.type, baseTable)) {
                appendGridBounds(sb, Math.min(x1, x2), Math.max(x1, x2), Math.min(z1, z2), Math.max(z1, z2), ctx.type);
            }
            needAnd = true;
        }

        if ("entity_container".equals(baseTable) && ctx.entityContainerId != null) {
            if (needAnd) {
                sb.append(" AND ");
            }
            sb.append("entity_spawn_rowid = ?").addInt(ctx.entityContainerId.intValue());
        }
    }

    static void appendCommonNonLocationPredicates(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude) {
        appendCommonNonLocationPredicates(sb, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, LateralKeyMode.NONE, false);
    }

    static void appendCommonNonLocationPredicates(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude, LateralKeyMode lateralKeyMode,
            boolean skipActionPredicate) {
        appendWindowAndAmountPredicates(sb, baseTable, ctx);
        appendCommonActionPredicate(sb, baseTable, ctx, forceBlockPlaceForInventory, applyItemActionExclude, skipActionPredicate);
        appendUsernameUuidPredicates(sb, ctx);
        appendUserIdPredicates(sb, ctx, lateralKeyMode);
        appendTimeBoundsPredicate(sb, baseTable, ctx);
        appendRollbackColumnPredicate(sb, baseTable, ctx);
        appendSignTypeAndMessagePredicates(sb, baseTable, ctx, lateralKeyMode);
    }

    private static void appendWindowAndAmountPredicates(SqlBuilder sb, String baseTable, FilterContext ctx) {
        if (ctx.windowTail != null) {
            int source = top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance.resolveWindowSource(
                    baseTable, ctx.inventoryQuery || ctx.actionList.isEmpty(), ctx.actionList.contains(LookupActions.CHAT));
            boolean driven = isDrivenByRollbackState(baseTable, ctx);
            sb.append(" AND ");
            appendUnionArmCursor(sb, source, driven ? "rs.event_time" : "time", driven ? "rs.event_rowid" : "rowid", ctx.windowTail, ctx.type);
        }
        if (ctx.amountRange != null) {
            switch (baseTable) {
                case "container", "entity_container", "item" ->
                        sb.append(" AND amount BETWEEN ? AND ?").addInt(ctx.amountRange.min()).addInt(ctx.amountRange.max());
                case "block" -> {
                    if (ctx.amountRange.min() > 1) {
                        sb.append(" AND 1=0");
                    }
                    else {
                        sb.append(" AND action IN (0,1)");
                    }
                }
                default -> sb.append(" AND 1=0");
            }
        }
    }

    private static void appendCommonActionPredicate(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean forceBlockPlaceForInventory, boolean applyItemActionExclude, boolean skipActionPredicate) {
        if (skipActionPredicate || "entity_interaction".equals(baseTable)) {
            return;
        }
        if (forceBlockPlaceForInventory) {
            sb.append(" AND action = ?").addInt(LookupActions.BLOCK_PLACE);
        }
        else if (ctx.summary && "block".equals(baseTable)) {
            int[] summaryBlockActions = resolveSummaryBlockActions(ctx);
            sb.append(" AND ");
            sb.appendIntList("action", summaryBlockActions, false, ctx.type);
        }
        else if (ctx.validAction) {
            sb.append(" AND ");
            if (ctx.standardActionLookup) {
                appendBlockActionPredicate(sb, ctx.resolvedActions, ctx.actionList, ctx.entityActionFilter, ctx.type);
            }
            else {
                sb.appendIntList("action", ctx.resolvedActions, false, ctx.type);
            }
        }
        else if (applyItemActionExclude && ctx.itemExcludeActions.length > 0) {
            sb.append(" AND ");
            sb.appendIntList("action", ctx.itemExcludeActions, true, ctx.type);
        }
    }

    private static void appendUsernameUuidPredicates(SqlBuilder sb, FilterContext ctx) {
        if (!ctx.usernameLookup) {
            if (!ctx.checkUuids.isEmpty()) {
                sb.append(" AND 1=0");
            }
            return;
        }
        if (!ctx.checkUuids.isEmpty()) {
            sb.append(" AND ");
            sb.appendStringList("uuid", ctx.checkUuids.toArray(new String[0]), false, ctx.type);
        }
        if (ctx.usernameCheckNonGlobal) {
            if (ctx.includedUsernameUuids.isEmpty()) {
                sb.append(" AND 1=0");
            }
            else {
                sb.append(" AND ");
                sb.appendStringList("uuid", ctx.includedUsernameUuids.toArray(new String[0]), false, ctx.type);
            }
        }
        if (!ctx.excludedUsernameUuids.isEmpty()) {
            sb.append(" AND ");
            sb.appendStringList("uuid", ctx.excludedUsernameUuids.toArray(new String[0]), true, ctx.type);
        }
        if (ctx.unsupportedLocation) {
            sb.append(" AND 1=0");
        }
    }

    private static void appendUserIdPredicates(SqlBuilder sb, FilterContext ctx, LateralKeyMode lateralKeyMode) {
        String userColumn = ctx.type.getUserColumn();
        if (lateralKeyMode != LateralKeyMode.USER && ctx.includedUserIds.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(userColumn, ctx.includedUserIds, false, ctx.type);
        }
        if (ctx.excludedUserIds.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(userColumn, ctx.excludedUserIds, true, ctx.type);
        }
        else if (ctx.hasExcludeUsersFilter) {
            sb.append(" AND ").append(userColumn).append(" IS NOT NULL");
        }
    }

    private static void appendTimeBoundsPredicate(SqlBuilder sb, String baseTable, FilterContext ctx) {
        // When driven by rollback_state with tightened bounds, e.time >= ? AND e.time <= ? is already emitted.
        boolean tightenedByRollbackDriver = isDrivenByRollbackState(baseTable, ctx)
                && ctx.rolledBackBounds != null && ctx.rolledBackBounds.hasTightenedBounds();
        if (tightenedByRollbackDriver) {
            return;
        }
        if (ctx.startTime > 0L) {
            sb.append(" AND time > ?").addLong(ctx.startTime);
        }
        if (ctx.endTime > 0L) {
            sb.append(" AND time <= ?").addLong(ctx.endTime);
        }
    }

    private static void appendRollbackColumnPredicate(SqlBuilder sb, String baseTable, FilterContext ctx) {
        if (ctx.rollbackState == null || ctx.rollbackState == LookupRollbackState.ANY
                || isDrivenByRollbackState(baseTable, ctx)) {
            return;
        }
        boolean hasRollbackColumn = !ctx.usernameLookup && !ctx.messageLookup && !ctx.sessionLookup;
        sb.append(" AND ");
        if (hasRollbackColumn) {
            appendRollbackStatePredicate(sb, baseTable, "", ctx.rollbackState,
                    ctx.actionList.contains(LookupActions.ITEM), ctx.prefix, ctx.type);
        }
        else {
            sb.append("1=0");
        }
    }

    private static void appendSignTypeAndMessagePredicates(SqlBuilder sb, String baseTable, FilterContext ctx,
            LateralKeyMode lateralKeyMode) {
        if (ctx.signLookup && "sign".equals(baseTable)) {
            sb.append(" AND ");
            sb.appendIntList("action", new int[] { SignActions.PLACE, SignActions.EDIT }, false, ctx.type);
            if (ctx.lookup) {
                sb.append(" AND ").append(SignLookupText.HAS_VISIBLE_TEXT);
            }
        }
        appendTableTypePredicate(sb, baseTable, ctx, lateralKeyMode == LateralKeyMode.TYPE);
        if ("chat".equals(baseTable) || "command".equals(baseTable) || "sign".equals(baseTable)) {
            appendMessageFiltersToBuilder(sb, ctx.messageFilters, baseTable, ctx.type);
        }
    }

    private static void appendTableTypePredicate(SqlBuilder sb, String baseTable, FilterContext ctx,
            boolean typeBoundByLateral) {
        if ("block".equals(baseTable)) {
            appendBlockTypePredicate(sb, ctx, typeBoundByLateral);
        }
        else if (isMaterialTypedTable(baseTable)) {
            appendSourceTypePredicate(sb, ctx.restrictTypes, ctx.includeBlockArr, ctx.excludeBlockArr,
                    ctx.hasExcludeMaterial, ctx.type, typeBoundByLateral);
        }
        else if ("entity_interaction".equals(baseTable)) {
            appendSourceTypePredicate(sb, ctx.restrictTypes, ctx.includeEntityArr, ctx.excludeEntityArr,
                    ctx.hasExcludeEntity, ctx.type, false);
        }
        else if (ctx.restrictTypes && (ctx.lookup || !"sign".equals(baseTable))) {
            sb.append(" AND 1=0");
        }
    }

    private static boolean isMaterialTypedTable(String baseTable) {
        return "container".equals(baseTable) || "entity_container".equals(baseTable) || "item".equals(baseTable);
    }

    static void appendOriginalLocation(SqlBuilder sb, String baseTable, FilterContext ctx) {
        sb.append('(');
        if (ctx.radius != null) {
            appendSpatialPredicate(sb, baseTable, ctx.restrictWorld ? Integer.valueOf(ctx.locationWorldId) : null,
                    ctx.radius[1], ctx.radius[2], ctx.radius[3], ctx.radius[4], ctx.radius[5], ctx.radius[6], ctx.type);
        }
        else if (ctx.restrictWorld) {
            sb.append("wid = ?").addInt(ctx.locationWorldId);
        }
        else {
            sb.append("1=1");
        }
        sb.append(')');
    }

    static void appendResolvedOrSubqueryBlockSpawn(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL()) {
            if (ctx.resolvedEntitySpawns.isResolved()) {
                if (!ctx.resolvedEntitySpawns.hasSpawnBlocks()) {
                    sb.append("1=0");
                    return;
                }
                sb.appendLongList("rowid", ctx.resolvedEntitySpawns.spawnBlockRowIds(), false, ctx.type);
                return;
            }
            appendNearCandidatePredicate(sb, ctx, true);
            return;
        }
        appendEntitySpawnRowIdIn(sb, ctx);
    }

    static void appendResolvedOrSubqueryEntitySpawnId(SqlBuilder sb, FilterContext ctx) {
        if (ctx.type.isPostgreSQL()) {
            if (ctx.resolvedEntitySpawns.isResolved()) {
                sb.appendIntList("entity_spawn_rowid", ctx.resolvedEntitySpawns.entitySpawnRowIds(), false, ctx.type);
                return;
            }
            appendNearCandidatePredicate(sb, ctx, false);
            return;
        }
        appendEntitySpawnContainerRowIdIn(sb, ctx);
    }

    /**
     * Fallback PostgreSQL predicate (when {@code connection == null} or more than
     * {@link #ENTITY_SPAWN_PRERESOLVE_LIMIT} entities match): materializes {@code hp_entity_spawn}
     * once in {@code hp_near_candidates}, adds an {@code EXISTS} executor gate, uses
     * {@code = ANY(ARRAY(...))} to prevent PostgreSQL O(N*M) Nested Loop Semi Joins over
     * {@code ORDER BY time DESC LIMIT k}. Time bounds apply to the actual event, not the identity.
     */
    private static void appendNearCandidatePredicate(SqlBuilder sb, FilterContext ctx, boolean block) {
        ctx.needsCandidateCte = true;
        String key = block ? "rowid" : "entity_spawn_rowid";
        String column = block ? "nc_block_rowid" : "nc_rowid";
        SqlBuilder eligible = new SqlBuilder().append(" FROM hp_near_candidates WHERE ").append(column).append(" IS NOT NULL");
        sb.append("(EXISTS (SELECT 1").append(eligible).append(") AND ")
                .append(key).append(" = ANY(ARRAY(SELECT ").append(column).append(eligible).append("))");
        sb.append(')');
    }

    private static void appendEntitySpawnRowIdIn(SqlBuilder sb, FilterContext ctx) {
        sb.append("rowid IN (SELECT block_rowid FROM ").append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, ctx);
        sb.append(')');
        if (ctx.startTime > 0L) {
            sb.append(" AND time > ?").addLong(ctx.startTime);
        }
        if (ctx.endTime > 0L) {
            sb.append(" AND time <= ?").addLong(ctx.endTime);
        }
        sb.append(')');
    }

    private static void appendEntitySpawnContainerRowIdIn(SqlBuilder sb, FilterContext ctx) {
        sb.append("entity_spawn_rowid IN (SELECT rowid FROM ").append(ctx.prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, ctx);
        sb.append("))");
    }

    static void appendEntitySpawnDatabaseLocation(SqlBuilder sb, FilterContext ctx) {
        appendEntitySpawnDatabaseLocation(sb, ctx.locationWorldId, ctx.radius, ctx.currentEntityRadius,
                ctx.crossWorldOnly, ctx.loadedCandidatesArr, ctx.loadedUuidsArr, ctx.type);
    }

    static void appendEntitySpawnDatabaseLocation(SqlBuilder sb, int locationWorldId, Integer[] radius,
            boolean currentEntityRadius, boolean crossWorldOnly, UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr, DatabaseType type) {
        boolean hasCandidates = loadedCandidatesArr.length > 0;
        if (hasCandidates) {
            sb.append('(');
        }
        sb.append("(current_wid = ?").addInt(locationWorldId);
        if (radius != null) {
            long entityMinX = radius[1];
            long entityMaxX = (long) radius[2] + 1L;
            long entityMinZ = radius[5];
            long entityMaxZ = (long) radius[6] + 1L;
            if (currentEntityRadius) {
                entityMinX = Math.floorDiv(radius[1], 16) << 4;
                entityMaxX = ((long) Math.floorDiv(radius[2], 16) << 4) + 16L;
                entityMinZ = Math.floorDiv(radius[5], 16) << 4;
                entityMaxZ = ((long) Math.floorDiv(radius[6], 16) << 4) + 16L;
            }
            sb.append(" AND x >= ? AND x < ? AND z >= ? AND z < ?")
                    .addLong(entityMinX).addLong(entityMaxX).addLong(entityMinZ).addLong(entityMaxZ);
            if (!currentEntityRadius && radius[3] != null && radius[4] != null) {
                sb.append(" AND y >= ? AND y < ?").addInt(radius[3]).addLong((long) radius[4] + 1L);
            }
        }
        else if (crossWorldOnly) {
            sb.append(" AND wid <> current_wid");
        }
        sb.append(')');
        if (hasCandidates) {
            sb.append(" AND ");
            sb.appendUuidList("uuid", loadedCandidatesArr, true, type);
            sb.append(')');
        }
        if (loadedUuidsArr.length > 0) {
            sb.append(" OR ");
            sb.appendUuidList("uuid", loadedUuidsArr, false, type);
        }
    }

    static ResolvedEntitySpawns resolveEntitySpawnsFromContext(EntityLookupContext entityContext,
            int locationWorldId, Integer[] radius, boolean currentEntityRadius,
            Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates) {
        SpawnCandidates candidates = new SpawnCandidates();
        for (EntityLookupContext.Row row : entityContext.getRows()) {
            boolean match;
            if (loadedEntityUuids.contains(row.getUuid())) {
                match = true;
            }
            else if (loadedEntityCandidates.contains(row.getUuid())) {
                match = false;
            }
            else {
                match = matchesEntitySpawnSpatial(row, locationWorldId, radius, currentEntityRadius);
            }
            if (!match) {
                continue;
            }
            if (!candidates.add(row.getRowId(), row.getBlockRowId(), row.getTime())) return ResolvedEntitySpawns.UNRESOLVED;
        }
        return candidates.build();
    }

    private static boolean matchesEntitySpawnSpatial(EntityLookupContext.Row row, int locationWorldId,
            Integer[] radius, boolean currentEntityRadius) {
        Integer rowWid = row.getCurrentWorldId();
        if (rowWid == null || rowWid.intValue() != locationWorldId) {
            return false;
        }
        if (radius == null) {
            return true;
        }
        return matchesEntitySpawnXz(row, radius, currentEntityRadius)
                && matchesEntitySpawnY(row, radius, currentEntityRadius);
    }

    private static boolean matchesEntitySpawnXz(EntityLookupContext.Row row, Integer[] radius,
            boolean currentEntityRadius) {
        Double rx = row.getX();
        Double rz = row.getZ();
        if (rx == null || rz == null) {
            return false;
        }
        long entityMinX = radius[1];
        long entityMaxX = (long) radius[2] + 1L;
        long entityMinZ = radius[5];
        long entityMaxZ = (long) radius[6] + 1L;
        if (currentEntityRadius) {
            entityMinX = Math.floorDiv(radius[1], 16) << 4;
            entityMaxX = ((long) Math.floorDiv(radius[2], 16) << 4) + 16L;
            entityMinZ = Math.floorDiv(radius[5], 16) << 4;
            entityMaxZ = ((long) Math.floorDiv(radius[6], 16) << 4) + 16L;
        }
        double x = rx.doubleValue();
        double z = rz.doubleValue();
        return !(x < entityMinX || x >= entityMaxX || z < entityMinZ || z >= entityMaxZ);
    }

    private static boolean matchesEntitySpawnY(EntityLookupContext.Row row, Integer[] radius,
            boolean currentEntityRadius) {
        if (currentEntityRadius || radius[3] == null || radius[4] == null) {
            return true;
        }
        Double ry = row.getY();
        if (ry == null) {
            return false;
        }
        double y = ry.doubleValue();
        return !(y < radius[3].intValue() || y >= (long) radius[4].intValue() + 1L);
    }

    static ResolvedEntitySpawns resolveEntitySpawns(Connection connection, TablePrefix prefix, DatabaseType type,
            int locationWorldId, Integer[] radius, boolean currentEntityRadius, boolean crossWorldOnly,
            UUID[] loadedCandidates, UUID[] loadedUuids) throws SQLException {
        SqlBuilder sb = new SqlBuilder();
        sb.append("SELECT rowid, block_rowid, time FROM ").append(prefix.table("entity_spawn")).append(" WHERE (");
        appendEntitySpawnDatabaseLocation(sb, locationWorldId, radius, currentEntityRadius, crossWorldOnly, loadedCandidates, loadedUuids, type);
        sb.append(')');
        sb.append(" LIMIT ?").addInt(ENTITY_SPAWN_PRERESOLVE_LIMIT + 1);
        BoundSql query = sb.build();
        PreparedStatement ps = connection.prepareStatement(query.sql());
        if (ps == null) {
            return ResolvedEntitySpawns.UNRESOLVED;
        }
        try (PreparedStatement statement = ps) {
            QueryGuard.applyTimeout(statement, QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
            bindParameters(connection, statement, query.parameters());
            try (ResultSet rs = statement.executeQuery()) {
                if (rs == null) {
                    return ResolvedEntitySpawns.UNRESOLVED;
                }
                SpawnCandidates candidates = new SpawnCandidates();
                while (rs.next()) {
                    long id = rs.getLong("block_rowid");
                    Long blockId = rs.wasNull() ? null : id;
                    long time = rs.getLong("time");
                    Long hint = rs.wasNull() ? null : time;
                    if (!candidates.add(rs.getInt("rowid"), blockId, hint)) return ResolvedEntitySpawns.UNRESOLVED;
                }
                return candidates.build();
            }
        }
    }

    private static final class SpawnCandidates {
        final List<Integer> identities = new ArrayList<>();
        final Map<Long, Long> links = new LinkedHashMap<>();

        boolean add(int identity, Long blockId, Long time) {
            if (identities.size() >= ENTITY_SPAWN_PRERESOLVE_LIMIT) {
                return false;
            }
            identities.add(identity);
            if (blockId != null && blockId > 0) {
                links.putIfAbsent(blockId, time == null ? 0L : time);
            }
            return true;
        }

        ResolvedEntitySpawns build() {
            return new ResolvedEntitySpawns(true, toIntArray(identities), toLongArray(links.keySet()),
                    toLongArray(links.values()));
        }
    }

    private static int[] resolveSummaryBlockActions(FilterContext ctx) {
        if (!ctx.validAction) {
            return new int[] { LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE };
        }
        boolean hasBreak = false;
        boolean hasPlace = false;
        for (int action : ctx.resolvedActions) {
            if (action == LookupActions.BLOCK_BREAK) {
                hasBreak = true;
            }
            else if (action == LookupActions.BLOCK_PLACE) {
                hasPlace = true;
            }
        }
        if (hasBreak && hasPlace) {
            return new int[] { LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE };
        }
        if (hasBreak) {
            return new int[] { LookupActions.BLOCK_BREAK };
        }
        if (hasPlace) {
            return new int[] { LookupActions.BLOCK_PLACE };
        }
        return new int[0];
    }

    private static void appendBlockActionPredicate(SqlBuilder sb, int[] actions, List<Integer> actionList,
            EntityActionFilter entityActionFilter, DatabaseType type) {
        if (entityActionFilter == EntityActionFilter.DEFAULT) {
            sb.appendIntList("action", actions, false, type);
            return;
        }
        int[] nonEntity = collectNonEntityActions(actions);
        int[] placedEntityTypes = placedEntityTypeIdArray();
        boolean includePlacedSpawn = entityActionFilter.includesPlacedSpawn(actionList, false);
        boolean includeSpawnedEntity = entityActionFilter.includesSpawnedEntity(actionList, false);
        boolean includeVehicleKill = entityActionFilter.includesVehicleKill(actionList, false);
        boolean includeKilledEntity = entityActionFilter.includesKilledEntity(actionList, false);

        boolean hasSpawn = includePlacedSpawn || includeSpawnedEntity;
        boolean hasKill = includeVehicleKill || includeKilledEntity;
        if (nonEntity.length == 0 && !hasSpawn && !hasKill) {
            sb.append("action = ?").addInt(-1);
            return;
        }
        sb.append('(');
        boolean first = true;
        if (nonEntity.length > 0) {
            sb.appendIntList("action", nonEntity, false, type);
            first = false;
        }
        if (hasSpawn) {
            if (!first) {
                sb.append(" OR ");
            }
            appendEntityActionClause(sb, LookupActions.ENTITY_SPAWN, includePlacedSpawn, includeSpawnedEntity, placedEntityTypes, type);
            first = false;
        }
        if (hasKill) {
            if (!first) {
                sb.append(" OR ");
            }
            appendEntityActionClause(sb, LookupActions.ENTITY_KILL, includeVehicleKill, includeKilledEntity, placedEntityTypes, type);
        }
        sb.append(')');
    }

    private static int[] collectNonEntityActions(int[] actions) {
        List<Integer> nonEntity = new ArrayList<>();
        for (int act : actions) {
            if (act != LookupActions.ENTITY_KILL && act != LookupActions.ENTITY_SPAWN) {
                nonEntity.add(Integer.valueOf(act));
            }
        }
        return toIntArray(nonEntity);
    }

    static void appendEntityActionClause(SqlBuilder sb, int action, boolean includePlaced, boolean includeOther,
            int[] placedEntityTypes, DatabaseType type) {
        if (includePlaced && includeOther) {
            sb.append("action = ?").addInt(action);
        }
        else {
            sb.append("(action = ? AND ").addInt(action);
            sb.appendIntList("type", placedEntityTypes, !includePlaced, type);
            sb.append(')');
        }
    }

    private static void appendSourceTypePredicate(SqlBuilder sb, boolean restrictTypes, int[] include, int[] exclude,
            boolean hasExclude, DatabaseType type, boolean typeAlreadyBoundByLateral) {
        if (restrictTypes && !typeAlreadyBoundByLateral) {
            sb.append(" AND ");
            if (include.length == 0) {
                sb.append("1=0");
            }
            else {
                sb.appendIntList("type", include, false, type);
            }
        }
        if (exclude.length > 0) {
            sb.append(" AND ");
            sb.appendIntList("type", exclude, true, type);
        }
        else if (hasExclude) {
            sb.append(" AND type IS NOT NULL");
        }
    }

    private static void appendBlockTypePredicate(SqlBuilder sb, FilterContext ctx, boolean typeAlreadyBoundByLateral) {
        int[] entityActions = new int[] { LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN };
        if (ctx.restrictTypes) {
            appendBlockTypeIncludePredicate(sb, ctx, entityActions, typeAlreadyBoundByLateral);
        }
        appendBlockTypeExcludePredicates(sb, ctx, entityActions);
    }

    private static void appendBlockTypeIncludePredicate(SqlBuilder sb, FilterContext ctx, int[] entityActions,
            boolean typeAlreadyBoundByLateral) {
        if (ctx.includeBlockArr.length == 0 && ctx.includeEntityArr.length == 0) {
            sb.append(" AND 1=0");
            return;
        }
        if (typeAlreadyBoundByLateral) {
            appendLateralBoundBlockTypeInclude(sb, ctx, entityActions);
            return;
        }
        sb.append(" AND ");
        if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length > 0) {
            int[] unionTypes = unionIntArrays(ctx.includeBlockArr, ctx.includeEntityArr);
            sb.appendIntList("type", unionTypes, false, ctx.type);
            sb.append(" AND ");
        }
        sb.append('(');
        boolean first = true;
        if (ctx.includeBlockArr.length > 0) {
            sb.append('(');
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" AND ");
            sb.appendIntList("type", ctx.includeBlockArr, false, ctx.type);
            sb.append(')');
            first = false;
        }
        if (ctx.includeEntityArr.length > 0) {
            if (!first) {
                sb.append(" OR ");
            }
            sb.append('(');
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" AND ");
            sb.appendIntList("type", ctx.includeEntityArr, false, ctx.type);
            sb.append(')');
        }
        sb.append(')');
    }

    private static void appendLateralBoundBlockTypeInclude(SqlBuilder sb, FilterContext ctx, int[] entityActions) {
        if (ctx.includeBlockArr.length > 0 && ctx.includeEntityArr.length == 0) {
            sb.append(" AND ");
            sb.appendIntList("action", entityActions, true, ctx.type);
        }
        else if (ctx.includeEntityArr.length > 0 && ctx.includeBlockArr.length == 0) {
            sb.append(" AND ");
            sb.appendIntList("action", entityActions, false, ctx.type);
        }
        else {
            sb.append(" AND ((");
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" AND ");
            sb.appendIntList("type", ctx.includeBlockArr, false, ctx.type);
            sb.append(") OR (");
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" AND ");
            sb.appendIntList("type", ctx.includeEntityArr, false, ctx.type);
            sb.append("))");
        }
    }

    private static void appendBlockTypeExcludePredicates(SqlBuilder sb, FilterContext ctx, int[] entityActions) {
        if (ctx.excludeBlockArr.length > 0) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" OR ");
            sb.appendIntList("type", ctx.excludeBlockArr, true, ctx.type);
            sb.append(')');
        }
        else if (ctx.hasExcludeMaterial) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, false, ctx.type);
            sb.append(" OR type IS NOT NULL)");
        }
        if (ctx.excludeEntityArr.length > 0) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" OR ");
            sb.appendIntList("type", ctx.excludeEntityArr, true, ctx.type);
            sb.append(')');
        }
        else if (ctx.hasExcludeEntity) {
            sb.append(" AND (");
            sb.appendIntList("action", entityActions, true, ctx.type);
            sb.append(" OR type IS NOT NULL)");
        }
    }

    static int[] placedEntityTypeIdArray() {
        Set<Integer> ids = EntitySpawnTracking.getPlacedEntityTypeIds();
        if (ids.isEmpty()) {
            return new int[] { 0 };
        }
        int[] result = new int[ids.size()];
        int i = 0;
        for (Integer id : ids) {
            result[i++] = id.intValue();
        }
        return result;
    }

    static int[] toIntArray(List<Integer> list) {
        if (list.isEmpty()) {
            return new int[0];
        }
        int[] result = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            result[i] = list.get(i).intValue();
        }
        return result;
    }

    private static long[] toLongArray(Collection<Long> values) {
        if (values == null || values.isEmpty()) {
            return new long[0];
        }
        long[] result = new long[values.size()];
        int i = 0;
        for (Long value : values) {
            result[i++] = value.longValue();
        }
        return result;
    }

    static UUID[] uuidsToArray(Set<UUID> uuids) {
        if (uuids == null || uuids.isEmpty()) {
            return new UUID[0];
        }
        return uuids.toArray(new UUID[0]);
    }
}
