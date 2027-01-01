package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EntityType;

import net.coreprotect.api.result.BlockResult;
import net.coreprotect.api.result.ContainerResult;
import net.coreprotect.config.Config;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for block-related lookups in the CoreProtect database.
 */
public class BlockAPI {

    private BlockAPI() {
        throw new IllegalStateException("API class");
    }

    /**
     * Performs a lookup of block-related actions at the specified block.
     *
     * @param block
     *            The block to look up
     * @param offset
     *            Time constraint in seconds (0 means no time constraint)
     * @return List of results in a String array format
     */
    public static List<String[]> performLookup(Block block, int offset) {
        List<String[]> result = new ArrayList<>();

        if (!Config.getGlobal().API_ENABLED) {
            return result;
        }

        World world = block == null ? null : block.getWorld();
        if (world == null) {
            return result;
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            if (connection == null) {
                return result;
            }

            int x = block.getX();
            int y = block.getY();
            int z = block.getZ();
            int worldId = WorldUtils.findWorldId(connection, world.getName());
            if (worldId < 0) {
                return result;
            }
            long nowSeconds = System.currentTimeMillis() / 1000L;
            int checkTime = offset > 0 ? LookupFilter.clampToInt(Math.max(0L, nowSeconds - offset)) : 0;

            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();

            try (QueryGuard.Permit ignored = QueryGuard.acquire()) {
                result.addAll(readBlockCoordinateRows(connection, worldId, x, y, z, checkTime, prefix, type));
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    private static List<String[]> readBlockCoordinateRows(Connection connection, int worldId, int x, int y, int z,
            int checkTime, TablePrefix prefix, DatabaseType type) throws Exception {
        List<String[]> rows = new ArrayList<>();
        LookupRaw.BoundSql bound = buildBlockCoordinateQuery(worldId, x, y, z, checkTime, prefix, type);
        try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                ResultSet results = statement.executeQuery()) {
            QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
            while (results.next() && budget.tryConsumeRow(256)) {
                String resultTime = results.getString("time");
                int resultUserId = results.getInt("user");
                String resultAction = results.getString("action");
                int resultType = results.getInt("type");
                String resultData = results.getString("data");
                byte[] resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
                String resultRolledBack = String.valueOf(LookupFilter.readRolledBack(results, type));

                String resultUser = UserStatement.getName(connection, resultUserId);
                String blockData = BlockUtils.byteDataToString(resultBlockData, resultType);

                String[] lookupData = new String[] { resultTime, resultUser, String.valueOf(x), String.valueOf(y), String.valueOf(z), String.valueOf(resultType), resultData, resultAction, resultRolledBack, String.valueOf(worldId), blockData };
                rows.add(StringUtils.toStringArray(lookupData));
            }
        }
        return rows;
    }

    public static LookupRaw.BoundSql buildBlockCoordinateQuery(int worldId, int x, int y, int z, int checkTime,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        String rolledBackExpr = LookupRaw.useRollbackStateTable(resolvedType) ? "0 AS rolled_back" : "rolled_back";
        String indexHint = resolvedType.isPostgreSQL() ? "" : WorldUtils.getWidIndex("block");
        String order = InspectorLookup.descendingEventOrder(resolvedType);
        sb.append("SELECT rowid AS id,time,").append(resolvedType.getUserColumn()).append(",action,type,data,blockdata,")
                .append(rolledBackExpr).append(" FROM ").append(prefix.table("block")).append(' ')
                .append(indexHint)
                .append("WHERE wid = ? AND x = ? AND z = ? AND y = ?")
                .addInt(worldId).addInt(x).addInt(z).addInt(y);
        if (LookupRaw.supportsGridPruning(resolvedType, "block")) {
            sb.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
        }
        sb.append(" AND time > ? ORDER BY ").append(order)
                .append(" LIMIT ?").addInt(checkTime).addInt(QueryGuard.DEFAULT_API_MAX_ROWS);

        String outerOrder = order.replace("rowid", "q.id").replace("time", "q.time");
        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
    }

    /**
     * Performs a typed lookup of block-related actions at the specified block.
     */
    public static List<BlockResult> performLookup(Block block, LookupOptions options) {
        if (!Config.getGlobal().API_ENABLED || block == null || block.getWorld() == null) {
            return new ArrayList<>();
        }

        if (options == null) {
            options = LookupOptions.builder().build();
        }

        return performLookup(LookupOptions.builder().location(block.getLocation())
                .user(options.getUser()).users(options.getUsers()).excludeUsers(options.getExcludeUsers())
                .timeRange(options.getTimeSeconds(), options.getEndTime()).rollbackState(options.getRollbackState())
                .limit(options.getLimitOffset(), options.getLimitCount())
                .includeMaterials(options.getIncludeMaterials()).excludeMaterials(options.getExcludeMaterials())
                .blockActions(options.getBlockActions()).build(), false);
    }

    /**
     * Performs a typed lookup of block-related actions using shared lookup options.
     */
    public static List<BlockResult> performLookup(LookupOptions options) {
        return performLookup(options, true);
    }

    private static List<BlockResult> performLookup(LookupOptions options, boolean blocksOnly) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupFilter activeFilter = filter.tightenForRollback(connection,
                    new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, false, prefix, type);
            if (activeFilter == null) {
                return;
            }
            LookupRaw.BoundSql bound = buildBlockLookupQuery(activeFilter, selected, blocksOnly, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseBlockResult(connection, results, WorldUtils.getWorldName(results.getInt("wid")), type));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildBlockLookupSql(LookupOptions options, Integer userId, Integer worldId,
            boolean blocksOnly, TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, Collections.emptyMap());
        return buildBlockLookupQuery(filter, selected, blocksOnly, prefix, type);
    }

    static LookupRaw.BoundSql buildBlockLookupQuery(LookupFilter filter, LookupOptions selected, boolean blocksOnly,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        String userColumn = resolvedType.getUserColumn();
        String rolledBackExpr = LookupRaw.useRollbackStateTable(resolvedType) ? "0 AS rolled_back" : "rolled_back";
        String order = InspectorLookup.descendingEventOrder(resolvedType);
        int[] actions = blocksOnly && selected.getBlockActions().isEmpty()
                ? new int[] { BlockAction.BREAK.id(), BlockAction.PLACE.id(), BlockAction.INTERACTION.id() }
                : selected.getBlockActions().stream().mapToInt(BlockAction::id).toArray();

        boolean driven = filter.isDrivenByRollbackState("block", resolvedType);
        boolean rareAction = LookupFilter.isRareActionFilter("block", actions);
        boolean gridLateral = !driven && filter.isGridLateralEligible("block", resolvedType, false, rareAction);
        LookupFilter.KeyLateralSpec keyLateral = (!driven && !gridLateral)
                ? filter.resolveKeyLateral("block", resolvedType, true, false, null, false)
                : null;

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        if (driven) {
            String selectCols = "e.rowid AS id,e.time AS time,e." + userColumn + " AS " + userColumn
                    + ",e.action AS action,e.type AS type,e.data AS data,e.blockdata AS blockdata,0 AS rolled_back,"
                    + "e.wid AS wid,e.x AS x,e.y AS y,e.z AS z";
            filter.appendRollbackStateDriverOpen(sb, selectCols, "block", "e", null, false, prefix, resolvedType);
            filter.appendBlockMaterialWhere(sb, "e", resolvedType, false);
            LookupFilter.appendActionWhere(sb, "e", actions, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC");
            filter.appendLimit(sb);
        }
        else if (gridLateral) {
            String innerCols = "rowid AS id,time," + userColumn + ",action,type,data,blockdata," + rolledBackExpr + ",wid,x,y,z";
            filter.appendGridLateralOpen(sb, innerCols, filter.baseTable("block", "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, "block", "", false, prefix, resolvedType);
            filter.appendBlockMaterialWhere(sb, "", resolvedType, false);
            LookupFilter.appendActionWhere(sb, "", actions, resolvedType);
            filter.appendLateralClose(sb, "", false);
        }
        else if (keyLateral != null) {
            String innerCols = "rowid AS id,time," + userColumn + ",action,type,data,blockdata," + rolledBackExpr + ",wid,x,y,z";
            filter.appendKeyLateralOpen(sb, keyLateral, innerCols, filter.baseTable("block", "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, "block", "", false, prefix, resolvedType);
            filter.appendBlockMaterialWhere(sb, "", resolvedType, !keyLateral.isUserKey());
            LookupFilter.appendActionWhere(sb, "", actions, resolvedType);
            filter.appendLateralClose(sb, "", false);
        }
        else {
            sb.append("SELECT rowid AS id,time,").append(userColumn)
                    .append(",action,type,data,blockdata,").append(rolledBackExpr).append(",wid,x,y,z FROM ")
                    .append(filter.baseTable("block", "", prefix)).append(' ')
                    .append(filter.widIndexHint("block", resolvedType));
            filter.appendWhere(sb, "block", "", resolvedType);
            filter.appendRollbackWhere(sb, "block", "", false, prefix, resolvedType);
            filter.appendBlockMaterialWhere(sb, "", resolvedType, false);
            LookupFilter.appendActionWhere(sb, "", actions, resolvedType);
            sb.append(" ORDER BY ").append(order);
            filter.appendLimit(sb);
        }

        String outerOrder = order.replace("rowid", "q.id").replace("time", "q.time");
        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
    }

    /**
     * Performs a lookup of container transactions at the specified location.
     */
    public static List<ContainerResult> performContainerLookup(Location location, int offset) {
        if (location == null) {
            return new ArrayList<>();
        }

        return performContainerLookup(LookupOptions.builder().time(Math.max(0, offset)).location(location).build());
    }

    /**
     * Performs a lookup of container transactions using shared lookup options.
     */
    public static List<ContainerResult> performContainerLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupFilter activeFilter = filter.tightenForRollback(connection,
                    new short[] { LookupRaw.ROLLBACK_TABLE_CONTAINER, LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER },
                    false, prefix, type);
            if (activeFilter == null) {
                return;
            }
            LookupRaw.BoundSql bound = buildContainerLookupQuery(activeFilter, selected, prefix, type);

            List<ContainerRow> rows = new ArrayList<>();
            Map<Long, Long> blockRowTimes = new LinkedHashMap<>();
            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    ContainerRow row = readContainerRow(connection, results, type);
                    rows.add(row);
                    if (row.source == InventorySources.ENTITY_CONTAINER && row.blockRowId > 0L) {
                        blockRowTimes.putIfAbsent(row.blockRowId, row.blockTime);
                    }
                }
            }
            Map<Long, Integer> entityBlockTypes = blockRowTimes.isEmpty()
                    ? Collections.emptyMap()
                    : BlockStatement.loadTypesByRowIds(connection, blockRowTimes);
            for (ContainerRow row : rows) {
                String containerType = row.source == InventorySources.ENTITY_CONTAINER && row.blockRowId > 0L
                        ? resolveEntityContainerType(entityBlockTypes.get(row.blockRowId))
                        : null;
                result.add(new ContainerResult(
                        row.time, row.username, row.worldName, row.x, row.y, row.z,
                        row.type, row.data, row.amount, row.metadata, row.action, row.rolledBack, containerType
                ));
            }
        });
    }

    public static LookupRaw.BoundSql buildContainerLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, Collections.emptyMap());
        return buildContainerLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildContainerLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        boolean isPg = resolvedType.isPostgreSQL();
        boolean useRs = LookupRaw.useRollbackStateTable(resolvedType);
        String userColumn = resolvedType.getUserColumn();
        int[] actions = selected.getContainerActions().stream().mapToInt(ContainerAction::id).toArray();
        long armLimit = filter.armLimit();

