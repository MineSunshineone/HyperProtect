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



    private static final String WINNER_GRID_COLS = "time,rowid as id,wid,grid_x,grid_z";
    private static final String WINNER_NON_GRID_COLS = "time,rowid as id,wid,0 as grid_x,0 as grid_z";

    private record ModeFlags(boolean count, boolean countGroups, boolean includeGroupCount, boolean summary,
            boolean useKeyset, LookupCursor effectiveCursor, int effectiveKeysetOffset, long innerUnionLimit,
            int countLimit) {
    }

    private record ActionFlags(boolean containerLookup, boolean chatLookup, boolean commandLookup,
            boolean messageLookup, boolean sessionLookup, boolean usernameLookup, boolean signLookup,
            boolean inventoryQuery, boolean standardActionLookup, String queryTable) {
    }

    private record SpatialScope(boolean restrictWorld, Integer[] radius, Integer[] sourceBounds, int locationWorldId,
            boolean unsupportedLocation) {
    }

    private record EntityScopeFlags(boolean includeEntityInteractions, boolean includeEntityContainers,
            boolean entitySpawnLocation, boolean entityContainerLocation, boolean entityInteractionLocation,
            boolean entitySpawnRadius, boolean currentEntityRadius, boolean crossWorldOnly) {
    }

    private record TargetRestrictions(int[] includeBlockArr, int[] includeEntityArr, boolean restrictTypes,
            net.coreprotect.model.lookup.RowAmountRange amountRange, LookupCursor windowTail) {
    }

    private record TargetExclusions(int[] excludeBlockArr, int[] excludeEntityArr, boolean hasExcludeMaterial,
            boolean hasExcludeEntity) {
    }

    private record UsernameFilter(boolean checkNonGlobal, Set<String> includedUuids, Set<String> excludedUuids) {
    }

    private static final class AssemblyState {
        final FilterContext ctx;
        final ModeFlags modeFlags;
        final ActionFlags actionFlags;
        final EntityScopeFlags entityFlags;
        final Request options;
        final boolean messageCoordinates;
        final boolean pgRollbackState;
        final boolean pgPerArmSummary;
        final boolean deferMeta;
        final String userColumn;
        final boolean e2GridCovered;

        final SqlBuilder assembled = new SqlBuilder();
        boolean useUnion;
        boolean cursorAppliedInArms;
        boolean hasRollbackStatusOutput;
        boolean allArmsDrivenByRollback;
        short singleRollbackTableId = -1;
        String singleTableName;
        String resolvedMetaColumn;
        boolean useUnifiedE2;
        List<HydrationTableSpec> e2HydrationTables;
        String queryOrder;

        AssemblyState(FilterContext ctx, ModeFlags modeFlags, ActionFlags actionFlags,
                EntityScopeFlags entityFlags, Request options, boolean messageCoordinates) {
            this.ctx = ctx;
            this.modeFlags = modeFlags;
            this.actionFlags = actionFlags;
            this.entityFlags = entityFlags;
            this.options = options;
            this.messageCoordinates = messageCoordinates;
            this.pgRollbackState = useRollbackStateTable(ctx.type);
            this.pgPerArmSummary = ctx.summary && ctx.type.isPostgreSQL();
            this.deferMeta = ctx.type.isPostgreSQL() && !ctx.count && !ctx.summary;
            this.userColumn = ctx.type.getUserColumn();
            this.e2GridCovered = isSingleOrMultiCellGridLookup(ctx)
                    && modeFlags.innerUnionLimit() > 0L
                    && !hasGridHeapFilters(ctx);
            this.singleTableName = actionFlags.queryTable();
            this.queryOrder = initialQueryOrder(ctx);
        }

        String initStandardRollbackAndMeta() {
            this.hasRollbackStatusOutput = !this.ctx.count && !this.ctx.summary;
            this.allArmsDrivenByRollback = this.pgRollbackState
                    && this.hasRollbackStatusOutput
                    && this.options.rollbackState == LookupRollbackState.ROLLED_BACK;
            this.resolvedMetaColumn = this.deferMeta ? "metadata" : null;
            return rolledBackOutputColumn(this.pgRollbackState, this.allArmsDrivenByRollback);
        }

        boolean needsRsTableIdColumn() {
            return this.pgRollbackState && this.hasRollbackStatusOutput && !this.allArmsDrivenByRollback;
        }
    }

    public static Plan buildLookupPlan(Connection connection, boolean messageCoordinates, List<String> checkUuids, List<String> checkUsers,
            List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList,
            EntityActionFilter entityActionFilter, List<String> messageFilters, EntityLookupContext entityContext,
            Location location, Integer[] radius, long startTime, long endTime, Request options,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        ModeFlags modeFlags = resolveModeFlags(options);
        ActionFlags actionFlags = classifyActionFlags(actionList);
        SpatialScope spatial = resolveSpatialScope(actionFlags.usernameLookup(), actionList, location, radius, options);
        EntityScopeFlags entityFlags = resolveEntityScopeFlags(modeFlags.summary(), options, actionFlags,
               entityActionFilter, actionList, spatial, type);

        int[] includedUserIds = resolveUserIds(connection, actionFlags.usernameLookup(), checkUsers);
        int[] excludedUserIds = resolveExcludedUserIds(connection, actionFlags.usernameLookup(), excludeUserList);
        boolean hasExcludeUsersFilter = !actionFlags.usernameLookup() && !excludeUserList.isEmpty();

        TargetRestrictions restrictions = parseRestrictTargets(restrictList);
        TargetExclusions exclusions = parseExcludeTargets(excludeList);
        int[] itemExcludeActions = resolveItemExcludeActions(options.lookup, actionList);

        List<Integer> validActions = Arrays.asList(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE,
                LookupActions.INTERACTION, LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN);
        int[] resolvedActions = resolveActionIds(actionList, validActions);
        Set<UUID> loadedEntityUuids = entityContext.getLoadedEntityUuids();
        Set<UUID> loadedEntityCandidates = entityContext.getLoadedEntityCandidates();
        UUID[] loadedCandidatesArr = uuidsToArray(loadedEntityCandidates);
        UUID[] loadedUuidsArr = uuidsToArray(loadedEntityUuids);

        UsernameFilter usernameFilter = resolveUsernameFilter(connection, actionFlags.usernameLookup(), checkUsers,
                excludeUserList);
        ResolvedEntitySpawns resolvedEntitySpawns = preResolveEntitySpawns(connection, prefix, type, entityContext,
                spatial, entityFlags, options.entitySpawnCache, loadedEntityUuids, loadedEntityCandidates,
                loadedCandidatesArr, loadedUuidsArr);

        Bounds rolledBackBounds = options.rolledBackTimeBounds;
        if (rolledBackBounds != null && rolledBackBounds.empty()) {
            return Plan.singleStep(BoundSql.emptyShortCircuit(emptySqlForMode(options.mode, type)));
        }

        FilterContext ctx = createFilterContext(prefix, type, options, modeFlags, actionFlags, spatial, entityFlags,
                checkUuids, usernameFilter, includedUserIds, excludedUserIds, hasExcludeUsersFilter, restrictions,
                exclusions, resolvedActions, itemExcludeActions, startTime, endTime, loadedCandidatesArr,
                loadedUuidsArr, resolvedEntitySpawns, messageFilters, entityActionFilter, actionList, location);

        AssemblyState state = new AssemblyState(ctx, modeFlags, actionFlags, entityFlags, options, messageCoordinates);
        assembleLookupArms(state);
        if (modeFlags.summary()) {
            return buildSummaryPlan(state);
        }
        if (modeFlags.count()) {
            return buildCountPlan(state);
        }
        return buildRowsPlan(state);
    }

    private static ModeFlags resolveModeFlags(Request options) {
        boolean count = options.mode == Mode.COUNT;
        boolean countGroups = options.mode == Mode.SUMMARY_COUNT;
        boolean includeGroupCount = options.mode == Mode.SUMMARY_PAGE;
        boolean summary = options.mode == Mode.SUMMARY || countGroups || includeGroupCount;
        boolean useKeyset = !summary && !count && options.cursor != null && options.limitCount > 0;
        boolean applyCountCursor = count && !summary && options.cursor != null;
        LookupCursor effectiveCursor = (useKeyset || applyCountCursor) ? options.cursor : null;
        int effectiveKeysetOffset = useKeyset ? Math.max(0, options.cursorOffset) : 0;
        long innerUnionLimit = resolveInnerUnionLimit(summary, count, useKeyset, effectiveKeysetOffset,
                options.limitOffset, options.limitCount);
        int countLimit = resolveCountLimit(count, options.limitCount);
        return new ModeFlags(count, countGroups, includeGroupCount, summary, useKeyset, effectiveCursor,
                effectiveKeysetOffset, innerUnionLimit, countLimit);
    }

    private static long resolveInnerUnionLimit(boolean summary, boolean count, boolean useKeyset,
            int effectiveKeysetOffset, int limitOffset, int limitCount) {
        if (summary || count || limitCount <= 0) {
            return -1L;
        }
        long offset = useKeyset ? effectiveKeysetOffset : Math.max(0, limitOffset);
        return offset + limitCount;
    }

    private static int resolveCountLimit(boolean count, int limitCount) {
        return (count && limitCount > 0) ? Math.min(limitCount, COUNT_CAP + 1) : (COUNT_CAP + 1);
    }

    private static ActionFlags classifyActionFlags(List<Integer> actionList) {
        boolean inventoryQuery = LookupActions.isInventoryLookup(actionList);
        boolean containerLookup = actionList.contains(LookupActions.CONTAINER)
                || actionList.contains(LookupActions.INSPECT_CONTAINER);
        if (containerLookup) {
            return new ActionFlags(true, false, false, false, false, false, false, inventoryQuery, false, "container");
        }
        boolean chatLookup = actionList.contains(LookupActions.CHAT);
        boolean commandLookup = actionList.contains(LookupActions.COMMAND);
        if (chatLookup || commandLookup) {
            return new ActionFlags(false, chatLookup, commandLookup, true, false, false, false, inventoryQuery, false,
                    chatLookup ? "chat" : "command");
        }
        if (actionList.contains(LookupActions.SESSION)) {
            return new ActionFlags(false, false, false, false, true, false, false, inventoryQuery, false, "session");
        }
        if (actionList.contains(LookupActions.USERNAME)) {
            return new ActionFlags(false, false, false, false, false, true, false, inventoryQuery, false,
                    "username_log");
        }
        if (actionList.contains(LookupActions.SIGN)) {
            return new ActionFlags(false, false, false, false, false, false, true, inventoryQuery, false, "sign");
        }
        boolean hasItem = actionList.contains(LookupActions.ITEM);
        return new ActionFlags(false, false, false, false, false, false, false, inventoryQuery, !hasItem,
                hasItem ? "item" : "block");
    }

    private static SpatialScope resolveSpatialScope(boolean usernameLookup, List<Integer> actionList,
            Location location, Integer[] radius, Request options) {
        boolean restrictWorld = options.restrictWorld;
        int explicitWorldId = options.explicitWorldId;
        boolean hasSpatialInput = restrictWorld || radius != null || explicitWorldId > 0;
        boolean unsupportedLocation = usernameLookup && hasSpatialInput;
        if (usernameLookup) {
            return new SpatialScope(false, null, null, -1, unsupportedLocation);
        }
        if (radius != null || explicitWorldId > 0) {
            restrictWorld = true;
        }
        boolean inspectBlockPoint = radius == null
                && options.entityContainerId == null
                && actionList.contains(LookupActions.INSPECT_CONTAINER);
        int locationWorldId = resolveLocationWorldId(explicitWorldId, restrictWorld || inspectBlockPoint, location);
        Integer[] sourceBounds = inspectBlockPoint ? buildPointSourceBounds(location) : radius;
        return new SpatialScope(restrictWorld, radius, sourceBounds, locationWorldId, false);
    }

    private static int resolveLocationWorldId(int explicitWorldId, boolean requiresLocationWorld, Location location) {
        int locationWorldId = explicitWorldId > 0 ? explicitWorldId : -1;
        if (requiresLocationWorld && locationWorldId < 0) {
            if (location == null || location.getWorld() == null) {
                throw new IllegalArgumentException("Unable to resolve lookup world");
            }
            return WorldUtils.getWorldId(location.getWorld().getName());
        }
        return locationWorldId;
    }

    private static Integer[] buildPointSourceBounds(Location location) {
        return new Integer[] {
                0,
                (int) Math.floor(location.getX()),
                (int) Math.ceil(location.getX()),
                location.getBlockY(),
                location.getBlockY(),
                (int) Math.floor(location.getZ()),
                (int) Math.ceil(location.getZ())
        };
    }

    private static EntityScopeFlags resolveEntityScopeFlags(boolean summary, Request options, ActionFlags actionFlags,
            EntityActionFilter entityActionFilter, List<Integer> actionList, SpatialScope spatial, DatabaseType type) {
        boolean lookup = options.lookup;
        boolean includeEntityInteractions = shouldIncludeEntityInteractions(summary, lookup,
                actionFlags.standardActionLookup(), actionList);
        boolean includeEntityContainers = shouldIncludeEntityContainers(options.entityContainerId, lookup,
                actionFlags.inventoryQuery(), actionList);
        boolean includeEntitySpawnLocations = !summary
                && entityActionFilter.includesAnySpawn(actionList, lookup || Config.getGlobal().ROLLBACK_ENTITIES);
        boolean inValidWorld = spatial.restrictWorld() && spatial.locationWorldId() > 0;
        boolean entitySpawnLocation = inValidWorld
                && includeEntitySpawnLocations
                && "block".equals(actionFlags.queryTable());
        boolean entityContainerLocation = inValidWorld && includeEntityContainers;
        boolean entityInteractionLocation = inValidWorld && includeEntityInteractions;
        boolean entitySpawnRadius = entitySpawnLocation && spatial.radius() != null;
        boolean entityContainerRadius = entityContainerLocation && spatial.radius() != null;
        boolean currentEntityRadius = !lookup && (entitySpawnRadius || entityContainerRadius);
        boolean crossWorldOnly = isCrossWorldOnly(type, lookup, spatial.radius(), entityContainerLocation,
                entityInteractionLocation);
        return new EntityScopeFlags(includeEntityInteractions, includeEntityContainers, entitySpawnLocation,
                entityContainerLocation, entityInteractionLocation, entitySpawnRadius, currentEntityRadius,
                crossWorldOnly);
    }

    private static boolean shouldIncludeEntityInteractions(boolean summary, boolean lookup,
            boolean standardActionLookup, List<Integer> actionList) {
        return !summary && lookup && standardActionLookup
                && (actionList.isEmpty() || actionList.contains(LookupActions.INTERACTION));
    }

    private static boolean shouldIncludeEntityContainers(Integer entityContainerId, boolean lookup,
            boolean inventoryQuery, List<Integer> actionList) {
        return entityContainerId != null
                || actionList.contains(LookupActions.CONTAINER)
                || inventoryQuery
                || (lookup && actionList.isEmpty());
    }

    private static boolean isCrossWorldOnly(DatabaseType type, boolean lookup, Integer[] radius,
            boolean entityContainerLocation, boolean entityInteractionLocation) {
        // For world-only block-spawn lookups (radius == null without entity_container/entity_interaction),
        // restrict to cross-world movers (wid <> current_wid) because Arm 1 already covers every event
        // recorded in locationWorldId.
        return type.isPostgreSQL() && lookup && radius == null
                && !entityContainerLocation && !entityInteractionLocation;
    }

    private static TargetRestrictions parseRestrictTargets(List<Object> restrictList) {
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
            else if (restrictTarget instanceof Material material) {
                restrictTypes = true;
                addMaterialTypeIds(includeBlockIds, material);
            }
            else if (restrictTarget instanceof EntityType entityType) {
                restrictTypes = true;
                addEntityTypeIds(includeEntityIds, entityType);
            }
            else if (restrictTarget instanceof String blockName) {
                restrictTypes = true;
                addTypeId(includeBlockIds, MaterialUtils.getBlockId(blockName, false));
            }
        }
        return new TargetRestrictions(toIntArray(includeBlockIds), toIntArray(includeEntityIds), restrictTypes,
                amountRange, windowTail);
    }

    private static TargetExclusions parseExcludeTargets(Map<Object, Boolean> excludeList) {
        List<Integer> excludeBlockIds = new ArrayList<>();
        List<Integer> excludeEntityIds = new ArrayList<>();
        boolean hasExcludeMaterial = false;
        boolean hasExcludeEntity = false;
        for (Object restrictTarget : excludeList.keySet()) {
            if (restrictTarget instanceof Material material) {
                hasExcludeMaterial = true;
                addMaterialTypeIds(excludeBlockIds, material);
            }
            else if (restrictTarget instanceof EntityType entityType) {
                hasExcludeEntity = true;
                addEntityTypeIds(excludeEntityIds, entityType);
            }
            else if (restrictTarget instanceof String blockName) {
                hasExcludeMaterial = true;
                addTypeId(excludeBlockIds, MaterialUtils.getBlockId(blockName, false));
            }
        }
        return new TargetExclusions(toIntArray(excludeBlockIds), toIntArray(excludeEntityIds),
                hasExcludeMaterial, hasExcludeEntity);
    }

    private static int[] resolveItemExcludeActions(boolean lookup, List<Integer> actionList) {
        boolean defaultLookup = lookup && actionList.isEmpty();
        boolean singleItemAction = actionList.size() == 1 && actionList.contains(LookupActions.ITEM);
        if (defaultLookup || singleItemAction) {
            return new int[] {
                    ItemTransactionActions.BREAK,
                    ItemTransactionActions.DESTROY,
                    ItemTransactionActions.CREATE,
                    ItemTransactionActions.SELL,
                    ItemTransactionActions.BUY
            };
        }
        return new int[0];
    }

    private static UsernameFilter resolveUsernameFilter(Connection connection, boolean usernameLookup,
            List<String> checkUsers, List<String> excludeUserList) throws SQLException {
        if (!usernameLookup) {
            return new UsernameFilter(false, Collections.emptySet(), Collections.emptySet());
        }
        boolean checkNonGlobal = !checkUsers.contains("#global")
                && checkUsers.stream().anyMatch(name -> !"#container".equals(name));
        Set<String> included = checkNonGlobal ? resolveUsernameUuids(connection, checkUsers) : Collections.emptySet();
        Set<String> excluded = resolveUsernameUuids(connection, excludeUserList);
        return new UsernameFilter(checkNonGlobal, included, excluded);
    }

    private static ResolvedEntitySpawns preResolveEntitySpawns(Connection connection, TablePrefix prefix,
            DatabaseType type, EntityLookupContext entityContext, SpatialScope spatial, EntityScopeFlags entityFlags,
            SpawnCache spawnCache, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates,
            UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr) throws SQLException {
        boolean needsEntityLocation = entityFlags.entitySpawnLocation()
                || entityFlags.entityContainerLocation()
                || entityFlags.entityInteractionLocation();
        if (!type.isPostgreSQL() || !needsEntityLocation) {
            return ResolvedEntitySpawns.UNRESOLVED;
        }
        ResolvedEntitySpawns resolved = computeEntitySpawns(connection, prefix, type, entityContext, spatial,
                entityFlags, spawnCache, loadedEntityUuids, loadedEntityCandidates, loadedCandidatesArr,
                loadedUuidsArr);
        if (spawnCache != null) {
            spawnCache.result = resolved;
        }
        return resolved;
    }

    private static ResolvedEntitySpawns computeEntitySpawns(Connection connection, TablePrefix prefix,
            DatabaseType type, EntityLookupContext entityContext, SpatialScope spatial, EntityScopeFlags entityFlags,
            SpawnCache spawnCache, Set<UUID> loadedEntityUuids, Set<UUID> loadedEntityCandidates,
            UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr) throws SQLException {
        if (spawnCache != null && spawnCache.result != null) {
            return spawnCache.result;
        }
        Integer[] radius = spatial.radius();
        if (entityContext != null && radius != null) {
            if (entityContext.isOverflowed()) {
                return ResolvedEntitySpawns.UNRESOLVED;
            }
            if (entityContext.isReusable()) {
                return resolveEntitySpawnsFromContext(entityContext, spatial.locationWorldId(), radius,
                        entityFlags.currentEntityRadius(), loadedEntityUuids, loadedEntityCandidates);
            }
        }
        if (connection != null) {
            return resolveEntitySpawns(connection, prefix, type, spatial.locationWorldId(), radius,
                    entityFlags.currentEntityRadius(), entityFlags.crossWorldOnly(), loadedCandidatesArr,
                    loadedUuidsArr);
        }
        return ResolvedEntitySpawns.UNRESOLVED;
    }

    private static boolean shouldSplitBlockMultiArm(DatabaseType type, String queryTable, boolean summary,
            boolean count, int limitCount, int includedUserCount, Integer[] radius,
            EntityScopeFlags entityFlags, ResolvedEntitySpawns resolvedEntitySpawns) {
        if (!"block".equals(queryTable) || summary) {
            return false;
        }
        if (type.isPostgreSQL()) {
            if (!entityFlags.entitySpawnLocation()) {
                return false;
            }
            return !resolvedEntitySpawns.isResolved() || resolvedEntitySpawns.hasSpawnBlocks();
        }
        if (!entityFlags.entitySpawnRadius()) {
            return false;
        }
        boolean userCompatible = includedUserCount == 0 || isSmallHorizontalRadius(radius);
        boolean limitCompatible = count || limitCount < 0 || includedUserCount == 0;
        return userCompatible && limitCompatible;
    }

    private static boolean isSmallHorizontalRadius(Integer[] radius) {
        return radius != null && ((long) radius[2] - radius[1]) <= 50L && ((long) radius[6] - radius[5]) <= 50L;
    }

    private static String resolveMysqlBlockIndexHint(DatabaseType type, String queryTable, boolean multiArmSplitBlock,
            EntityScopeFlags entityFlags, Integer[] radius, int includedUserCount,
            TargetRestrictions restrictions, boolean restrictWorld) {
        if (!type.isMySQL() || !"block".equals(queryTable) || multiArmSplitBlock) {
            return "";
        }
        if (!entityFlags.entitySpawnRadius() && isSmallHorizontalRadius(radius)) {
            return "USE INDEX(wid) ";
        }
        if (includedUserCount > 0) {
            return "USE INDEX(user) ";
        }
        if (restrictions.includeBlockArr().length > 0 || restrictions.includeEntityArr().length > 0) {
            return "USE INDEX(type) ";
        }
        if (restrictWorld && !entityFlags.entitySpawnLocation()) {
            return "USE INDEX(wid) ";
        }
        return "";
    }

    private static FilterContext createFilterContext(TablePrefix prefix, DatabaseType type, Request options,
            ModeFlags modeFlags, ActionFlags actionFlags, SpatialScope spatial, EntityScopeFlags entityFlags,
            List<String> checkUuids, UsernameFilter usernameFilter, int[] includedUserIds, int[] excludedUserIds,
            boolean hasExcludeUsersFilter, TargetRestrictions restrictions, TargetExclusions exclusions,
            int[] resolvedActions, int[] itemExcludeActions, long startTime, long endTime,
            UUID[] loadedCandidatesArr, UUID[] loadedUuidsArr, ResolvedEntitySpawns resolvedEntitySpawns,
            List<String> messageFilters, EntityActionFilter entityActionFilter, List<Integer> actionList,
            Location location) {
        boolean multiArmSplitBlock = shouldSplitBlockMultiArm(type, actionFlags.queryTable(), modeFlags.summary(),
                modeFlags.count(), options.limitCount, includedUserIds.length, spatial.radius(),
                entityFlags, resolvedEntitySpawns);
        String blockIndexHint = resolveMysqlBlockIndexHint(type, actionFlags.queryTable(), multiArmSplitBlock,
                entityFlags, spatial.radius(), includedUserIds.length, restrictions, spatial.restrictWorld());
        Bounds effectiveBounds = options.rolledBackTimeBounds != null ? options.rolledBackTimeBounds : Bounds.NONE;
        FilterContext ctx = new FilterContext(
                prefix, type, options.lookup, modeFlags.count(), modeFlags.countLimit(), modeFlags.summary(),
                spatial.restrictWorld(), spatial.locationWorldId(), spatial.radius(), spatial.sourceBounds(), location,
                actionList, entityActionFilter, actionFlags.standardActionLookup(), actionFlags.inventoryQuery(),
                resolvedActions.length > 0, resolvedActions, itemExcludeActions,
                actionFlags.usernameLookup(), actionFlags.messageLookup(), actionFlags.sessionLookup(),
                actionFlags.signLookup(), spatial.unsupportedLocation(),
                checkUuids, usernameFilter.checkNonGlobal(), usernameFilter.includedUuids(),
                usernameFilter.excludedUuids(), includedUserIds, excludedUserIds, hasExcludeUsersFilter,
                restrictions.restrictTypes(), restrictions.includeBlockArr(), restrictions.includeEntityArr(),
                exclusions.excludeBlockArr(), exclusions.excludeEntityArr(),
                exclusions.hasExcludeMaterial(), exclusions.hasExcludeEntity(),
                startTime, endTime, options.rollbackState, effectiveBounds,
                options.entityContainerId, entityFlags.entitySpawnLocation(), entityFlags.entityContainerLocation(),
                entityFlags.entityInteractionLocation(), entityFlags.currentEntityRadius(),
                entityFlags.crossWorldOnly(), loadedCandidatesArr, loadedUuidsArr, resolvedEntitySpawns,
                messageFilters, modeFlags.effectiveCursor(), multiArmSplitBlock, blockIndexHint);
        ctx.amountRange = restrictions.amountRange();
        ctx.windowTail = restrictions.windowTail();
        return ctx;
    }

    private static String initialQueryOrder(FilterContext ctx) {
        if (ctx.count) {
            return "";
        }
        if (ctx.lookup) {
            return " ORDER BY time DESC, id DESC";
        }
        if (ctx.type.isPostgreSQL()) {
            return ctx.multiArmSplitBlock ? " ORDER BY time DESC, id DESC" : " ORDER BY time DESC, rowid DESC";
        }
        if (ctx.multiArmSplitBlock) {
            return " ORDER BY id DESC";
        }
        return " ORDER BY " + ConfigHandler.getDescendingEventOrder();
    }

    private static void assembleLookupArms(AssemblyState state) {
        ActionFlags af = state.actionFlags;
        boolean defaultOrNonBreakInventory = (state.ctx.lookup && state.ctx.actionList.isEmpty())
                || (af.inventoryQuery() && !state.ctx.actionList.contains(LookupActions.BLOCK_BREAK));
        if (af.chatLookup() && af.commandLookup()) {
            assembleChatAndCommandUnion(state);
        }
        else if (defaultOrNonBreakInventory) {
            assembleUnifiedDefaultOrInventoryUnion(state);
        }
        else if (af.inventoryQuery()) {
            assembleInventoryTxnOnlyUnion(state);
        }
        else if (af.containerLookup()) {
            assembleContainerLookup(state);
        }
        else if (state.entityFlags.includeEntityInteractions()) {
            assembleBlockAndInteractionUnion(state);
        }
        else {
            assembleSingleTableLookup(state);
        }
    }

    private static void assembleChatAndCommandUnion(AssemblyState state) {
        state.useUnion = true;
        String coordCols = state.messageCoordinates ? ",wid,x,y,z" : "";
        String cols = state.ctx.count ? "1 as hit" : ("rowid as id,time," + state.userColumn + ",message" + coordCols);
        long armLimit = state.modeFlags.innerUnionLimit();
        appendUnionArm(state.assembled, false, 0, cols, "chat", "", state.ctx, armLimit, false);
        appendUnionArm(state.assembled, true, 1, cols, "command", "", state.ctx, armLimit, false);
        if (!state.ctx.count) {
            state.queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
        }
    }

    private static void assembleUnifiedDefaultOrInventoryUnion(AssemblyState state) {
        state.useUnion = true;
        String rolledBackCol = state.initStandardRollbackAndMeta();
        boolean inventoryQuery = state.actionFlags.inventoryQuery();
        if (state.pgPerArmSummary) {
            appendPostgresSummaryBlockArm(state.assembled, false, state.ctx, inventoryQuery);
            appendPostgresSummaryTxnArm(state.assembled, true, "container", state.ctx, false);
            appendPostgresSummaryEntityContainerArm(state.assembled, true, state.ctx);
            appendPostgresSummaryTxnArm(state.assembled, true, "item", state.ctx, true);
            return;
        }
        assembleUnifiedDefaultOrInventoryDetailArms(state, rolledBackCol, inventoryQuery);
    }

    private static void assembleUnifiedDefaultOrInventoryDetailArms(AssemblyState state, String rolledBackCol,
            boolean inventoryQuery) {
        boolean needRs = state.needsRsTableIdColumn();
        String blockCols = buildBlockArmCols(state, inventoryQuery ? "1" : "-1", rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_BLOCK));
        String containerCols = buildContainerArmCols(state, false, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_CONTAINER));
        String entityContainerCols = buildContainerArmCols(state, true, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ENTITY_CONTAINER));
        String itemCols = buildItemArmCols(state, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ITEM));

        boolean unifiedE2 = state.e2GridCovered && !state.allArmsDrivenByRollback;
        state.useUnifiedE2 = unifiedE2;
        long armLimit = state.modeFlags.innerUnionLimit();
        appendBlockArmInUnion(state.assembled, false, unifiedE2 ? WINNER_GRID_COLS : blockCols, state.ctx, armLimit,
                inventoryQuery);
        appendUnionArm(state.assembled, true, 1, unifiedE2 ? WINNER_GRID_COLS : containerCols, "container", "",
                state.ctx, armLimit, false);
        appendEntityArmInUnion(state.assembled, true, InventorySources.ENTITY_CONTAINER,
                unifiedE2 ? WINNER_GRID_COLS : entityContainerCols, "entity_container", state.ctx, armLimit);
        appendUnionArm(state.assembled, true, 2, unifiedE2 ? WINNER_GRID_COLS : itemCols, "item", "", state.ctx,
                armLimit, true);
        if (!state.ctx.count) {
            state.queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
        }
        String interactionCols = appendOptionalInteractionUnionArm(state, rolledBackCol, needRs, unifiedE2, armLimit);
        if (unifiedE2) {
            state.e2HydrationTables = buildUnifiedHydrationTables(blockCols, containerCols, entityContainerCols,
                    itemCols, interactionCols);
        }
    }

    private static String appendOptionalInteractionUnionArm(AssemblyState state, String rolledBackCol, boolean needRs,
            boolean unifiedE2, long armLimit) {
        if (!state.entityFlags.includeEntityInteractions()) {
            return null;
        }
        String interactionCols = buildInteractionArmCols(state, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ENTITY_INTERACTION));
        appendEntityArmInUnion(state.assembled, true, InventorySources.ENTITY_INTERACTION,
                unifiedE2 ? WINNER_NON_GRID_COLS : interactionCols, "entity_interaction", state.ctx, armLimit);
        return interactionCols;
    }

    private static List<HydrationTableSpec> buildUnifiedHydrationTables(String blockCols, String containerCols,
            String entityContainerCols, String itemCols, String interactionCols) {
        List<HydrationTableSpec> tables = new ArrayList<>(5);
        tables.add(new HydrationTableSpec(0, "block", blockCols, true));
        tables.add(new HydrationTableSpec(1, "container", containerCols, true));
        tables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container", entityContainerCols, true));
        tables.add(new HydrationTableSpec(2, "item", itemCols, true));
        if (interactionCols != null) {
            tables.add(new HydrationTableSpec(InventorySources.ENTITY_INTERACTION, "entity_interaction",
                    interactionCols, false));
        }
        return tables;
    }

    private static void assembleInventoryTxnOnlyUnion(AssemblyState state) {
        state.useUnion = true;
        String rolledBackCol = state.initStandardRollbackAndMeta();
        if (state.pgPerArmSummary) {
            appendPostgresSummaryTxnArm(state.assembled, false, "container", state.ctx, false);
            appendPostgresSummaryEntityContainerArm(state.assembled, true, state.ctx);
            appendPostgresSummaryTxnArm(state.assembled, true, "item", state.ctx, true);
            return;
        }
        boolean needRs = state.needsRsTableIdColumn();
        String containerCols = buildContainerArmCols(state, false, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_CONTAINER));
        String entityContainerCols = buildContainerArmCols(state, true, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ENTITY_CONTAINER));
        String itemCols = buildItemArmCols(state, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ITEM));
        long armLimit = state.modeFlags.innerUnionLimit();
        appendUnionArm(state.assembled, false, 1, containerCols, "container", "", state.ctx, armLimit, false);
        appendEntityArmInUnion(state.assembled, true, InventorySources.ENTITY_CONTAINER, entityContainerCols,
                "entity_container", state.ctx, armLimit);
        appendUnionArm(state.assembled, true, 2, itemCols, "item", "", state.ctx, armLimit, true);
        if (!state.ctx.count) {
            state.queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
        }
    }

    private static void assembleContainerLookup(AssemblyState state) {
        String rolledBackCol = state.initStandardRollbackAndMeta();
        Integer entityContainerId = state.options.entityContainerId;
        boolean includeEntityContainers = state.entityFlags.includeEntityContainers();
        if (entityContainerId == null && !includeEntityContainers) {
            assembleSingleContainerLookup(state, rolledBackCol);
            return;
        }
        if (isSingleEntityContainerOnly(state, entityContainerId, includeEntityContainers)) {
            assembleSingleEntityContainerLookup(state, rolledBackCol);
            return;
        }
        assembleMultiContainerUnion(state, rolledBackCol, entityContainerId, includeEntityContainers);
    }

    private static boolean isSingleEntityContainerOnly(AssemblyState state, Integer entityContainerId,
            boolean includeEntityContainers) {
        if (entityContainerId == null || !includeEntityContainers) {
            return false;
        }
        FilterContext ctx = state.ctx;
        boolean splitEntityContainer = ctx.type.isPostgreSQL() && ctx.entityContainerLocation && ctx.lookup
                && (!ctx.resolvedEntitySpawns.isResolved() || ctx.resolvedEntitySpawns.hasEntitySpawns());
        return !splitEntityContainer;
    }

    private static void assembleSingleContainerLookup(AssemblyState state, String rolledBackCol) {
        state.useUnion = false;
        state.singleTableName = "container";
        state.singleRollbackTableId = state.hasRollbackStatusOutput ? ROLLBACK_TABLE_CONTAINER : -1;
        String containerCols = buildContainerArmCols(state, false, rolledBackCol, "");
        if (state.pgPerArmSummary) {
            appendPostgresSummaryTxnArm(state.assembled, false, "container", state.ctx, false);
            return;
        }
        long armLimit = state.modeFlags.innerUnionLimit();
        if (state.e2GridCovered && !state.allArmsDrivenByRollback) {
            assembleSingleContainerE2(state, containerCols, armLimit);
            return;
        }
        appendSingleNonBlockTableArm(state, "container", containerCols, armLimit, false);
    }

    private static void assembleSingleContainerE2(AssemblyState state, String containerCols, long armLimit) {
        FilterContext ctx = state.ctx;
        state.useUnifiedE2 = true;
        if (isGridTableLateralEligible("container", ctx, armLimit)) {
            appendLateralGridArm(state.assembled, 0, WINNER_GRID_COLS, "container", ctx, armLimit, false, false, false,
                    false);
            state.cursorAppliedInArms = true;
        }
        else {
            appendSingleSelectFromAndWhere(state.assembled, 0, WINNER_GRID_COLS, "container", "", ctx, false, false);
            if (state.modeFlags.useKeyset()) {
                state.assembled.append(" AND ");
                appendKeysetPredicate(state.assembled, "time", "rowid", null, state.options.cursor, ctx.type);
                state.cursorAppliedInArms = true;
            }
        }
        state.e2HydrationTables = List.of(new HydrationTableSpec(0, "container", containerCols, true));
    }

    private static void assembleSingleEntityContainerLookup(AssemblyState state, String rolledBackCol) {
        state.useUnion = false;
        state.singleTableName = "entity_container";
        state.singleRollbackTableId = state.hasRollbackStatusOutput ? ROLLBACK_TABLE_ENTITY_CONTAINER : -1;
        String entityContainerCols = buildContainerArmCols(state, true, rolledBackCol, "");
        FilterContext ctx = state.ctx;
        if (state.pgPerArmSummary) {
            appendPostgresSummaryTxnArm(state.assembled, false, "entity_container", ctx, false);
            return;
        }
        appendSingleSelectFromAndWhere(state.assembled, InventorySources.ENTITY_CONTAINER, entityContainerCols,
                "entity_container", "", ctx, false, false);
        if (!ctx.count && isDrivenByRollbackState("entity_container", ctx)) {
            state.queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
        }
    }

    private static void assembleMultiContainerUnion(AssemblyState state, String rolledBackCol,
            Integer entityContainerId, boolean includeEntityContainers) {
        state.useUnion = true;
        if (state.pgPerArmSummary) {
            boolean addedFirst = false;
            if (entityContainerId == null) {
                appendPostgresSummaryTxnArm(state.assembled, false, "container", state.ctx, false);
                addedFirst = true;
            }
            if (includeEntityContainers) {
                appendPostgresSummaryEntityContainerArm(state.assembled, addedFirst, state.ctx);
            }
            return;
        }
        assembleMultiContainerDetailUnion(state, rolledBackCol, entityContainerId, includeEntityContainers);
    }

    private static void assembleMultiContainerDetailUnion(AssemblyState state, String rolledBackCol,
            Integer entityContainerId, boolean includeEntityContainers) {
        boolean needRs = state.needsRsTableIdColumn();
        boolean unifiedE2 = state.e2GridCovered && entityContainerId == null && !state.allArmsDrivenByRollback;
        state.useUnifiedE2 = unifiedE2;
        long armLimit = state.modeFlags.innerUnionLimit();
        boolean addedFirst = false;
        String containerCols = null;
        String entityContainerCols = null;
        if (entityContainerId == null) {
            containerCols = buildContainerArmCols(state, false, rolledBackCol,
                    rsTableIdSuffix(needRs, ROLLBACK_TABLE_CONTAINER));
            appendUnionArm(state.assembled, false, 0, unifiedE2 ? WINNER_GRID_COLS : containerCols, "container", "",
                    state.ctx, armLimit, false);
            addedFirst = true;
        }
        if (includeEntityContainers) {
            entityContainerCols = buildContainerArmCols(state, true, rolledBackCol,
                    rsTableIdSuffix(needRs, ROLLBACK_TABLE_ENTITY_CONTAINER));
            appendEntityArmInUnion(state.assembled, addedFirst, InventorySources.ENTITY_CONTAINER,
                    unifiedE2 ? WINNER_GRID_COLS : entityContainerCols, "entity_container", state.ctx, armLimit);
        }
        if (!state.ctx.count) {
            state.queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
        }
        if (unifiedE2) {
            List<HydrationTableSpec> tables = new ArrayList<>(2);
            tables.add(new HydrationTableSpec(0, "container", containerCols, true));
            if (includeEntityContainers) {
                tables.add(new HydrationTableSpec(InventorySources.ENTITY_CONTAINER, "entity_container",
                        entityContainerCols, true));
            }
            state.e2HydrationTables = tables;
        }
    }

    private static void assembleBlockAndInteractionUnion(AssemblyState state) {
        state.useUnion = true;
        String rolledBackCol = state.initStandardRollbackAndMeta();
        boolean needRs = state.needsRsTableIdColumn();
        String blockCols = buildBlockArmCols(state, "-1", rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_BLOCK));
        String interactionCols = buildInteractionArmCols(state, rolledBackCol,
                rsTableIdSuffix(needRs, ROLLBACK_TABLE_ENTITY_INTERACTION));
        long armLimit = state.modeFlags.innerUnionLimit();
        appendBlockArmInUnion(state.assembled, false, blockCols, state.ctx, armLimit, false);
        appendEntityArmInUnion(state.assembled, true, InventorySources.ENTITY_INTERACTION, interactionCols,
                "entity_interaction", state.ctx, armLimit);
        if (!state.ctx.count) {
            state.queryOrder = " ORDER BY time DESC, tbl DESC, id DESC";
        }
    }

    private static boolean supportsSingleTableRollbackOutput(String queryTable) {
        return "block".equals(queryTable)
                || "container".equals(queryTable)
                || "item".equals(queryTable)
                || "sign".equals(queryTable);
    }

    private static void assembleSingleTableLookup(AssemblyState state) {
        FilterContext ctx = state.ctx;
        String queryTable = state.actionFlags.queryTable();
        state.hasRollbackStatusOutput = !ctx.count && !ctx.summary && supportsSingleTableRollbackOutput(queryTable);
        state.allArmsDrivenByRollback = state.pgRollbackState
                && state.hasRollbackStatusOutput
                && state.options.rollbackState == LookupRollbackState.ROLLED_BACK;
        state.singleRollbackTableId = state.hasRollbackStatusOutput ? rollbackStateTableId(queryTable) : -1;
        state.resolvedMetaColumn = state.deferMeta ? resolvedMetaColumnForTable(queryTable) : null;
        String rolledBackCol = rolledBackOutputColumn(state.pgRollbackState, state.allArmsDrivenByRollback);
        String cols = selectColumnsForSingleTable(queryTable, state.messageCoordinates, state.userColumn, rolledBackCol,
                state.deferMeta, ctx.summary, ctx.lookup, ctx.count);

        if (state.pgPerArmSummary) {
            if ("block".equals(queryTable)) {
                appendPostgresSummaryBlockArm(state.assembled, false, ctx, false);
            }
            else {
                appendPostgresSummaryTxnArm(state.assembled, false, queryTable, ctx, "item".equals(queryTable));
            }
            return;
        }
        long armLimit = state.modeFlags.innerUnionLimit();
        if ("block".equals(queryTable)) {
            assembleSingleBlockTableArm(state, cols, armLimit);
        }
        else {
            appendSingleNonBlockTableArm(state, queryTable, cols, armLimit, "item".equals(queryTable));
        }
    }

    private static void assembleSingleBlockTableArm(AssemblyState state, String cols, long armLimit) {
        FilterContext ctx = state.ctx;
        if (ctx.multiArmSplitBlock && ctx.type.isPostgreSQL()) {
            appendPostgresSplitBlockArms(state.assembled, false, cols, ctx, armLimit, false, false);
            state.cursorAppliedInArms = true;
            return;
        }
        if (tryAppendBlockLateralOrRareUnion(state, cols, armLimit, hasNoSpawnBlockArm(ctx))) {
            state.cursorAppliedInArms = true;
            return;
        }
        appendBlockSelect(state.assembled, cols, ctx, false, false);
        if (ctx.multiArmSplitBlock && ctx.count && state.modeFlags.effectiveCursor() != null) {
            state.cursorAppliedInArms = true;
        }
        if (!ctx.count && !ctx.multiArmSplitBlock && isDrivenByRollbackState("block", ctx)) {
            state.queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
        }
    }

    private static boolean hasNoSpawnBlockArm(FilterContext ctx) {
        return !ctx.entitySpawnLocation
                || (ctx.resolvedEntitySpawns.isResolved() && !ctx.resolvedEntitySpawns.hasSpawnBlocks());
    }

    private static boolean tryAppendBlockLateralOrRareUnion(AssemblyState state, String cols, long armLimit,
            boolean noSpawnBlocks) {
        FilterContext ctx = state.ctx;
        if (isGridTableLateralEligible("block", ctx, armLimit) && noSpawnBlocks) {
            appendLateralGridArm(state.assembled, 0, cols, "block", ctx, armLimit, false, false, false, false);
            return true;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec("block", ctx, armLimit);
        if (keySpec != null && noSpawnBlocks) {
            appendLateralKeyArm(state.assembled, 0, cols, "block", ctx, keySpec, armLimit, false, false, false, false);
            return true;
        }
        List<BoundSql> rareActionClauses = resolveMultiRareActionClauses(ctx, armLimit);
        if (!rareActionClauses.isEmpty() && noSpawnBlocks) {
            appendMultiRareActionUnion(state.assembled, false, cols, ctx, rareActionClauses, armLimit, false);
            return true;
        }
        return false;
    }

    private static void appendSingleNonBlockTableArm(AssemblyState state, String table, String cols, long armLimit,
            boolean itemTable) {
        FilterContext ctx = state.ctx;
        if (isGridTableLateralEligible(table, ctx, armLimit)) {
            appendLateralGridArm(state.assembled, 0, cols, table, ctx, armLimit, false, itemTable, false, false);
            state.cursorAppliedInArms = true;
            return;
        }
        LateralKeySpec keySpec = resolveMultiKeyLateralSpec(table, ctx, armLimit);
        if (keySpec != null) {
            appendLateralKeyArm(state.assembled, 0, cols, table, ctx, keySpec, armLimit, false, itemTable, false, false);
            state.cursorAppliedInArms = true;
            return;
        }
        appendSingleSelectFromAndWhere(state.assembled, 0, cols, table, "", ctx, false, itemTable);
        if (!ctx.count && isDrivenByRollbackState(table, ctx)) {
            state.queryOrder = " ORDER BY rs.event_time DESC, rs.event_rowid DESC";
        }
    }

    private static String rsTableIdSuffix(boolean needRsTableId, short tableId) {
        return needRsTableId ? "," + tableId + "::smallint as rs_table_id" : "";
    }

    private static String buildBlockArmCols(AssemblyState state, String amountLiteral, String rolledBackCol,
            String rsSuffix) {
        if (state.ctx.count) {
            return "1 as hit";
        }
        if (state.ctx.summary) {
            return state.userColumn + ",type," + amountLiteral + " as amount,action";
        }
        String metaExpr = state.deferMeta ? "meta_id,meta as raw_metadata" : "meta as metadata";
        return "rowid as id,time," + state.userColumn + ",wid,x,y,z,type," + metaExpr + ",data,"
                + amountLiteral + " as amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsSuffix;
    }

    private static String buildContainerArmCols(AssemblyState state, boolean entityContainer, String rolledBackCol,
            String rsSuffix) {
        if (state.ctx.count) {
            return "1 as hit";
        }
        if (state.ctx.summary) {
            return state.userColumn + ",type,amount,action";
        }
        String metaExpr = state.deferMeta ? "meta_id,metadata as raw_metadata" : "metadata";
        String spawnCol = entityContainer ? "entity_spawn_rowid" : "0 as entity_spawn_rowid";
        return "rowid as id,time," + state.userColumn + ",wid,x,y,z,type," + metaExpr
                + ",data,amount,action," + rolledBackCol + "," + spawnCol + rsSuffix;
    }

    private static String buildItemArmCols(AssemblyState state, String rolledBackCol, String rsSuffix) {
        if (state.ctx.count) {
            return "1 as hit";
        }
        if (state.ctx.summary) {
            return state.userColumn + ",type,amount,action";
        }
        String metaExpr = state.deferMeta ? "meta_id,data as raw_metadata" : "data as metadata";
        return "rowid as id,time," + state.userColumn + ",wid,x,y,z,type," + metaExpr
                + ",0 as data,amount,action," + rolledBackCol + ",0 as entity_spawn_rowid" + rsSuffix;
    }

    private static String buildInteractionArmCols(AssemblyState state, String rolledBackCol, String rsSuffix) {
        if (state.ctx.count) {
            return "1 as hit";
        }
        String metaExpr = state.deferMeta ? "NULL::bigint as meta_id,metadata as raw_metadata" : "metadata";
        return "rowid as id,time," + state.userColumn + ",wid,x,y,z,type," + metaExpr
                + ",action as data,-1 as amount," + LookupActions.INTERACTION + " as action,"
                + rolledBackCol + ",entity_spawn_rowid" + rsSuffix;
    }

    private static Plan buildSummaryPlan(AssemblyState state) {
        FilterContext ctx = state.ctx;
        ModeFlags mf = state.modeFlags;
        int limitOffset = state.options.limitOffset;
        int limitCount = state.options.limitCount;
        if (state.pgPerArmSummary) {
            BoundSql summarySql = buildPostgresSummarySql(state.assembled.build(),
                    state.useUnion || ctx.summaryMultipleArms, mf.countGroups(), mf.includeGroupCount(),
                    limitOffset, limitCount, ctx.type);
            return Plan.singleStep(prependNearCandidateCte(summarySql, ctx));
        }
        BoundSql summarySql = buildSummarySql(state.assembled.build(), state.actionFlags.inventoryQuery(),
                mf.countGroups(), mf.includeGroupCount(), limitOffset, limitCount, ctx.type);
        return Plan.singleStep(prependNearCandidateCte(summarySql, ctx));
    }

    private static Plan buildCountPlan(AssemblyState state) {
        appendOuterSingleTableCursorIfNeeded(state, state.modeFlags.effectiveCursor());
        SqlBuilder bounded = new SqlBuilder();
        bounded.append("SELECT tbl, COUNT(*) AS count FROM (SELECT tbl FROM (").append(state.assembled)
                .append(") AS candidates LIMIT ? ) AS capped GROUP BY tbl").addInt(state.ctx.countLimit);
        return Plan.singleStep(prependNearCandidateCte(bounded.build(), state.ctx));
    }

    private static Plan buildRowsPlan(AssemblyState state) {
        FilterContext ctx = state.ctx;
        boolean joinRollbackOuter = state.pgRollbackState
                && state.hasRollbackStatusOutput
                && !state.allArmsDrivenByRollback;
        if (state.useUnifiedE2 && state.e2HydrationTables != null && !state.e2HydrationTables.isEmpty()) {
            SqlBuilder winnersSql = new SqlBuilder();
            winnersSql.append("SELECT tbl AS w_tbl,time AS w_time,id AS w_id,wid AS w_wid,grid_x AS w_grid_x,grid_z AS w_grid_z FROM (")
                    .append(state.assembled).append(") AS hp_all_candidates").append(state.queryOrder);
            appendDetailLimitAndOffset(winnersSql, state.modeFlags, state.options);
            return new Plan(prependNearCandidateCte(winnersSql.build(), ctx), state.e2HydrationTables,
                    joinRollbackOuter, state.resolvedMetaColumn);
        }
        LookupCursor keysetCursor = state.modeFlags.useKeyset() ? state.options.cursor : null;
        appendOuterSingleTableCursorIfNeeded(state, keysetCursor);
        boolean willWrapOuter = ctx.type.isPostgreSQL() && (joinRollbackOuter || state.resolvedMetaColumn != null);
        boolean hasLimit = state.modeFlags.useKeyset() || state.options.limitCount > -1;
        if (hasLimit || !willWrapOuter) {
            state.assembled.append(state.queryOrder);
        }
        appendDetailLimitAndOffset(state.assembled, state.modeFlags, state.options);
        BoundSql finalSql = wrapDetailOuterIfNeeded(state, joinRollbackOuter, willWrapOuter);
        return Plan.singleStep(prependNearCandidateCte(finalSql, ctx));
    }

    private static BoundSql wrapDetailOuterIfNeeded(AssemblyState state, boolean joinRollbackOuter,
            boolean willWrapOuter) {
        BoundSql built = state.assembled.build();
        if (!willWrapOuter) {
            return built;
        }
        FilterContext ctx = state.ctx;
        String outerOrder = state.useUnion
                ? " ORDER BY q.time DESC, q.tbl DESC, q.id DESC"
                : qualifyOuterOrder(state.queryOrder);
        short tableId = state.useUnion ? (short) -1 : state.singleRollbackTableId;
        return wrapWithRollbackStateJoin(built, joinRollbackOuter, tableId, state.resolvedMetaColumn,
                outerOrder, ctx.prefix, ctx.type);
    }

    private static void appendOuterSingleTableCursorIfNeeded(AssemblyState state, LookupCursor activeCursor) {
        if (state.useUnion || activeCursor == null || state.cursorAppliedInArms) {
            return;
        }
        FilterContext ctx = state.ctx;
        state.assembled.append(ctx.multiArmSplitBlock ? " WHERE " : " AND ");
        boolean driven = !ctx.multiArmSplitBlock && isDrivenByRollbackState(state.singleTableName, ctx);
        String timeCol = driven ? "rs.event_time" : "time";
        String idCol = resolveOuterCursorIdCol(driven, ctx.multiArmSplitBlock);
        if (ctx.lookup || ctx.type.isPostgreSQL()) {
            appendKeysetPredicate(state.assembled, timeCol, idCol, null, activeCursor, ctx.type);
        }
        else {
            state.assembled.append(idCol).append(" < ?").addLong(activeCursor.getRowId());
        }
    }

    private static String resolveOuterCursorIdCol(boolean driven, boolean multiArmSplitBlock) {
        if (driven) {
            return "rs.event_rowid";
        }
        return multiArmSplitBlock ? "id" : "rowid";
    }

    private static void appendDetailLimitAndOffset(SqlBuilder target, ModeFlags modeFlags, Request options) {
        if (modeFlags.useKeyset()) {
            if (modeFlags.effectiveKeysetOffset() > 0) {
                target.append(" LIMIT ? OFFSET ?").addInt(options.limitCount).addInt(modeFlags.effectiveKeysetOffset());
            }
            else {
                target.append(" LIMIT ?").addInt(options.limitCount);
            }
        }
        else if (options.limitCount > -1) {
            if (options.limitOffset > -1) {
                target.append(" LIMIT ? OFFSET ?").addInt(options.limitCount).addInt(options.limitOffset);
            }
            else {
                target.append(" LIMIT ?").addInt(options.limitCount);
            }
        }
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
        boolean itemOnly = actionList.contains(LookupActions.ITEM) && !actionList.contains(LookupActions.CONTAINER);
        boolean inventoryLookup = LookupActions.isInventoryLookup(actionList);
        List<Integer> resolved = new ArrayList<>();
        for (Integer actionTarget : actionList) {
            if (!validActions.contains(actionTarget)) {
                continue;
            }
            int target = normalizeItemOnlyAction(actionTarget.intValue(), actionList, itemOnly);
            resolved.add(target);
            appendExpandedTransactionActions(resolved, target, inventoryLookup, itemOnly);
        }
        return toIntArray(resolved);
    }

    private static int normalizeItemOnlyAction(int target, List<Integer> actionList, boolean itemOnly) {
        if (!itemOnly) {
            return target;
        }
        if (target == ItemTransactionActions.REMOVE && !actionList.contains(ItemTransactionActions.DROP)) {
            return ItemTransactionActions.DROP;
        }
        if (target == ItemTransactionActions.ADD && !actionList.contains(ItemTransactionActions.PICKUP)) {
            return ItemTransactionActions.PICKUP;
        }
        return target;
    }

    private static void appendExpandedTransactionActions(List<Integer> resolved, int target,
            boolean inventoryLookup, boolean itemOnly) {
        if (inventoryLookup) {
            appendInventoryExpandedActions(resolved, target);
        }
        else if (itemOnly) {
            appendItemOnlyExpandedActions(resolved, target);
        }
    }

    private static void appendInventoryExpandedActions(List<Integer> resolved, int target) {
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

    private static void appendItemOnlyExpandedActions(List<Integer> resolved, int target) {
        if (target == ItemTransactionActions.DROP) {
            resolved.add(ItemTransactionActions.ADD_ENDER);
            resolved.add(ItemTransactionActions.THROW);
            resolved.add(ItemTransactionActions.SHOOT);
        }
        if (target == ItemTransactionActions.PICKUP) {
            resolved.add(ItemTransactionActions.REMOVE_ENDER);
        }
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
