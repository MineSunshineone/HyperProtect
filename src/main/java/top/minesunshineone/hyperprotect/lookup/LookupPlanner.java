package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.LookupRaw.*;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendBlockArmInUnion;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendBlockSelect;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendEntityArmInUnion;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendLateralGridArm;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendLateralKeyArm;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendMultiRareActionUnion;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendPostgresSplitBlockArms;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendSingleSelectFromAndWhere;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.appendUnionArm;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.hasGridHeapFilters;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.isGridTableLateralEligible;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.isSingleOrMultiCellGridLookup;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.prependNearCandidateCte;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.qualifyOuterOrder;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.resolveMultiKeyLateralSpec;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.resolveMultiRareActionClauses;
import static top.minesunshineone.hyperprotect.lookup.LookupArms.selectColumnsForSingleTable;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.isDrivenByRollbackState;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.resolveEntitySpawns;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.resolveEntitySpawnsFromContext;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.resolvedMetaColumnForTable;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.rolledBackOutputColumn;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.toIntArray;
import static top.minesunshineone.hyperprotect.lookup.LookupPredicates.uuidsToArray;
import static top.minesunshineone.hyperprotect.lookup.LookupSummarySql.appendPostgresSummaryBlockArm;
import static top.minesunshineone.hyperprotect.lookup.LookupSummarySql.appendPostgresSummaryEntityContainerArm;
import static top.minesunshineone.hyperprotect.lookup.LookupSummarySql.appendPostgresSummaryTxnArm;
import static top.minesunshineone.hyperprotect.lookup.LookupSummarySql.buildPostgresSummarySql;
import static top.minesunshineone.hyperprotect.lookup.LookupSummarySql.buildSummarySql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

/** Resolves command filters and chooses the row, summary or winner-hydration plan. */
public final class LookupPlanner {
    private LookupPlanner() {}

    public enum Mode { ROWS, COUNT, SUMMARY, SUMMARY_COUNT, SUMMARY_PAGE }
    public record Bounds(boolean empty, boolean hasTightenedBounds, long minTimeInclusive, long maxTimeInclusive) {
        static final Bounds NONE = new Bounds(false, false, 0, 0);
    }
    public static final class SpawnCache { private ResolvedEntitySpawns result; }
    public record Request(Mode mode, int limitOffset, int limitCount, boolean restrictWorld, boolean lookup,
            Integer entityContainerId, LookupRollbackState rollbackState, LookupCursor cursor, int cursorOffset,
            int explicitWorldId, SpawnCache entitySpawnCache, Bounds rolledBackTimeBounds) {}
    public record HydrationTableSpec(int tblValue, String baseTable, String cols, boolean gridIndexed) {}
    public record Plan(BoundSql sql, List<HydrationTableSpec> tables, boolean rollback, String metadata) {
        static Plan singleStep(BoundSql sql) { return new Plan(sql, null, false, null); }
    }

    enum LateralKeyMode {
        NONE, USER, TYPE
    }

    record LateralKeySpec(LateralKeyMode mode, String column, int[] values) {
    }

    record ResolvedEntitySpawns(boolean isResolved, int[] entitySpawnRowIds, long[] spawnBlockRowIds,
            long[] blockTimeHints) {
        static final ResolvedEntitySpawns UNRESOLVED = new ResolvedEntitySpawns(false, new int[0], new long[0], new long[0]);
        boolean hasEntitySpawns() { return entitySpawnRowIds.length > 0; }
        boolean hasSpawnBlocks() { return spawnBlockRowIds.length > 0; }
    }

    record NamedCte(String name, BoundSql query) {
    }