        String containerMetaCols = buildContainerMetaColumns(
                "container_rows", LookupRaw.ROLLBACK_TABLE_CONTAINER, isPg, useRs);
        String entityMetaCols = buildContainerMetaColumns(
                "entity_rows", LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER, isPg, useRs);

        String containerSelectCols = InventorySources.CONTAINER
                + " AS source,container_rows.rowid AS id,container_rows.time AS time,container_rows."
                + userColumn + " AS " + userColumn
                + ",container_rows.wid AS wid,container_rows.x AS x,container_rows.y AS y,container_rows.z AS z,"
                + "container_rows.action AS action,container_rows.type AS type,container_rows.data AS data,container_rows.amount AS amount,"
                + containerMetaCols + ",0 AS block_rowid,0 AS block_time";
        String entitySelectCols = InventorySources.ENTITY_CONTAINER
                + " AS source,entity_rows.rowid AS id,entity_rows.time AS time,entity_rows."
                + userColumn + " AS " + userColumn
                + ",spawn_rows.current_wid AS wid,spawn_rows.x AS x,spawn_rows.y AS y,spawn_rows.z AS z,"
                + "entity_rows.action AS action,entity_rows.type AS type,entity_rows.data AS data,entity_rows.amount AS amount,"
                + entityMetaCols + ",COALESCE(spawn_rows.block_rowid,0) AS block_rowid,COALESCE(spawn_rows.time,0) AS block_time";
        String entitySpawnJoin = "INNER JOIN " + prefix.table("entity_spawn") + " spawn_rows ON spawn_rows.rowid = entity_rows.entity_spawn_rowid";