    public static Plan buildLookupPlan(Connection connection, CommandSender user, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext,
            Location location, Integer[] radius, long startTime, long endTime, Request options,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        boolean restrictWorld = options.restrictWorld;
        boolean lookup = options.lookup;
        boolean count = options.mode == Mode.COUNT;
        boolean countGroups = options.mode == Mode.SUMMARY_COUNT;
        boolean includeGroupCount = options.mode == Mode.SUMMARY_PAGE;
        boolean summary = options.mode == Mode.SUMMARY || countGroups || includeGroupCount;
        Integer entityContainerId = options.entityContainerId;
        LookupRollbackState rollbackState = options.rollbackState;
        LookupCursor cursor = options.cursor;
        int explicitWorldId = options.explicitWorldId;
        int limitOffset = options.limitOffset;
        int limitCount = options.limitCount;
        boolean useKeyset = !summary && !count && cursor != null && limitCount > 0;
        boolean applyCountCursor = count && !summary && cursor != null;
        LookupCursor effectiveCursor = (useKeyset || applyCountCursor) ? cursor : null;

        Set<UUID> loadedEntityUuids = entityContext.getLoadedEntityUuids();
        Set<UUID> loadedEntityCandidates = entityContext.getLoadedEntityCandidates();
        List<Integer> validActions = Arrays.asList(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.INTERACTION, LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN);
        boolean containerLookup = actionList.contains(LookupActions.CONTAINER) || actionList.contains(LookupActions.INSPECT_CONTAINER);
        boolean chatLookup = !containerLookup && actionList.contains(LookupActions.CHAT);
        boolean commandLookup = !containerLookup && actionList.contains(LookupActions.COMMAND);
        boolean messageLookup = chatLookup || commandLookup;
        boolean sessionLookup = !containerLookup && !messageLookup && actionList.contains(LookupActions.SESSION);
        boolean usernameLookup = !containerLookup && !messageLookup && !sessionLookup && actionList.contains(LookupActions.USERNAME);
        boolean signLookup = !containerLookup && !messageLookup && !sessionLookup && !usernameLookup && actionList.contains(LookupActions.SIGN);
        boolean unsupportedLocation = usernameLookup && (restrictWorld || radius != null || explicitWorldId > 0);
        if (usernameLookup) {
            restrictWorld = false;
            radius = null;
            explicitWorldId = 0;
        }
        if (radius != null || explicitWorldId > 0) {
            restrictWorld = true;
        }
        boolean requiresLocationWorld = restrictWorld || (radius == null && actionList.contains(LookupActions.INSPECT_CONTAINER) && entityContainerId == null);
        int locationWorldId = explicitWorldId > 0 ? explicitWorldId : -1;
        if (requiresLocationWorld && locationWorldId < 0) {
            if (location == null || location.getWorld() == null) {
                throw new IllegalArgumentException("Unable to resolve lookup world");
            }
            locationWorldId = WorldUtils.getWorldId(location.getWorld().getName());
        }
        Integer[] sourceBounds = radius;
        if (sourceBounds == null && actionList.contains(LookupActions.INSPECT_CONTAINER) && entityContainerId == null) {
            sourceBounds = new Integer[] {
                    0,
                    (int) Math.floor(location.getX()),
                    (int) Math.ceil(location.getX()),
                    location.getBlockY(),
                    location.getBlockY(),
                    (int) Math.floor(location.getZ()),
                    (int) Math.ceil(location.getZ())
            };
        }

        boolean inventoryQuery = LookupActions.isInventoryLookup(actionList);
        boolean standardActionLookup = !containerLookup && !actionList.contains(LookupActions.ITEM)
                && !chatLookup && !commandLookup && !sessionLookup && !usernameLookup && !signLookup;

        // Determine primary table
        String queryTable = "block";
        if (containerLookup) {
            queryTable = "container";
        }
        else if (chatLookup || commandLookup) {
            queryTable = (!chatLookup && commandLookup) ? "command" : "chat";
        }
        else if (sessionLookup) {
            queryTable = "session";
        }
        else if (usernameLookup) {
            queryTable = "username_log";
        }
        else if (signLookup) {
            queryTable = "sign";
        }
        else if (actionList.contains(LookupActions.ITEM)) {
            queryTable = "item";
        }

        boolean includeEntityInteractions = !summary && lookup && standardActionLookup && (actionList.isEmpty() || actionList.contains(LookupActions.INTERACTION));
        boolean includeEntityContainers = entityContainerId != null || actionList.contains(LookupActions.CONTAINER) || inventoryQuery || (lookup && actionList.isEmpty());
        boolean includeEntitySpawnLocations = !summary && entityActionFilter.includesAnySpawn(actionList, lookup || Config.getGlobal().ROLLBACK_ENTITIES);
        boolean entitySpawnLocation = restrictWorld && locationWorldId > 0 && includeEntitySpawnLocations && "block".equals(queryTable);
        boolean entityContainerLocation = restrictWorld && locationWorldId > 0 && includeEntityContainers;
        boolean entityInteractionLocation = restrictWorld && locationWorldId > 0 && includeEntityInteractions;
        boolean entitySpawnRadius = entitySpawnLocation && radius != null;
        boolean entityContainerRadius = entityContainerLocation && radius != null;
        boolean currentEntityRadius = !lookup && (entitySpawnRadius || entityContainerRadius);

        int[] includedUserIds = resolveUserIds(connection, usernameLookup, checkUsers);
        int[] excludedUserIds = resolveExcludedUserIds(connection, usernameLookup, excludeUserList);
        boolean hasExcludeUsersFilter = !usernameLookup && !excludeUserList.isEmpty();

        List<Integer> includeBlockIds = new ArrayList<>();
        List<Integer> includeEntityIds = new ArrayList<>();
        net.coreprotect.model.lookup.RowAmountRange amountRange = null;
        LookupCursor windowTail = null;
        boolean restrictTypes = false;
        for (Object restrictTarget : restrictList) {
            if (restrictTarget instanceof top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance.WindowBoundary boundary) {
                windowTail = boundary.tail();
            }
            else if (restrictTarget instanceof net.coreprotect.model.lookup.RowAmountRange range) {
                amountRange = range;
            }
            else if (restrictTarget instanceof Material) {
                restrictTypes = true;
                addMaterialTypeIds(includeBlockIds, (Material) restrictTarget);
            }
            else if (restrictTarget instanceof EntityType) {
                restrictTypes = true;
                addEntityTypeIds(includeEntityIds, (EntityType) restrictTarget);
            }
            else if (restrictTarget instanceof String) {
                restrictTypes = true;
                addTypeId(includeBlockIds, MaterialUtils.getBlockId((String) restrictTarget, false));
            }
        }
        int[] includeBlockArr = toIntArray(includeBlockIds);
        int[] includeEntityArr = toIntArray(includeEntityIds);

        List<Integer> excludeBlockIds = new ArrayList<>();
        List<Integer> excludeEntityIds = new ArrayList<>();
        boolean hasExcludeMaterial = false;
        boolean hasExcludeEntity = false;
        for (Object restrictTarget : excludeList.keySet()) {
            if (restrictTarget instanceof Material) {
                hasExcludeMaterial = true;
                addMaterialTypeIds(excludeBlockIds, (Material) restrictTarget);
            }
            else if (restrictTarget instanceof EntityType) {
                hasExcludeEntity = true;
                addEntityTypeIds(excludeEntityIds, (EntityType) restrictTarget);
            }
            else if (restrictTarget instanceof String) {
                hasExcludeMaterial = true;
                addTypeId(excludeBlockIds, MaterialUtils.getBlockId((String) restrictTarget, false));
            }
        }
        int[] excludeBlockArr = toIntArray(excludeBlockIds);
        int[] excludeEntityArr = toIntArray(excludeEntityIds);

        int[] itemExcludeActions = ((lookup && actionList.isEmpty()) || (actionList.contains(LookupActions.ITEM) && actionList.size() == 1))
                ? new int[] {
                        ItemTransactionActions.BREAK,
                        ItemTransactionActions.DESTROY,
                        ItemTransactionActions.CREATE,
                        ItemTransactionActions.SELL,
                        ItemTransactionActions.BUY
                }
                : new int[0];

        int[] resolvedActions = resolveActionIds(actionList, validActions);
        boolean validAction = resolvedActions.length > 0;
        UUID[] loadedCandidatesArr = uuidsToArray(loadedEntityCandidates);
        UUID[] loadedUuidsArr = uuidsToArray(loadedEntityUuids);

        // Pre-resolve username lookup UUIDs once
        Set<String> includedUsernameUuids = Collections.emptySet();
        boolean usernameCheckNonGlobal = false;
        Set<String> excludedUsernameUuids = Collections.emptySet();
        if (usernameLookup) {
            usernameCheckNonGlobal = !checkUsers.contains("#global")
                    && checkUsers.stream().anyMatch(name -> !"#container".equals(name));
            if (usernameCheckNonGlobal) {
                includedUsernameUuids = resolveUsernameUuids(connection, checkUsers);
            }
            excludedUsernameUuids = resolveUsernameUuids(connection, excludeUserList);
        }

        // Pre-resolve spatial hp_entity_spawn rows once on PostgreSQL/TimescaleDB to eliminate
        // full-hypertable Arm-2 scans and Hypercore-blocking OR subqueries.
        // For world-only block-spawn lookups (radius == null without entity_container/entity_interaction),
        // restrict to cross-world movers (wid <> current_wid) because Arm 1 already covers every event
        // recorded in locationWorldId. Entity container/interaction lookups must NOT filter wid <> current_wid
        // because an entity spawned in A, interacted with in B, and returned to A has wid == current_wid.
        boolean crossWorldOnly = type.isPostgreSQL() && lookup && radius == null
                && !entityContainerLocation && !entityInteractionLocation;
        ResolvedEntitySpawns resolvedEntitySpawns = ResolvedEntitySpawns.UNRESOLVED;
        if (type.isPostgreSQL()
                && (entitySpawnLocation || entityContainerLocation || entityInteractionLocation)) {
            SpawnCache spawnCache = options.entitySpawnCache;
            if (spawnCache != null && spawnCache.result != null) {
                resolvedEntitySpawns = spawnCache.result;
            }
            else if (entityContext != null && entityContext.isOverflowed() && radius != null) {
                resolvedEntitySpawns = ResolvedEntitySpawns.UNRESOLVED;
            }
            else if (entityContext != null && entityContext.isReusable() && radius != null) {
                resolvedEntitySpawns = resolveEntitySpawnsFromContext(entityContext, locationWorldId, radius,
                        currentEntityRadius, loadedEntityUuids, loadedEntityCandidates);
            }
            else if (connection != null) {
                resolvedEntitySpawns = resolveEntitySpawns(connection, prefix, type, locationWorldId, radius,
                        currentEntityRadius, crossWorldOnly, loadedCandidatesArr, loadedUuidsArr);
            }
            if (spawnCache != null) {
                spawnCache.result = resolvedEntitySpawns;
            }
        }

        boolean multiArmSplitBlock;
        if (type.isPostgreSQL()) {
            if (!entitySpawnLocation || !queryTable.equals("block") || summary) {
                multiArmSplitBlock = false;
            }
            else if (resolvedEntitySpawns.isResolved()) {
                multiArmSplitBlock = resolvedEntitySpawns.hasSpawnBlocks();
            }
            else {
                // Fallback (connection == null or > ENTITY_SPAWN_PRERESOLVE_LIMIT): split into 2 UNION ALL arms
                // so spatial Hypercore grid_x/grid_z pushdown is never blocked by OR.
                multiArmSplitBlock = true;
            }
        }
        else {
            multiArmSplitBlock = entitySpawnRadius && queryTable.equals("block") && !summary
                    && (includedUserIds.length == 0 || ((long) radius[2] - radius[1] <= 50 && (long) radius[6] - radius[5] <= 50))
                    && (count || limitCount < 0 || includedUserIds.length == 0);
        }

        String blockIndexHint = "";
        if (type.isMySQL() && queryTable.equals("block") && !multiArmSplitBlock) {
            if (!entitySpawnRadius && radius != null && ((long) radius[2] - radius[1]) <= 50 && ((long) radius[6] - radius[5]) <= 50) {
                blockIndexHint = "USE INDEX(wid) ";
            }
            else if (includedUserIds.length > 0) {
                blockIndexHint = "USE INDEX(user) ";
            }
            else if (includeBlockArr.length > 0 || includeEntityArr.length > 0) {
                blockIndexHint = "USE INDEX(type) ";
            }
            else if (restrictWorld && !entitySpawnLocation) {
                blockIndexHint = "USE INDEX(wid) ";
            }
        }

        Bounds rolledBackBounds = options.rolledBackTimeBounds;
        if (rolledBackBounds != null && rolledBackBounds.empty()) {
            return Plan.singleStep(BoundSql.emptyShortCircuit(emptySqlForMode(options.mode, type)));
        }

        int countLimit = (count && limitCount > 0) ? Math.min(limitCount, COUNT_CAP + 1) : (COUNT_CAP + 1);
        FilterContext ctx = new FilterContext(
                prefix, type, lookup, count, countLimit, summary, restrictWorld, locationWorldId, radius, sourceBounds, location,
                actionList, entityActionFilter, standardActionLookup, inventoryQuery, validAction, resolvedActions,
                itemExcludeActions, usernameLookup, messageLookup, sessionLookup, signLookup, unsupportedLocation,
                checkUuids, usernameCheckNonGlobal, includedUsernameUuids, excludedUsernameUuids,
                includedUserIds, excludedUserIds, hasExcludeUsersFilter,
                restrictTypes, includeBlockArr, includeEntityArr, excludeBlockArr, excludeEntityArr,
                hasExcludeMaterial, hasExcludeEntity, startTime, endTime, rollbackState,
                rolledBackBounds != null ? rolledBackBounds : Bounds.NONE,
                entityContainerId, entitySpawnLocation, entityContainerLocation, entityInteractionLocation,
                currentEntityRadius, crossWorldOnly, loadedCandidatesArr, loadedUuidsArr, resolvedEntitySpawns, messageFilters,
                effectiveCursor, multiArmSplitBlock, blockIndexHint);
        ctx.amountRange = amountRange;
        ctx.windowTail = windowTail;

        boolean pgRollbackState = useRollbackStateTable(type);
        boolean pgPerArmSummary = summary && type.isPostgreSQL();
        boolean deferMeta = type.isPostgreSQL() && !count && !summary;
        String userColumn = type.getUserColumn();
        boolean useUnion = false;
        boolean cursorAppliedInArms = false;
        boolean hasRollbackStatusOutput = false;
        boolean allArmsDrivenByRollback = false;
        short singleRollbackTableId = -1;
        String singleTableName = queryTable;
        String resolvedMetaColumn = null;

        int effectiveKeysetOffset = useKeyset ? Math.max(0, options.cursorOffset) : 0;
        long innerUnionLimit = (!summary && !count && limitCount > 0)
                ? (useKeyset ? ((long) effectiveKeysetOffset + limitCount) : ((long) Math.max(0, limitOffset) + limitCount))
                : -1L;

        boolean e2GridCovered = isSingleOrMultiCellGridLookup(ctx) && innerUnionLimit > 0L && !hasGridHeapFilters(ctx);
        boolean useUnifiedE2 = false;
        List<HydrationTableSpec> e2HydrationTables = null;
        String winnerGridCols = "time,rowid as id,wid,grid_x,grid_z";
        String winnerNonGridCols = "time,rowid as id,wid,0 as grid_x,0 as grid_z";

        SqlBuilder assembled = new SqlBuilder();
        String queryOrder = count ? "" : " ORDER BY " + ConfigHandler.getDescendingEventOrder();
        if (!count) {
            if (lookup) {
                queryOrder = " ORDER BY time DESC, id DESC";
            }
            else if (type.isPostgreSQL()) {
                queryOrder = multiArmSplitBlock ? " ORDER BY time DESC, id DESC" : " ORDER BY time DESC, rowid DESC";
            }
            else if (multiArmSplitBlock) {
                queryOrder = " ORDER BY id DESC";
            }
        }

        if (chatLookup && commandLookup) {
            useUnion = true;
            String cols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",message" + (isPluginChannelPlayer(user) ? ",wid,x,y,z" : ""));
            appendUnionArm(assembled, false, 0, cols, "chat", "", ctx, innerUnionLimit, false);
            appendUnionArm(assembled, true, 1, cols, "command", "", ctx, innerUnionLimit, false);
            if (!count) {
                queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
            }
        }
        else if ((lookup && actionList.isEmpty()) || (inventoryQuery && !actionList.contains(LookupActions.BLOCK_BREAK))) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColBlock = needRsTableId ? "," + ROLLBACK_TABLE_BLOCK + "::smallint as rs_table_id" : "";
            String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColItem = needRsTableId ? "," + ROLLBACK_TABLE_ITEM + "::smallint as rs_table_id" : "";

            String blockCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type," + (inventoryQuery ? "1" : "-1") + " as amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata") + ",data," + (inventoryQuery ? "1" : "-1") + " as amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColBlock);
            String containerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
            String entityContainerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
            String itemCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColItem);

            if (pgPerArmSummary) {
                appendPostgresSummaryBlockArm(assembled, false, ctx, inventoryQuery);
                appendPostgresSummaryTxnArm(assembled, true, "container", ctx, false);
                appendPostgresSummaryEntityContainerArm(assembled, true, ctx);
                appendPostgresSummaryTxnArm(assembled, true, "item", ctx, true);
            }
            else {
                useUnifiedE2 = e2GridCovered && !allArmsDrivenByRollback;
                String blockArmCols = useUnifiedE2 ? winnerGridCols : blockCols;
                String containerArmCols = useUnifiedE2 ? winnerGridCols : containerCols;
                String entityContainerArmCols = useUnifiedE2 ? winnerGridCols : entityContainerCols;
                String itemArmCols = useUnifiedE2 ? winnerGridCols : itemCols;

                appendBlockArmInUnion(assembled, false, blockArmCols, ctx, innerUnionLimit, inventoryQuery);
                appendUnionArm(assembled, true, 1, containerArmCols, "container", "", ctx, innerUnionLimit, false);
                appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_CONTAINER, entityContainerArmCols, "entity_container", ctx, innerUnionLimit);
                appendUnionArm(assembled, true, 2, itemArmCols, "item", "", ctx, innerUnionLimit, true);
                if (!count) {
                    queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                }
                String interactionCols = null;
                if (includeEntityInteractions) {
                    String rsColInteraction = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_INTERACTION + "::smallint as rs_table_id" : "";
                    interactionCols = count ? "1 as hit"
                            : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "NULL::bigint as meta_id,metadata as raw_metadata" : "metadata") + ",action as data,-1 as amount," + LookupActions.INTERACTION + " as action," + rolledBackCol + ",entity_spawn_rowid" + rsColInteraction);
                    appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_INTERACTION, useUnifiedE2 ? winnerNonGridCols : interactionCols, "entity_interaction", ctx, innerUnionLimit);
                }
                if (useUnifiedE2) {
                    e2HydrationTables = new ArrayList<>(5);
                    e2HydrationTables.add(new HydrationTableSpec(0, "block", blockCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(1, "container", containerCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container", entityContainerCols, true));
                    e2HydrationTables.add(new HydrationTableSpec(2, "item", itemCols, true));
                    if (includeEntityInteractions) {
                        e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_INTERACTION, "entity_interaction", interactionCols, false));
                    }
                }
            }
        }
        else if (inventoryQuery) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
            String rsColItem = needRsTableId ? "," + ROLLBACK_TABLE_ITEM + "::smallint as rs_table_id" : "";

            String containerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
            String entityContainerCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
            String itemCols = count ? "1 as hit"
                    : summary ? (userColumn + ",type,amount,action")
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,data as raw_metadata" : "data as metadata") + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColItem);

            if (pgPerArmSummary) {
                appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                appendPostgresSummaryEntityContainerArm(assembled, true, ctx);
                appendPostgresSummaryTxnArm(assembled, true, "item", ctx, true);
            }
            else {
                appendUnionArm(assembled, false, 1, containerCols, "container", "", ctx, innerUnionLimit, false);
                appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_CONTAINER, entityContainerCols, "entity_container", ctx, innerUnionLimit);
                appendUnionArm(assembled, true, 2, itemCols, "item", "", ctx, innerUnionLimit, true);
                if (!count) {
                    queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                }
            }
        }
        else if (containerLookup) {
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean singleContainerOnly = entityContainerId == null && !includeEntityContainers;
            boolean splitEntityContainer = type.isPostgreSQL() && ctx.entityContainerLocation && lookup
                    && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
            boolean singleEntityContainerOnly = entityContainerId != null && includeEntityContainers && !splitEntityContainer;
            if (singleContainerOnly) {
                useUnion = false;
                singleTableName = "container";
                singleRollbackTableId = hasRollbackStatusOutput ? ROLLBACK_TABLE_CONTAINER : -1;
                String containerCols = count ? "1 as hit"
                        : summary ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid");
                if (pgPerArmSummary) {
                    appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                }
                else if (e2GridCovered && !allArmsDrivenByRollback) {
                    useUnifiedE2 = true;
                    if (isGridTableLateralEligible("container", ctx, innerUnionLimit)) {
                        appendLateralGridArm(assembled, 0, winnerGridCols, "container", ctx, innerUnionLimit, false, false, false, false);
                        cursorAppliedInArms = true;
                    }
                    else {
                        appendSingleSelectFromAndWhere(assembled, 0, winnerGridCols, "container", "", ctx, false, false);
                        if (useKeyset) {
                            assembled.append(" AND ");
                            appendKeysetPredicate(assembled, "time", "rowid", null, cursor, type);
                            cursorAppliedInArms = true;
                        }
                    }
                    e2HydrationTables = List.of(new HydrationTableSpec(0, "container", containerCols, true));
                }
                else if (isGridTableLateralEligible("container", ctx, innerUnionLimit)) {
                    appendLateralGridArm(assembled, 0, containerCols, "container", ctx, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else {
                    LateralKeySpec keySpec = resolveMultiKeyLateralSpec("container", ctx, innerUnionLimit);
                    if (keySpec != null) {
                        appendLateralKeyArm(assembled, 0, containerCols, "container", ctx, keySpec, innerUnionLimit, false, false, false, false);
                        cursorAppliedInArms = true;
                    }
                    else {
                        appendSingleSelectFromAndWhere(assembled, 0, containerCols, "container", "", ctx, false, false);
                        if (!count && isDrivenByRollbackState("container", ctx)) {
                            queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                        }
                    }
                }
            }
            else if (singleEntityContainerOnly) {
                useUnion = false;
                singleTableName = "entity_container";
                singleRollbackTableId = hasRollbackStatusOutput ? ROLLBACK_TABLE_ENTITY_CONTAINER : -1;
                String entityContainerCols = count ? "1 as hit"
                        : summary ? (userColumn + ",type,amount,action")
                        : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid");
                if (pgPerArmSummary) {
                    appendPostgresSummaryTxnArm(assembled, false, "entity_container", ctx, false);
                }
                else {
                    appendSingleSelectFromAndWhere(assembled, InventorySources.ENTITY_CONTAINER, entityContainerCols, "entity_container", "", ctx, false, false);
                    if (!count && isDrivenByRollbackState("entity_container", ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
            else {
                useUnion = true;
                boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
                String rsColContainer = needRsTableId ? "," + ROLLBACK_TABLE_CONTAINER + "::smallint as rs_table_id" : "";
                String rsColEntityContainer = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_CONTAINER + "::smallint as rs_table_id" : "";
                if (pgPerArmSummary) {
                    boolean addedFirst = false;
                    if (entityContainerId == null) {
                        appendPostgresSummaryTxnArm(assembled, false, "container", ctx, false);
                        addedFirst = true;
                    }
                    if (includeEntityContainers) {
                        appendPostgresSummaryEntityContainerArm(assembled, addedFirst, ctx);
                    }
                }
                else {
                    useUnifiedE2 = e2GridCovered && entityContainerId == null && !allArmsDrivenByRollback;
                    boolean addedFirst = false;
                    String containerCols = null;
                    String entityContainerCols = null;
                    if (entityContainerId == null) {
                        containerCols = count ? "1 as hit"
                                : summary ? (userColumn + ",type,amount,action")
                                : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColContainer);
                        appendUnionArm(assembled, false, 0, useUnifiedE2 ? winnerGridCols : containerCols, "container", "", ctx, innerUnionLimit, false);
                        addedFirst = true;
                    }
                    if (includeEntityContainers) {
                        entityContainerCols = count ? "1 as hit"
                                : summary ? (userColumn + ",type,amount,action")
                                : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,metadata as raw_metadata" : "metadata") + ",data,amount,action," + rolledBackCol + ",entity_spawn_rowid" + rsColEntityContainer);
                        appendEntityArmInUnion(assembled, addedFirst, InventorySources.ENTITY_CONTAINER, useUnifiedE2 ? winnerGridCols : entityContainerCols, "entity_container", ctx, innerUnionLimit);
                    }
                    if (!count) {
                        queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
                    }
                    if (useUnifiedE2) {
                        e2HydrationTables = new ArrayList<>(2);
                        e2HydrationTables.add(new HydrationTableSpec(0, "container", containerCols, true));
                        if (includeEntityContainers) {
                            e2HydrationTables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container", entityContainerCols, true));
                        }
                    }
                }
            }
        }
        else if (includeEntityInteractions) {
            useUnion = true;
            hasRollbackStatusOutput = !count && !summary;
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            resolvedMetaColumn = deferMeta ? "metadata" : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            boolean needRsTableId = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
            String rsColBlock = needRsTableId ? "," + ROLLBACK_TABLE_BLOCK + "::smallint as rs_table_id" : "";
            String rsColInteraction = needRsTableId ? "," + ROLLBACK_TABLE_ENTITY_INTERACTION + "::smallint as rs_table_id" : "";
            String blockCols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata") + ",data,-1 as amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsColBlock);
            String interactionCols = count ? "1 as hit"
                    : ("rowid as id,time," + userColumn + ",wid,x,y,z,type," + (deferMeta ? "NULL::bigint as meta_id,metadata as raw_metadata" : "metadata") + ",action as data,-1 as amount," + LookupActions.INTERACTION + " as action," + rolledBackCol + ",entity_spawn_rowid" + rsColInteraction);
            appendBlockArmInUnion(assembled, false, blockCols, ctx, innerUnionLimit, false);
            appendEntityArmInUnion(assembled, true, InventorySources.ENTITY_INTERACTION, interactionCols, "entity_interaction", ctx, innerUnionLimit);
            if (!count) {
                queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
            }
        }
        else {
            hasRollbackStatusOutput = !count && !summary
                    && ("block".equals(queryTable) || "container".equals(queryTable) || "item".equals(queryTable) || "sign".equals(queryTable));
            allArmsDrivenByRollback = pgRollbackState && hasRollbackStatusOutput && rollbackState == LookupRollbackState.ROLLED_BACK;
            singleRollbackTableId = hasRollbackStatusOutput ? rollbackStateTableId(queryTable) : -1;
            resolvedMetaColumn = deferMeta ? resolvedMetaColumnForTable(queryTable) : null;
            String rolledBackCol = rolledBackOutputColumn(pgRollbackState, allArmsDrivenByRollback);
            String cols = selectColumnsForSingleTable(queryTable, user, userColumn, rolledBackCol, deferMeta, summary, lookup, count);

            if (pgPerArmSummary) {
                if ("block".equals(queryTable)) {
                    appendPostgresSummaryBlockArm(assembled, false, ctx, false);
                }
                else {
                    appendPostgresSummaryTxnArm(assembled, false, queryTable, ctx, "item".equals(queryTable));
                }
            }
            else if ("block".equals(queryTable)) {
                List<BoundSql> rareActionClauses;
                LateralKeySpec keySpec;
                if (multiArmSplitBlock && type.isPostgreSQL()) {
                    appendPostgresSplitBlockArms(assembled, false, cols, ctx, innerUnionLimit, false, false);
                    cursorAppliedInArms = true;
                }
                else if (isGridTableLateralEligible("block", ctx, innerUnionLimit)
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendLateralGridArm(assembled, 0, cols, "block", ctx, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else if ((keySpec = resolveMultiKeyLateralSpec("block", ctx, innerUnionLimit)) != null
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendLateralKeyArm(assembled, 0, cols, "block", ctx, keySpec, innerUnionLimit, false, false, false, false);
                    cursorAppliedInArms = true;
                }
                else if (!(rareActionClauses = resolveMultiRareActionClauses(ctx, innerUnionLimit)).isEmpty()
                        && (!ctx.entitySpawnLocation || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks()))) {
                    appendMultiRareActionUnion(assembled, false, cols, ctx, rareActionClauses, innerUnionLimit, false);
                    cursorAppliedInArms = true;
                }
                else {
                    appendBlockSelect(assembled, cols, ctx, false, false);
                    if (multiArmSplitBlock && count && effectiveCursor != null) {
                        cursorAppliedInArms = true;
                    }
                    if (!count && !multiArmSplitBlock && isDrivenByRollbackState("block", ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
            else if (isGridTableLateralEligible(queryTable, ctx, innerUnionLimit)) {
                appendLateralGridArm(assembled, 0, cols, queryTable, ctx, innerUnionLimit, false, "item".equals(queryTable), false, false);
                cursorAppliedInArms = true;
            }
            else {
                LateralKeySpec keySpec = resolveMultiKeyLateralSpec(queryTable, ctx, innerUnionLimit);
                if (keySpec != null) {
                    appendLateralKeyArm(assembled, 0, cols, queryTable, ctx, keySpec, innerUnionLimit, false, "item".equals(queryTable), false, false);
                    cursorAppliedInArms = true;
                }
                else {
                    appendSingleSelectFromAndWhere(assembled, 0, cols, queryTable, "", ctx, false, "item".equals(queryTable));
                    if (!count && isDrivenByRollbackState(queryTable, ctx)) {
                        queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
                    }
                }
            }
        }

        if (summary) {
            if (pgPerArmSummary) {
                return Plan.singleStep(prependNearCandidateCte(
                        buildPostgresSummarySql(assembled.build(), useUnion || ctx.summaryMultipleArms, countGroups, includeGroupCount, limitOffset, limitCount, type),
                        ctx));
            }
            return Plan.singleStep(prependNearCandidateCte(
                    buildSummarySql(assembled.build(), inventoryQuery, countGroups, includeGroupCount, limitOffset, limitCount, type),
                    ctx));
        }

        if (count) {
            if (!useUnion && effectiveCursor != null && !cursorAppliedInArms) {
                assembled.append(multiArmSplitBlock ? " WHERE " : " AND ");
                boolean driven = !multiArmSplitBlock && isDrivenByRollbackState(singleTableName, ctx);
                String timeCol = driven ? "rs.event_time" : "time";
                String idCol = driven ? "rs.event_rowid" : (multiArmSplitBlock ? "id" : "rowid");
                if (lookup || type.isPostgreSQL()) {
                    appendKeysetPredicate(assembled, timeCol, idCol, null, effectiveCursor, type);
                }
                else {
                    assembled.append(idCol).append(" < ?").addLong(effectiveCursor.getRowId());
                }
            }
            SqlBuilder bounded = new SqlBuilder();
            bounded.append("SELECT tbl, COUNT(*) AS count FROM (SELECT tbl FROM (").append(assembled)
                    .append(") AS candidates LIMIT ? ) AS capped GROUP BY tbl").addInt(ctx.countLimit);
            return Plan.singleStep(prependNearCandidateCte(bounded.build(), ctx));
        }

        boolean joinRollbackOuter = pgRollbackState && hasRollbackStatusOutput && !allArmsDrivenByRollback;
        boolean willWrapOuter = type.isPostgreSQL() && (joinRollbackOuter || resolvedMetaColumn != null);

        if (useUnifiedE2 && e2HydrationTables != null && !e2HydrationTables.isEmpty()) {
            // 2-step Java hydration: Step 1 selects ONLY the <= limitCount winning keys without planning
            // hydration hypertables, item_meta_map, or rollback_state. Step 2 hydrates only the winning tbl(s)
            // with literal [min_time, max_time] chunk pruning.
            SqlBuilder winnersSql = new SqlBuilder();
            winnersSql.append("SELECT tbl AS w_tbl,time AS w_time,id AS w_id,wid AS w_wid,grid_x AS w_grid_x,grid_z AS w_grid_z FROM (")
                    .append(assembled).append(") AS hp_all_candidates").append(queryOrder);
            if (useKeyset) {
                if (effectiveKeysetOffset > 0) {
                    winnersSql.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(effectiveKeysetOffset);
                }
                else {
                    winnersSql.append(" LIMIT ?").addInt(limitCount);
                }
            }
            else if (limitCount > -1) {
                if (limitOffset > -1) {
                    winnersSql.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
                }
                else {
                    winnersSql.append(" LIMIT ?").addInt(limitCount);
                }
            }
            return new Plan(prependNearCandidateCte(winnersSql.build(), ctx), e2HydrationTables, joinRollbackOuter, resolvedMetaColumn);
        }

        // UNION arms apply their full cursor before their local LIMIT. Single-table
        // detail pages (and PostgreSQL replay queries) use chronological order; MySQL replay keeps row order.
        if (!useUnion && useKeyset && !cursorAppliedInArms) {
            assembled.append(multiArmSplitBlock ? " WHERE " : " AND ");
            boolean driven = !multiArmSplitBlock && isDrivenByRollbackState(singleTableName, ctx);
            String timeCol = driven ? "rs.event_time" : "time";
            String idCol = driven ? "rs.event_rowid" : (multiArmSplitBlock ? "id" : "rowid");
            if (lookup || type.isPostgreSQL()) {
                appendKeysetPredicate(assembled, timeCol, idCol, null, cursor, type);
            }
            else {
                assembled.append(idCol).append(" < ?").addLong(cursor.getRowId());
            }
        }

        boolean hasLimit = useKeyset || limitCount > -1;
        if (hasLimit || !willWrapOuter) {
            assembled.append(queryOrder);
        }
        if (useKeyset) {
            if (effectiveKeysetOffset > 0) {
                assembled.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(effectiveKeysetOffset);
            }
            else {
                assembled.append(" LIMIT ?").addInt(limitCount);
            }
        }
        else if (limitCount > -1) {
            if (limitOffset > -1) {
                assembled.append(" LIMIT ? OFFSET ?").addInt(limitCount).addInt(limitOffset);
            }
            else {
                assembled.append(" LIMIT ?").addInt(limitCount);
            }
        }

        BoundSql finalSql = assembled.build();
        if (willWrapOuter) {
            String outerOrder = useUnion ? " ORDER BY q.time DESC, q.tbl DESC, q.id DESC" : qualifyOuterOrder(queryOrder);
            finalSql = wrapWithRollbackStateJoin(finalSql, joinRollbackOuter,
                    useUnion ? (short) -1 : singleRollbackTableId, resolvedMetaColumn, outerOrder, prefix, type);
        }
        return Plan.singleStep(prependNearCandidateCte(finalSql, ctx));
    }

    private static String emptySqlForMode(Mode mode, DatabaseType type) {
        String userColumn = type.getUserColumn();
        switch (mode) {
            case COUNT:
                return "SELECT 0 AS tbl, 0::bigint AS count WHERE 1=0";
            case SUMMARY_COUNT:
                return "SELECT 0::bigint AS count";
            case SUMMARY:
                return "SELECT 0 AS " + userColumn + ", 0 AS type, 0::bigint AS removed_amount, 0::bigint AS placed_amount, 0::bigint AS amount WHERE 1=0";
            case SUMMARY_PAGE:
                return "SELECT 0 AS " + userColumn + ", 0 AS type, 0::bigint AS removed_amount, 0::bigint AS placed_amount, 0::bigint AS amount, 0::bigint AS total_count, 0::bigint AS total_record_rows WHERE 1=0";
            default:
                return "SELECT 1 WHERE 1=0";
        }
    }

    private static int[] resolveUserIds(Connection connection, boolean usernameLookup, List<String> checkUsers) throws SQLException {
        if (usernameLookup || checkUsers == null || checkUsers.isEmpty() || checkUsers.contains("#global")) {
            return new int[0];
        }
        List<Integer> ids = new ArrayList<>(checkUsers.size());
        for (String checkUser : checkUsers) {
            if (!"#container".equals(checkUser)) {
                ids.add(UserStatement.findId(connection, checkUser));
            }
        }
        return toIntArray(ids);
    }

    private static int[] resolveExcludedUserIds(Connection connection, boolean usernameLookup, List<String> excludeUsers) throws SQLException {
        if (usernameLookup || excludeUsers == null || excludeUsers.isEmpty()) {
            return new int[0];
        }
        List<Integer> ids = new ArrayList<>(excludeUsers.size());
        for (String excludeTarget : excludeUsers) {
            int userId = UserStatement.findId(connection, excludeTarget);
            if (userId >= 0) {
                ids.add(userId);
            }
        }
        return toIntArray(ids);
    }

    private static Set<String> resolveUsernameUuids(Connection connection, List<String> users) throws SQLException {
        Set<String> result = new LinkedHashSet<>();
        if (users == null) {
            return result;
        }
        for (String name : users) {
            if ("#container".equals(name) || "#global".equals(name)) {
                continue;
            }
            String uuid = UserStatement.getUuid(connection, name);
            if (uuid != null && !uuid.isEmpty()) {
                result.add(uuid);
            }
        }
        return result;
    }

    private static int[] resolveActionIds(List<Integer> actionList, List<Integer> validActions) {
        if (actionList == null || actionList.isEmpty()) {
            return new int[0];
        }
        List<Integer> resolved = new ArrayList<>();
        for (Integer actionTarget : actionList) {
            if (!validActions.contains(actionTarget)) {
                continue;
            }
            int target = actionTarget.intValue();
            if (actionList.contains(LookupActions.ITEM) && !actionList.contains(LookupActions.CONTAINER)) {
                if (target == ItemTransactionActions.REMOVE && !actionList.contains(ItemTransactionActions.DROP)) {
                    target = ItemTransactionActions.DROP;
                }
                else if (target == ItemTransactionActions.ADD && !actionList.contains(ItemTransactionActions.PICKUP)) {
                    target = ItemTransactionActions.PICKUP;
                }
            }
            resolved.add(target);

            if (LookupActions.isInventoryLookup(actionList)) {
                if (target == ItemTransactionActions.REMOVE) {
                    resolved.add(ItemTransactionActions.PICKUP);
                    resolved.add(ItemTransactionActions.REMOVE_ENDER);
                    resolved.add(ItemTransactionActions.CREATE);
                    resolved.add(ItemTransactionActions.BUY);
                }
                if (target == ItemTransactionActions.ADD) {
                    resolved.add(ItemTransactionActions.DROP);
                    resolved.add(ItemTransactionActions.ADD_ENDER);
                    resolved.add(ItemTransactionActions.THROW);
                    resolved.add(ItemTransactionActions.SHOOT);
                    resolved.add(ItemTransactionActions.BREAK);
                    resolved.add(ItemTransactionActions.DESTROY);
                    resolved.add(ItemTransactionActions.SELL);
                }
            }
            else if (actionList.contains(LookupActions.ITEM) && !actionList.contains(LookupActions.CONTAINER)) {
                if (target == ItemTransactionActions.DROP) {
                    resolved.add(ItemTransactionActions.ADD_ENDER);
                    resolved.add(ItemTransactionActions.THROW);
                    resolved.add(ItemTransactionActions.SHOOT);
                }
                if (target == ItemTransactionActions.PICKUP) {
                    resolved.add(ItemTransactionActions.REMOVE_ENDER);
                }
            }
        }
        return toIntArray(resolved);
    }

    private static void addEntityTypeIds(List<Integer> target, EntityType type) {
        for (int id : EntityUtils.getEntityIds(type)) {
            addTypeId(target, id);
        }
    }

    private static void addMaterialTypeIds(List<Integer> target, Material material) {
        addTypeId(target, MaterialUtils.getBlockId(material.name(), false));
        int legacyId = BukkitAdapter.ADAPTER.getLegacyBlockId(material);
        if (legacyId > 0) {
            addTypeId(target, legacyId);
        }
    }

    private static void addTypeId(List<Integer> target, int id) {
        if (id >= 0) {
            target.add(id);
        }
    }

    public static void appendUnionArmCursor(SqlBuilder target, int source, String timeCol, String idCol, LookupCursor cursor, DatabaseType type) {
        // Sort tuple: (time, source, rowid) DESC. Source is constant within this arm.
        if (source == cursor.getSource()) {
            appendKeysetPredicate(target, timeCol, idCol, null, cursor, type);
        }
        else {
            target.append(source < cursor.getSource() ? timeCol + " <= ?" : timeCol + " < ?").addLong(cursor.getTime());
        }
    }

    static void appendMessageFiltersToBuilder(SqlBuilder sb, List<String> messageFilters, String table, DatabaseType type) {
        if (messageFilters == null || messageFilters.isEmpty()) {
            return;
        }
        List<String> included = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        for (String filter : messageFilters) {
            if (filter != null && filter.startsWith("-")) {
                excluded.add(filter.substring(1));
            }
            else if (filter != null) {
                included.add(filter);
            }
        }
        List<String> bindings = new ArrayList<>();
        String fragment = appendMessageFilters("", included, excluded, table, bindings, type);
        sb.append(fragment);
        for (String binding : bindings) {
            sb.addString(binding);
        }
    }

    static int[] unionIntArrays(int[] first, int[] second) {
        Set<Integer> merged = new LinkedHashSet<>(first.length + second.length);
        for (int v : first) {
            merged.add(v);
        }
        for (int v : second) {
            merged.add(v);
        }
        int[] result = new int[merged.size()];
        int i = 0;
        for (Integer v : merged) {
            result[i++] = v.intValue();
        }
        return result;
    }

    static int[] distinctInts(int[] values) {
        if (values == null || values.length <= 1) {
            return values == null ? new int[0] : values;
        }
        Set<Integer> seen = new LinkedHashSet<>(values.length);
        for (int v : values) {
            seen.add(v);
        }
        if (seen.size() == values.length) {
            return values;
        }
        int[] result = new int[seen.size()];
        int i = 0;
        for (Integer v : seen) {
            result[i++] = v.intValue();
        }
        return result;
    }


    public static String rolledBackExprForSign(String column, boolean lookup) {
        return "," + column + (lookup ? "" : ",action,color,color_secondary,data,waxed");
    }

}