        boolean ecDriven = filter.isDrivenByRollbackState("entity_container", resolvedType);

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT * FROM (");
        appendBlockContainerArm(sb, filter, containerSelectCols, actions, armLimit, prefix, resolvedType);
        appendOriginalEntityContainerArm(
                sb, filter, ecDriven, entitySelectCols, entitySpawnJoin, actions, armLimit, prefix, resolvedType);
        LookupRaw.BoundSql arm3Cte = appendMovedEntityContainerArm(
                sb, filter, ecDriven, isPg, entitySelectCols, actions, armLimit, prefix, resolvedType);

        sb.append(") AS container_lookup ORDER BY time DESC, source DESC, id DESC");
        filter.appendLimit(sb);

        LookupRaw.BoundSql wrapped = LookupFilter.wrapDeferredPgJoins(sb.build(), LookupFilter.MULTI_TABLE_RS_ID, true,
                "metadata", "raw_metadata", "q.time DESC, q.source DESC, q.id DESC", prefix, resolvedType);
        return arm3Cte != null ? LookupFilter.prependMaterializedCte(wrapped, "hp_container_ec_arm3_hits", arm3Cte) : wrapped;
    }

    private static String buildContainerMetaColumns(
            String rowAlias, short rollbackTableId, boolean isPg, boolean useRs) {
        if (!isPg) {
            return rowAlias + ".metadata AS metadata," + rowAlias + ".rolled_back AS rolled_back";
        }
        String rolledBack = useRs ? "0" : rowAlias + ".rolled_back";
        return rowAlias + ".meta_id AS meta_id," + rowAlias + ".metadata AS raw_metadata,"
                + rolledBack + " AS rolled_back," + rollbackTableId + "::smallint AS rs_table_id";
    }

    private static void appendBlockContainerArm(
            LookupRaw.SqlBuilder sb, LookupFilter filter, String containerSelectCols,
            int[] actions, long armLimit, TablePrefix prefix, DatabaseType resolvedType) {
        boolean containerDriven = filter.isDrivenByRollbackState("container", resolvedType);
        boolean containerGridLateral = !containerDriven
                && filter.isGridLateralEligible("container", resolvedType, false, false);
        LookupFilter.KeyLateralSpec containerKeyLateral = (!containerDriven && !containerGridLateral)
                ? filter.resolveKeyLateral("container", resolvedType, false, false, null, false)
                : null;

        // Arm 1: block containers (base table + safe grid/key LATERAL or ROLLED_BACK driver)
        sb.append('(');
        if (containerDriven) {
            filter.appendRollbackStateDriverOpen(sb, containerSelectCols, "container", "container_rows", null, false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "container_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "container_rows", actions, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
        }
        else if (containerGridLateral) {
            filter.appendGridLateralOpen(sb, containerSelectCols, filter.baseTable("container", "container_rows", prefix), "container_rows", resolvedType);
            filter.appendRollbackWhere(sb, "container", "container_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "container_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "container_rows", actions, resolvedType);
            filter.appendLateralClose(sb, "container_rows", true);
            sb.append(')');
        }
        else if (containerKeyLateral != null) {
            filter.appendKeyLateralOpen(sb, containerKeyLateral, containerSelectCols, filter.baseTable("container", "container_rows", prefix), "container_rows", resolvedType);
            filter.appendRollbackWhere(sb, "container", "container_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "container_rows", false, resolvedType, !containerKeyLateral.isUserKey());
            LookupFilter.appendActionWhere(sb, "container_rows", actions, resolvedType);
            filter.appendLateralClose(sb, "container_rows", true);
            sb.append(')');
        }
        else {
            sb.append("SELECT ").append(containerSelectCols).append(" FROM ")
                    .append(filter.baseTable("container", "container_rows", prefix)).append(' ');
            filter.appendWhere(sb, "container", "container_rows", resolvedType);
            filter.appendRollbackWhere(sb, "container", "container_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "container_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "container_rows", actions, resolvedType);
            sb.append(" ORDER BY container_rows.time DESC, container_rows.rowid DESC LIMIT ?)").addLong(armLimit);
        }
    }

    private static void appendOriginalEntityContainerArm(
            LookupRaw.SqlBuilder sb, LookupFilter filter, boolean ecDriven,
            String entitySelectCols, String entitySpawnJoin,
            int[] actions, long armLimit, TablePrefix prefix, DatabaseType resolvedType) {
        boolean ecGridLateral = !ecDriven
                && filter.isGridLateralEligible("entity_container", resolvedType, false, false);
        LookupFilter.KeyLateralSpec ecKeyLateral = (!ecDriven && !ecGridLateral)
                ? filter.resolveKeyLateral("entity_container", resolvedType, false, false, null, false)
                : null;

        // Arm 2: entity containers at their original location (grid-pruned, no cross-table OR)
        sb.append(" UNION ALL (");
        if (ecDriven) {
            filter.appendRollbackStateDriverOpen(sb, entitySelectCols, "entity_container", "entity_rows", entitySpawnJoin, false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
        }
        else if (ecGridLateral) {
            filter.appendGridLateralOpen(sb, entitySelectCols,
                    filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                    "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else if (ecKeyLateral != null) {
            filter.appendKeyLateralOpen(sb, ecKeyLateral, entitySelectCols,
                    filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                    "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, !ecKeyLateral.isUserKey());
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else {
            sb.append("SELECT ").append(entitySelectCols).append(" FROM ")
                    .append(filter.baseTable("entity_container", "entity_rows", prefix))
                    .append(' ').append(entitySpawnJoin).append(' ');
            filter.appendEntityContainerOriginalWhere(sb, "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", false, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            sb.append(" ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?)").addLong(armLimit);
        }
    }

    private static LookupRaw.BoundSql appendMovedEntityContainerArm(
            LookupRaw.SqlBuilder sb, LookupFilter filter, boolean ecDriven, boolean isPg,
            String entitySelectCols, int[] actions, long armLimit,
            TablePrefix prefix, DatabaseType resolvedType) {
        if (!filter.hasWorldFilter()) {
            return null;
        }
        // Arm 3 (only when world/location filter is present): moved entity containers whose current location matches.
        // On PostgreSQL, isolate inside a MATERIALIZED CTE (no ORDER BY / LIMIT inside CTE) to prevent LIMIT-biased Nested Loops.
        if (isPg) {
            LookupRaw.SqlBuilder cte = new LookupRaw.SqlBuilder();
            cte.append("SELECT ").append(entitySelectCols).append(" FROM ")
                    .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                    .append(filter.baseTable("entity_container", "entity_rows", prefix))
                    .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid");
            if (ecDriven) {
                filter.appendRollbackStateJoinClause(cte, "entity_container", "entity_rows", false, prefix, resolvedType);
            }
            cte.append(' ');
            filter.appendEntityContainerCurrentWhere(cte, "entity_rows", "spawn_rows", resolvedType);
            if (ecDriven) {
                filter.appendRollbackStateEventTimeBounds(cte);
            }
            else {
                filter.appendRollbackWhere(cte, "entity_container", "entity_rows", false, prefix, resolvedType);
            }
            filter.appendMaterialWhere(cte, "entity_rows", false, resolvedType, false);
            LookupFilter.appendActionWhere(cte, "entity_rows", actions, resolvedType);

            sb.append(" UNION ALL (SELECT * FROM hp_container_ec_arm3_hits ORDER BY time DESC, id DESC LIMIT ?)").addLong(armLimit);
            return cte.build();
        }
        sb.append(" UNION ALL (SELECT ").append(entitySelectCols).append(" FROM ")
                .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                .append(filter.baseTable("entity_container", "entity_rows", prefix))
                .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid ");
        filter.appendEntityContainerCurrentWhere(sb, "entity_rows", "spawn_rows", resolvedType);
        filter.appendRollbackWhere(sb, "entity_container", "entity_rows", false, prefix, resolvedType);
        filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
        LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
        sb.append(" ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?)").addLong(armLimit);
        return null;
    }

    private static ContainerRow readContainerRow(Connection connection, ResultSet results, DatabaseType type) throws Exception {
        int resultUserId = results.getInt("user");
        String resultUser = UserStatement.getName(connection, resultUserId);
        return new ContainerRow(
                results.getInt("source"),
                results.getLong("block_rowid"),
                results.getLong("block_time"),
                results.getLong("time"),
                resultUser,
                WorldUtils.getWorldName(results.getInt("wid")),
                (int) Math.floor(results.getDouble("x")),
                (int) Math.floor(results.getDouble("y")),
                (int) Math.floor(results.getDouble("z")),
                results.getInt("type"),
                results.getInt("data"),
                results.getInt("amount"),
                DatabaseUtils.getBytes(results, "metadata"),
                results.getInt("action"),
                LookupFilter.readRolledBack(results, type)
        );
    }

    private static String resolveEntityContainerType(Integer entityTypeId) {
        if (entityTypeId == null) {
            return null;
        }
        EntityType entityType = EntityUtils.getEntityType(entityTypeId);
        if (entityType == null || entityType == EntityType.UNKNOWN || entityType.getKey() == null) {
            return null;
        }
        return entityType.getKey().toString();
    }

    private static final class ContainerRow {
        private final int source;
        private final long blockRowId;
        private final long blockTime;
        private final long time;
        private final String username;
        private final String worldName;
        private final int x;
        private final int y;
        private final int z;
        private final int type;
        private final int data;
        private final int amount;
        private final byte[] metadata;
        private final int action;
        private final int rolledBack;

        private ContainerRow(int source, long blockRowId, long blockTime, long time, String username, String worldName, int x, int y, int z,
                             int type, int data, int amount, byte[] metadata, int action, int rolledBack) {
            this.source = source;
            this.blockRowId = blockRowId;
            this.blockTime = blockTime;
            this.time = time;
            this.username = username;
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.type = type;
            this.data = data;
            this.amount = amount;
            this.metadata = metadata;
            this.action = action;
            this.rolledBack = rolledBack;
        }
    }

    private static BlockResult parseBlockResult(Connection connection, ResultSet results, String worldName, DatabaseType type) throws Exception {
        int resultUserId = results.getInt("user");
        String resultUser = UserStatement.getName(connection, resultUserId);

        int resultType = results.getInt("type");
        String blockData = BlockUtils.byteDataToString(DatabaseUtils.getBytes(results, "blockdata"), resultType);

        return new BlockResult(
                results.getLong("time"), resultUser, worldName, results.getInt("x"), results.getInt("y"), results.getInt("z"),
                resultType, results.getInt("data"), blockData, results.getInt("action"), LookupFilter.readRolledBack(results, type)
        );
    }
}
