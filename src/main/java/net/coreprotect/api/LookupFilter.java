package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LocationQuery;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;

final class LookupFilter {
    static final int MAX_GRID_ANY_SPAN = 16;
    static final int MAX_GRID_LATERAL_CELLS = 25;
    static final int MIN_KEY_LATERAL_IDS = 2;
    static final int MAX_KEY_LATERAL_IDS = 32;
    static final long ROLLBACK_TIGHTEN_WINDOW_SECONDS = 86_400L;
    static final short MULTI_TABLE_RS_ID = -2;
    static final short NO_ROLLBACK_STATE_JOIN = -1;

    record KeyLateralSpec(String column, int[] ids, boolean isUserKey) {
    }

    record RollbackTimeBounds(long minTime, long maxTime) {
    }

    private final Integer userId;
    private final int checkTime;
    private final Integer checkEndTime;
    private final Long tightenedMinTime;
    private final Long tightenedMaxTime;
    private final RollbackState rollbackState;
    private final Location location;
    private final Integer worldId;
    private final boolean invalidLocation;
    private final int radius;
    private final int limitOffset;
    private final int limitCount;
    private final List<Material> includeMaterials;
    private final List<Material> excludeMaterials;
    private final Map<Integer, Material> materialTypes;
    private final String includeUserIds;
    private final String excludeUserIds;
    private final boolean hasExcludeUsers;
    private DatabaseType lastDialect;

    private LookupFilter(Integer userId, int checkTime, Integer checkEndTime, RollbackState rollbackState, Location location, Integer worldId, boolean invalidLocation, int radius, int limitOffset, int limitCount, List<Material> includeMaterials, List<Material> excludeMaterials, Map<Integer, Material> materialTypes, String includeUserIds, String excludeUserIds, boolean hasExcludeUsers) {
        this(userId, checkTime, checkEndTime, null, null, rollbackState, location, worldId, invalidLocation, radius,
                limitOffset, limitCount, includeMaterials, excludeMaterials, materialTypes, includeUserIds,
                excludeUserIds, hasExcludeUsers);
    }

    private LookupFilter(Integer userId, int checkTime, Integer checkEndTime, Long tightenedMinTime, Long tightenedMaxTime, RollbackState rollbackState, Location location, Integer worldId, boolean invalidLocation, int radius, int limitOffset, int limitCount, List<Material> includeMaterials, List<Material> excludeMaterials, Map<Integer, Material> materialTypes, String includeUserIds, String excludeUserIds, boolean hasExcludeUsers) {
        this.userId = userId;
        this.checkTime = checkTime;
        this.checkEndTime = checkEndTime;
        this.tightenedMinTime = tightenedMinTime;
        this.tightenedMaxTime = tightenedMaxTime;
        this.rollbackState = rollbackState;
        this.location = location;
        this.worldId = worldId;
        this.invalidLocation = invalidLocation;
        this.radius = radius;
        this.limitOffset = limitOffset;
        this.limitCount = limitCount;
        this.includeMaterials = includeMaterials;
        this.excludeMaterials = excludeMaterials;
        this.materialTypes = materialTypes;
        this.includeUserIds = includeUserIds;
        this.excludeUserIds = excludeUserIds;
        this.hasExcludeUsers = hasExcludeUsers;
    }

    LookupFilter withCheckTime(int newCheckTime) {
        LookupFilter copy = new LookupFilter(userId, newCheckTime, checkEndTime, tightenedMinTime, tightenedMaxTime,
                rollbackState, location, worldId, invalidLocation, radius, limitOffset, limitCount, includeMaterials,
                excludeMaterials, materialTypes, includeUserIds, excludeUserIds, hasExcludeUsers);
        copy.lastDialect = this.lastDialect;
        return copy;
    }

    LookupFilter withTightenedRollbackBounds(long minTime, long maxTime) {
        LookupFilter copy = new LookupFilter(userId, checkTime, checkEndTime, Long.valueOf(minTime), Long.valueOf(maxTime),
                rollbackState, location, worldId, invalidLocation, radius, limitOffset, limitCount, includeMaterials,
                excludeMaterials, materialTypes, includeUserIds, excludeUserIds, hasExcludeUsers);
        copy.lastDialect = this.lastDialect;
        return copy;
    }

    Long getTightenedMinTime() {
        return tightenedMinTime;
    }

    Long getTightenedMaxTime() {
        return tightenedMaxTime;
    }

    int getCheckTime() {
        return checkTime;
    }

    Integer getCheckEndTime() {
        return checkEndTime;
    }

    static LookupFilter fromTestOptions(LookupOptions options, Integer userId, Integer worldId, Map<Integer, Material> materialTypes) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        int checkTime = selected.getTimeSeconds() > 0L ? clampToInt(selected.getTimeSeconds()) : 0;
        Integer checkEndTime = selected.getEndTime() > 0L ? Integer.valueOf(clampToInt(selected.getEndTime())) : null;
        return new LookupFilter(userId, checkTime, checkEndTime, selected.getRollbackState(),
                selected.getLocation(), worldId, false, selected.getRadius(),
                selected.getLimitOffset(), selected.getLimitCount(),
                selected.getIncludeMaterials(), selected.getExcludeMaterials(),
                materialTypes == null ? Collections.emptyMap() : materialTypes,
                null, "", false);
    }

    static LookupFilter forTest(Integer userId, int checkTime, Integer checkEndTime, RollbackState rollbackState,
            Location location, Integer worldId, int radius, int limitOffset, int limitCount,
            List<Material> includeMaterials, List<Material> excludeMaterials, Map<Integer, Material> materialTypes,
            String includeUserIds, String excludeUserIds, boolean hasExcludeUsers) {
        return new LookupFilter(userId, checkTime, checkEndTime, rollbackState, location, worldId, false,
                radius, limitOffset, limitCount,
                includeMaterials == null ? Collections.emptyList() : includeMaterials,
                excludeMaterials == null ? Collections.emptyList() : excludeMaterials,
                materialTypes == null ? Collections.emptyMap() : materialTypes,
                includeUserIds,
                excludeUserIds == null ? "" : excludeUserIds,
                hasExcludeUsers);
    }

    static DatabaseType activeType() {
        return ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
    }

    static PreparedStatement prepareAndBind(Connection connection, LookupRaw.BoundSql bound) throws SQLException {
        PreparedStatement statement = QueryGuard.prepareRead(connection, bound.sql());
        try {
            LookupRaw.bindParameters(connection, statement, bound.parameters());
            return statement;
        }
        catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    static <R> List<R> execute(LookupOptions options, TypedReader<R> reader) {
        List<R> result = new ArrayList<>();
        if (!Config.getGlobal().API_ENABLED || (options != null && options.hasInvalidLocation())) {
            return result;
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection());
                QueryGuard.Permit ignored = QueryGuard.acquire()) {
            if (connection != null) {
                LookupFilter filter = fromOptions(connection, selected);
                if (!filter.hasInvalidUser() && !filter.hasInvalidLocation()) {
                    executeWithSteppedProbe(connection, filter, selected, activeType(),
                            System.currentTimeMillis() / 1000L, reader, result);
                }
            }
        }
        catch (Exception exception) {
            ErrorReporter.report(exception);
        }
        return result;
    }

    static final int STEPPED_PROBE_MAX_LIMIT = 256;

    static <R> void executeWithSteppedProbe(Connection connection, LookupFilter filter, LookupOptions selected,
            DatabaseType type, long nowSeconds, TypedReader<R> reader, List<R> result) throws Exception {
        int targetCount = filter.effectiveLimitCount();
        if (targetCount <= 0) {
            return;
        }
        // Only apply stepped probing (24h -> 7d -> 30d -> 180d -> full) to explicit small paginated API queries
        // (targetCount <= 256). Unbounded or large-limit queries (e.g. default 10,000 cap) execute ONCE directly
        // so full-history reads never repeat SQL + Java hydration 5x.
        // Skip stepped probing for ROLLED_BACK because 2-step hp_rollback_state tightening narrows the exact
        // [minTime, maxTime] bounds in a single ~2ms query and short-circuits immediately when empty.
        if (type != null && type.isPostgreSQL() && filter.checkTime == 0
                && filter.rollbackState != RollbackState.ROLLED_BACK
                && filter.hasExplicitLimit() && targetCount <= STEPPED_PROBE_MAX_LIMIT) {
            long anchor = filter.checkEndTime != null ? filter.checkEndTime.longValue() : nowSeconds;
            for (long probeStart : Lookup.steppedProbeStarts(anchor, 0L, false)) {
                List<R> probeResult = new ArrayList<>();
                reader.read(connection, filter.withCheckTime(clampToInt(probeStart)), selected, probeResult);
                if (probeResult.size() >= targetCount) {
                    result.addAll(probeResult);
                    return;
                }
            }
        }
        reader.read(connection, filter, selected, result);
    }

    @FunctionalInterface
    interface TypedReader<R> {
        void read(Connection connection, LookupFilter filter, LookupOptions options, List<R> result) throws Exception;
    }

    static LookupFilter fromOptions(Connection connection, LookupOptions options) throws Exception {
        if (options == null) {
            options = LookupOptions.builder().build();
        }

        Integer userId = getUserId(connection, options.getUser());
        long nowSeconds = System.currentTimeMillis() / 1000L;
        int checkTime = 0;
        if (options.getTimeSeconds() > 0L) {
            checkTime = clampToInt(Math.max(0L, nowSeconds - options.getTimeSeconds()));
        }
        Integer checkEndTime = null;
        if (options.getEndTime() > 0L) {
            checkEndTime = Integer.valueOf(clampToInt(Math.max(0L, nowSeconds - options.getEndTime())));
        }

        Location location = options.getLocation();
        World world = location == null ? options.getWorld() : location.getWorld();
        Integer worldId = world == null ? null : WorldUtils.findWorldId(connection, world.getName());
        boolean invalidLocation = options.hasInvalidLocation() || (location != null && world == null) || (worldId != null && worldId < 0);
        Map<Integer, Material> materialTypes = Collections.emptyMap();
        if (!invalidLocation && (!options.getIncludeMaterials().isEmpty() || !options.getExcludeMaterials().isEmpty())) {
            materialTypes = readMaterialTypes(connection);
        }

        return new LookupFilter(userId, checkTime, checkEndTime, options.getRollbackState(), location, worldId, invalidLocation, options.getRadius(), options.getLimitOffset(), options.getLimitCount(),
                options.getIncludeMaterials(), options.getExcludeMaterials(), materialTypes,
                options.getUsers().isEmpty() ? null : userIds(connection, options.getUsers()), userIds(connection, options.getExcludeUsers()), !options.getExcludeUsers().isEmpty());
    }

    private static Map<Integer, Material> readMaterialTypes(Connection connection) throws Exception {
        Map<Integer, String> cached = ConfigHandler.materialsReversed;
        Map<Integer, String> materialNames;
        synchronized (cached) {
            materialNames = new HashMap<>(cached);
        }
        materialNames.keySet().removeIf(id -> id < 0);
        boolean shared = !Config.getGlobal().DATABASE_LOCK;
        if (materialNames.isEmpty() || shared) {
            String uncached = materialNames.isEmpty() ? "" : materialNames.keySet().stream().map(String::valueOf)
                    .collect(Collectors.joining(",", " WHERE id NOT IN (", ")"));
            try (PreparedStatement statement = QueryGuard.prepareRead(connection, "SELECT id, material FROM " + TablePrefix.current().table("material_map") + uncached);
                    ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    materialNames.put(results.getInt("id"), results.getString("material"));
                }
            }
        }
        Map<Integer, Material> materialTypes = new HashMap<>();
        materialNames.forEach((id, material) -> materialTypes.put(id, MaterialUtils.getTypeFromStoredName(material)));
        return materialTypes;
    }

    boolean hasInvalidUser() {
        return userId != null && userId < 0;
    }

    boolean hasInvalidLocation() {
        return invalidLocation;
    }

    boolean hasLocation() {
        return location != null;
    }

    boolean hasWorldFilter() {
        return worldId != null;
    }

    boolean hasExplicitLimit() {
        return limitOffset >= 0 && limitCount >= 0;
    }

    int effectiveLimitCount() {
        if (hasExplicitLimit()) {
            return Math.min(limitCount, QueryGuard.DEFAULT_API_MAX_ROWS);
        }
        return QueryGuard.DEFAULT_API_MAX_ROWS;
    }

    int effectiveLimitOffset() {
        return hasExplicitLimit() ? Math.max(0, limitOffset) : 0;
    }

    long armLimit() {
        return (long) effectiveLimitOffset() + (long) effectiveLimitCount();
    }

    boolean hasIncludedUserFilter() {
        return userId != null || includeUserIds != null;
    }

    static boolean supportsTypeIndex(String baseTable) {
        return "block".equals(baseTable)
                || "container".equals(baseTable)
                || "entity_container".equals(baseTable)
                || "item".equals(baseTable);
    }

    /**
     * Returns {@code true} when every requested action on {@code block} is covered by the partial
     * {@code hp_block_rare_action_idx (action, time DESC, rowid DESC) WHERE action IN (2, 3, 13)}.
     */
    static boolean isRareActionFilter(String baseTable, int[] actions) {
        if (!"block".equals(baseTable) || actions == null || actions.length == 0) {
            return false;
        }
        for (int action : actions) {
            if (action != LookupActions.INTERACTION
                    && action != LookupActions.ENTITY_KILL
                    && action != LookupActions.ENTITY_SPAWN) {
                return false;
            }
        }
        return true;
    }

    boolean isDrivenByRollbackState(String baseTable, DatabaseType type) {
        return rollbackState == RollbackState.ROLLED_BACK
                && LookupRaw.useRollbackStateTable(type)
                && LookupRaw.rollbackStateTableId(baseTable) >= 0;
    }

    boolean shouldTightenRollbackBounds(DatabaseType type, long nowSeconds) {
        if (rollbackState != RollbackState.ROLLED_BACK || !LookupRaw.useRollbackStateTable(type)) {
            return false;
        }
        if (tightenedMinTime != null && tightenedMaxTime != null) {
            return false;
        }
        if (checkTime <= 0) {
            return true;
        }
        long upper = checkEndTime != null ? checkEndTime.longValue() : nowSeconds;
        return (upper - (long) checkTime) > ROLLBACK_TIGHTEN_WINDOW_SECONDS;
    }

    LookupRaw.BoundSql buildRollbackBoundsSql(short[] tableIds, boolean inventory, TablePrefix prefix, DatabaseType type) {
        short[] rolledValues = inventory ? new short[] { 2, 3 } : new short[] { 1, 3 };
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT MIN(event_time) AS min_time, MAX(event_time) AS max_time FROM ")
                .append(prefix.table("rollback_state")).append(" WHERE ");
        if (tableIds.length == 1) {
            sb.append("table_id = ?").addShort(tableIds[0]);
        }
        else {
            sb.appendShortList("table_id", tableIds, false, type);
        }
        sb.append(" AND ");
        sb.appendShortList("rolled_back", rolledValues, false, type);
        sb.append(" AND event_time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND event_time <= ?").addInt(checkEndTime.intValue());
        }
        return sb.build();
    }

    RollbackTimeBounds queryRollbackTimeBounds(Connection connection, short[] tableIds, boolean inventory,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        LookupRaw.BoundSql bound = buildRollbackBoundsSql(tableIds, inventory, prefix, type);
        try (PreparedStatement statement = prepareAndBind(connection, bound);
                ResultSet results = statement.executeQuery()) {
            if (!results.next()) {
                return null;
            }
            long minTime = results.getLong("min_time");
            if (results.wasNull()) {
                return null;
            }
            long maxTime = results.getLong("max_time");
            if (results.wasNull()) {
                return null;
            }
            return new RollbackTimeBounds(minTime, maxTime);
        }
    }

    LookupFilter tightenForRollback(Connection connection, short[] tableIds, boolean inventory,
            TablePrefix prefix, DatabaseType type) throws SQLException {
        return tightenForRollback(connection, tableIds, inventory, prefix, type, System.currentTimeMillis() / 1000L);
    }

    LookupFilter tightenForRollback(Connection connection, short[] tableIds, boolean inventory,
            TablePrefix prefix, DatabaseType type, long nowSeconds) throws SQLException {
        if (!shouldTightenRollbackBounds(type, nowSeconds)) {
            return this;
        }
        RollbackTimeBounds bounds = queryRollbackTimeBounds(connection, tableIds, inventory, prefix, type);
        if (bounds == null) {
            return null;
        }
        return withTightenedRollbackBounds(bounds.minTime(), bounds.maxTime());
    }

    /**
     * Multi-cell grid {@code LATERAL} gate for PostgreSQL/TimescaleDB grid-indexed tables.
     * Strictly gated to {@code 1 < spanGx * spanGz <= 25} with NO selective leading-index filters
     * ({@code user}, {@code type}/material, rare {@code action}) and never on {@code ROLLED_BACK}
     * compressed chunks, preventing the 6,636x {@code grid_idx} hijack regression.
     */
    boolean isGridLateralEligible(String baseTable, DatabaseType type, boolean extraTypeFilter, boolean hasRareActionFilter) {
        if (type == null || !type.isPostgreSQL() || !LookupRaw.supportsGridPruning(type, baseTable)) {
            return false;
        }
        if (isDrivenByRollbackState(baseTable, type) || worldId == null || location == null || radius <= 0) {
            return false;
        }
        if (!hasPositivePagedLimit() || hasGridLateralDisqualifyingFilter(extraTypeFilter, hasRareActionFilter)) {
            return false;
        }
        return isMultiCellGridSpanWithinLimit();
    }

    private boolean hasPositivePagedLimit() {
        return effectiveLimitCount() > 0 && armLimit() > 0L;
    }

    private boolean hasGridLateralDisqualifyingFilter(boolean extraTypeFilter, boolean hasRareActionFilter) {
        return hasIncludedUserFilter() || !includeMaterials.isEmpty() || extraTypeFilter || hasRareActionFilter;
    }

    private boolean isMultiCellGridSpanWithinLimit() {
        int minX = clampToInt((long) location.getBlockX() - radius);
        int maxX = clampToInt((long) location.getBlockX() + radius);
        int minZ = clampToInt((long) location.getBlockZ() - radius);
        int maxZ = clampToInt((long) location.getBlockZ() + radius);
        long spanGx = (long) (maxX >> 7) - (long) (minX >> 7) + 1L;
        long spanGz = (long) (maxZ >> 7) - (long) (minZ >> 7) + 1L;
        long totalCells = spanGx * spanGz;
        return totalCells > 1L && totalCells <= MAX_GRID_LATERAL_CELLS;
    }

    /**
     * Resolves a single-key multi-user or multi-material/type {@code LATERAL} plan for non-spatial
     * PostgreSQL API queries ({@code location == null}) with {@code limit > 0} and {@code 2 <= ids.length <= 32}.
     */
    KeyLateralSpec resolveKeyLateral(String baseTable, DatabaseType type, boolean blockMaterialMode,
            boolean inventoryBlock, int[] extraTypeIds, boolean hasExtraTypeFilter) {
        if (type == null || !type.isPostgreSQL() || hasLocation() || !hasPositivePagedLimit()
                || isDrivenByRollbackState(baseTable, type)) {
            return null;
        }
        boolean hasUserFilter = hasIncludedUserFilter();
        boolean hasTypeFilter = !includeMaterials.isEmpty() || hasExtraTypeFilter;
        if (!hasTypeFilter) {
            KeyLateralSpec userSpec = resolveUserKeyLateral(type);
            if (userSpec != null) {
                return userSpec;
            }
        }
        if (!hasUserFilter && supportsTypeIndex(baseTable)) {
            return resolveTypeKeyLateral(type, blockMaterialMode, inventoryBlock, extraTypeIds);
        }
        return null;
    }

    private KeyLateralSpec resolveUserKeyLateral(DatabaseType type) {
        if (userId != null || includeUserIds == null || includeUserIds.isEmpty()) {
            return null;
        }
        return buildBoundedKeyLateral(type.getUserColumn(), parseDistinctIntIds(includeUserIds), true);
    }

    private KeyLateralSpec resolveTypeKeyLateral(DatabaseType type, boolean blockMaterialMode,
            boolean inventoryBlock, int[] extraTypeIds) {
        if (extraTypeIds != null) {
            return buildBoundedKeyLateral("type", distinctIntArray(extraTypeIds), false);
        }
        if (includeMaterials.isEmpty()) {
            return null;
        }
        if (blockMaterialMode && buildLegacyStonePredicate(includeMaterials, type, "") != null) {
            return null;
        }
        int[] ids = materialIdArray(includeMaterials, !blockMaterialMode && inventoryBlock);
        return buildBoundedKeyLateral("type", ids, false);
    }

    private static KeyLateralSpec buildBoundedKeyLateral(String column, int[] ids, boolean isUserKey) {
        if (ids.length >= MIN_KEY_LATERAL_IDS && ids.length <= MAX_KEY_LATERAL_IDS) {
            return new KeyLateralSpec(column, ids, isUserKey);
        }
        return null;
    }

    void appendGridLateralOpen(LookupRaw.SqlBuilder sb, String innerSelect, String tableAndJoins,
            String alias, DatabaseType type) {
        this.lastDialect = type;
        int minX = clampToInt((long) location.getBlockX() - radius);
        int maxX = clampToInt((long) location.getBlockX() + radius);
        int minZ = clampToInt((long) location.getBlockZ() - radius);
        int maxZ = clampToInt((long) location.getBlockZ() + radius);
        int minGx = minX >> 7;
        int maxGx = maxX >> 7;
        int minGz = minZ >> 7;
        int maxGz = maxZ >> 7;
        int[] gxValues = rangeArray(minGx, maxGx - minGx + 1);
        int[] gzValues = rangeArray(minGz, maxGz - minGz + 1);
        String q = qualifier(alias);
        sb.append("SELECT t.* FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(gxValues).addIntArray(gzValues)
                .append(innerSelect).append(" FROM ").append(tableAndJoins)
                .append(" WHERE ").append(q).append("wid = ? AND ").append(q).append("grid_x = gx.v AND ").append(q).append("grid_z = gz.v")
                .addInt(worldId.intValue())
                .append(" AND ").append(q).append("x >= ? AND ").append(q).append("x <= ? AND ").append(q).append("z >= ? AND ").append(q).append("z <= ?")
                .addInt(minX).addInt(maxX).addInt(minZ).addInt(maxZ);
        appendTimeAndUserWhere(sb, alias, type, false, false);
    }

    void appendKeyLateralOpen(LookupRaw.SqlBuilder sb, KeyLateralSpec spec, String innerSelect,
            String tableAndJoins, String alias, DatabaseType type) {
        this.lastDialect = type;
        String q = qualifier(alias);
        sb.append("SELECT t.* FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT ")
                .addIntArray(spec.ids())
                .append(innerSelect).append(" FROM ").append(tableAndJoins)
                .append(" WHERE ").append(q).append(spec.column()).append(" = k.v");
        appendTimeAndUserWhere(sb, alias, type, false, spec.isUserKey());
        if (worldId != null) {
            sb.append(" AND ").append(LocationQuery.predicate(q + "wid", " = ?")).addInt(worldId.intValue());
        }
    }

    void appendLateralClose(LookupRaw.SqlBuilder sb, String alias, boolean isUnionArm) {
        String q = qualifier(alias);
        long armLimit = armLimit();
        sb.append(" ORDER BY ").append(q).append("time DESC, ").append(q).append("rowid DESC LIMIT ?) AS t").addLong(armLimit);
        if (isUnionArm) {
            sb.append(" ORDER BY t.time DESC, t.id DESC LIMIT ?").addLong(armLimit);
        }
        else {
            sb.append(" ORDER BY t.time DESC, t.id DESC");
            appendLimit(sb);
        }
    }

    void appendRollbackStateDriverOpen(LookupRaw.SqlBuilder sb, String selectCols, String baseTable,
            String alias, String extraJoin, boolean inventory, TablePrefix prefix, DatabaseType type) {
        this.lastDialect = type;
        String q = qualifier(alias);
        sb.append("SELECT ").append(selectCols)
                .append(" FROM ").append(prefix.table("rollback_state")).append(" rs INNER JOIN ")
                .append(prefix.table(baseTable)).append(' ').append(alias)
                .append(" ON ").append(q).append("time = rs.event_time AND ").append(q).append("rowid = rs.event_rowid");
        if (extraJoin != null && !extraJoin.isEmpty()) {
            sb.append(' ').append(extraJoin);
        }
        sb.append(' ');
        appendRollbackStateDriverWhere(sb, baseTable, inventory, type);
        appendTimeAndUserWhere(sb, alias, type, false, false);
        appendSpatialAndGrid(sb, baseTable, alias, type);
    }

    void appendRollbackStateDriverWhere(LookupRaw.SqlBuilder sb, String baseTable, boolean inventory, DatabaseType type) {
        short tableId = LookupRaw.rollbackStateTableId(baseTable);
        short[] rolledValues = inventory ? new short[] { 2, 3 } : new short[] { 1, 3 };
        sb.append("WHERE rs.table_id = ? AND ").addShort(tableId);
        sb.appendShortList("rs.rolled_back", rolledValues, false, type);
        appendRollbackStateEventTimeBounds(sb);
    }

    void appendRollbackStateJoinClause(LookupRaw.SqlBuilder sb, String baseTable, String eventAlias,
            boolean inventory, TablePrefix prefix, DatabaseType type) {
        short tableId = LookupRaw.rollbackStateTableId(baseTable);
        short[] rolledValues = inventory ? new short[] { 2, 3 } : new short[] { 1, 3 };
        String q = qualifier(eventAlias);
        sb.append(" INNER JOIN ").append(prefix.table("rollback_state"))
                .append(" rs ON rs.table_id = ? AND rs.event_rowid = ").append(q).append("rowid")
                .append(" AND rs.event_time = ").append(q).append("time AND ").addShort(tableId);
        sb.appendShortList("rs.rolled_back", rolledValues, false, type);
    }

    void appendRollbackStateEventTimeBounds(LookupRaw.SqlBuilder sb) {
        if (tightenedMinTime != null && tightenedMaxTime != null) {
            sb.append(" AND rs.event_time >= ? AND rs.event_time <= ?")
                    .addLong(tightenedMinTime.longValue()).addLong(tightenedMaxTime.longValue());
        }
        else {
            sb.append(" AND rs.event_time > ?").addInt(checkTime);
            if (checkEndTime != null) {
                sb.append(" AND rs.event_time <= ?").addInt(checkEndTime.intValue());
            }
        }
    }

    static LookupRaw.BoundSql prependMaterializedCte(LookupRaw.BoundSql query, String cteName, LookupRaw.BoundSql cteBody) {
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("WITH ").append(cteName).append(" AS MATERIALIZED (").append(cteBody).append(") ").append(query);
        return sb.build();
    }

    String baseTable(String table, String alias, TablePrefix prefix) {
        return prefix.table(table) + alias(alias);
    }

    String widIndexHint(String table, DatabaseType type) {
        if (!hasLocation() || (type != null && type.isPostgreSQL())) {
            return "";
        }
        return WorldUtils.getWidIndex(table);
    }

    void appendWhere(LookupRaw.SqlBuilder sb, String baseTable, String alias, DatabaseType type) {
        appendTimeAndUserWhere(sb, alias, type);
        appendSpatialAndGrid(sb, baseTable, alias, type);
    }

    void appendEventTimeBounds(LookupRaw.SqlBuilder sb, String qualifier, boolean withWhere) {
        sb.append(withWhere ? "WHERE " : " AND ");
        if (tightenedMinTime != null && tightenedMaxTime != null) {
            sb.append(qualifier).append("time >= ? AND ").append(qualifier).append("time <= ?")
                    .addLong(tightenedMinTime.longValue()).addLong(tightenedMaxTime.longValue());
        }
        else {
            sb.append(qualifier).append("time > ?").addInt(checkTime);
            if (checkEndTime != null) {
                sb.append(" AND ").append(qualifier).append("time <= ?").addInt(checkEndTime.intValue());
            }
        }
    }

    void appendTimeAndUserWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type) {
        appendTimeAndUserWhere(sb, alias, type, true, false);
    }

    void appendTimeAndUserWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type, boolean withWhere, boolean skipIncludeUsers) {
        this.lastDialect = type;
        String qualifier = qualifier(alias);
        appendEventTimeBounds(sb, qualifier, withWhere);
        if (!skipIncludeUsers && userId != null) {
            sb.append(" AND ").append(qualifier).append(type.getUserColumn()).append(" = ?").addInt(userId.intValue());
        }
        appendUserWhere(sb, alias, skipIncludeUsers ? null : includeUserIds, excludeUserIds, hasExcludeUsers, type);
    }

    void appendSpatialAndGrid(LookupRaw.SqlBuilder sb, String baseTable, String alias, DatabaseType type) {
        String qualifier = qualifier(alias);
        if (worldId != null) {
            sb.append(" AND ").append(LocationQuery.predicate(qualifier + "wid", " = ?")).addInt(worldId.intValue());
        }
        if (location != null) {
            int x = location.getBlockX();
            int y = location.getBlockY();
            int z = location.getBlockZ();
            if (radius > 0) {
                int minX = clampToInt((long) x - radius);
                int maxX = clampToInt((long) x + radius);
                int minZ = clampToInt((long) z - radius);
                int maxZ = clampToInt((long) z + radius);
                sb.append(" AND ").append(LocationQuery.predicate(qualifier + "x", " >= ?")).addInt(minX)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "x", " <= ?")).addInt(maxX)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " >= ?")).addInt(minZ)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " <= ?")).addInt(maxZ);
                if (LookupRaw.supportsGridPruning(type, baseTable)) {
                    appendGridAxis(sb, qualifier + "grid_x", minX >> 7, maxX >> 7);
                    appendGridAxis(sb, qualifier + "grid_z", minZ >> 7, maxZ >> 7);
                }
            }
            else {
                sb.append(" AND ").append(LocationQuery.predicate(qualifier + "x", " = ?")).addInt(x)
                        .append(" AND ").append(qualifier).append("y = ?").addInt(y)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " = ?")).addInt(z);
                if (LookupRaw.supportsGridPruning(type, baseTable)) {
                    sb.append(" AND ").append(qualifier).append("grid_x = ?").addInt(x >> 7)
                            .append(" AND ").append(qualifier).append("grid_z = ?").addInt(z >> 7);
                }
            }
        }
    }

    static void appendGridAxis(LookupRaw.SqlBuilder sb, String column, int minGrid, int maxGrid) {
        if (minGrid == maxGrid) {
            sb.append(" AND ").append(column).append(" = ?").addInt(minGrid);
            return;
        }
        long span = (long) maxGrid - (long) minGrid + 1L;
        if (span <= MAX_GRID_ANY_SPAN) {
            int[] values = new int[(int) span];
            for (int i = 0; i < values.length; i++) {
                values[i] = minGrid + i;
            }
            sb.append(" AND ").append(column).append(" = ANY(?::int[])").addIntArray(values);
        }
        else {
            sb.append(" AND ").append(column).append(" BETWEEN ? AND ?").addInt(minGrid).addInt(maxGrid);
        }
    }

    /**
     * Appends the original-location arm WHERE clause for {@code entity_container} lookups
     * (uses {@code entity_rows.wid/x/y/z} + {@code grid_x/grid_z} with no cross-table {@code OR}).
     */
    void appendEntityContainerOriginalWhere(LookupRaw.SqlBuilder sb, String transactionAlias, DatabaseType type) {
        appendWhere(sb, "entity_container", transactionAlias, type);
    }

    /**
     * Appends the moved-entity (current-location) arm WHERE clause for {@code entity_container} lookups,
     * disjoint from the original-location arm so {@code UNION ALL} never produces duplicates.
     */
    void appendEntityContainerCurrentWhere(LookupRaw.SqlBuilder sb, String transactionAlias, String entityAlias, DatabaseType type) {
        appendTimeAndUserWhere(sb, transactionAlias, type);
        if (worldId == null) {
            return;
        }
        String tx = qualifier(transactionAlias);
        String sp = qualifier(entityAlias);
        appendCurrentSpawnSpatial(sb, sp);
        sb.append(" AND (").append(sp).append("time <= 0 OR ").append(tx).append("time >= ").append(sp).append("time - 60)");
        appendNegatedOriginalSpatial(sb, tx);
    }

    void appendCurrentSpawnSpatial(LookupRaw.SqlBuilder sb, String spawnQualifier) {
        sb.append(" AND ").append(spawnQualifier).append("current_wid = ?").addInt(worldId.intValue());
        if (location == null) {
            return;
        }
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (radius > 0) {
            int minX = clampToInt((long) x - radius);
            int maxX = clampToInt((long) x + radius);
            int minZ = clampToInt((long) z - radius);
            int maxZ = clampToInt((long) z + radius);
            sb.append(" AND ").append(spawnQualifier).append("x >= ?").addInt(minX)
                    .append(" AND ").append(spawnQualifier).append("x < ?").addLong((long) maxX + 1L)
                    .append(" AND ").append(spawnQualifier).append("z >= ?").addInt(minZ)
                    .append(" AND ").append(spawnQualifier).append("z < ?").addLong((long) maxZ + 1L);
        }
        else {
            sb.append(" AND ").append(spawnQualifier).append("x >= ?").addInt(x)
                    .append(" AND ").append(spawnQualifier).append("x < ?").addLong((long) x + 1L)
                    .append(" AND ").append(spawnQualifier).append("y >= ?").addInt(y)
                    .append(" AND ").append(spawnQualifier).append("y < ?").addLong((long) y + 1L)
                    .append(" AND ").append(spawnQualifier).append("z >= ?").addInt(z)
                    .append(" AND ").append(spawnQualifier).append("z < ?").addLong((long) z + 1L);
        }
    }

    void appendNegatedOriginalSpatial(LookupRaw.SqlBuilder sb, String qualifier) {
        if (worldId == null) {
            return;
        }
        if (location == null) {
            sb.append(" AND ").append(qualifier).append("wid <> ?").addInt(worldId.intValue());
            return;
        }
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (radius > 0) {
            int minX = clampToInt((long) x - radius);
            int maxX = clampToInt((long) x + radius);
            int minZ = clampToInt((long) z - radius);
            int maxZ = clampToInt((long) z + radius);
            sb.append(" AND NOT (").append(qualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(qualifier).append("x >= ?").addInt(minX)
                    .append(" AND ").append(qualifier).append("x <= ?").addInt(maxX)
                    .append(" AND ").append(qualifier).append("z >= ?").addInt(minZ)
                    .append(" AND ").append(qualifier).append("z <= ?").addInt(maxZ)
                    .append(')');
        }
        else {
            sb.append(" AND NOT (").append(qualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(qualifier).append("x = ?").addInt(x)
                    .append(" AND ").append(qualifier).append("y = ?").addInt(y)
                    .append(" AND ").append(qualifier).append("z = ?").addInt(z)
                    .append(')');
        }
    }

    /**
     * Appends time-bounded and grid-pruned entity spatial filtering against the base {@code block} table.
     */
    void appendEntityWhere(LookupRaw.SqlBuilder sb, String alias, TablePrefix prefix, DatabaseType type) {
        appendTimeAndUserWhere(sb, alias, type);
        if (worldId == null) {
            return;
        }
        String transaction = qualifier(alias);
        String blockTable = prefix.table("block");
        String spawnTable = prefix.table("entity_spawn");

        if (location == null) {
            sb.append(" AND (").append(LocationQuery.predicate(transaction + "wid", " = ?")).addInt(worldId.intValue())
                    .append(" OR ").append(transaction).append("rowid IN (SELECT spawn_rows.block_rowid AS rowid FROM ")
                    .append(spawnTable).append(" spawn_rows INNER JOIN ").append(blockTable)
                    .append(" linked_rows ON linked_rows.rowid = spawn_rows.block_rowid AND linked_rows.data = spawn_rows.rowid AND linked_rows.action = ")
                    .append(String.valueOf(LookupActions.ENTITY_SPAWN))
                    .append(" WHERE spawn_rows.current_wid = ?").addInt(worldId.intValue())
                    .append(" AND spawn_rows.wid <> ?").addInt(worldId.intValue())
                    .append(" AND linked_rows.time > ?").addInt(checkTime);
            if (checkEndTime != null) {
                sb.append(" AND linked_rows.time <= ?").addInt(checkEndTime.intValue());
            }
            sb.append(" AND (spawn_rows.time <= 0 OR (linked_rows.time >= spawn_rows.time - 60 AND linked_rows.time <= spawn_rows.time + 60))))");
            return;
        }

        sb.append(" AND ").append(transaction).append("rowid IN (SELECT rowid FROM (SELECT original_rows.rowid AS rowid FROM ")
                .append(blockTable).append(" AS original_rows WHERE original_rows.time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND original_rows.time <= ?").addInt(checkEndTime.intValue());
        }
        appendSpatialAndGrid(sb, "block", "original_rows", type);
        sb.append(" UNION ALL SELECT spawn_rows.block_rowid AS rowid FROM ").append(spawnTable)
                .append(" spawn_rows INNER JOIN ").append(blockTable)
                .append(" linked_rows ON linked_rows.rowid = spawn_rows.block_rowid AND linked_rows.data = spawn_rows.rowid AND linked_rows.action = ")
                .append(String.valueOf(LookupActions.ENTITY_SPAWN))
                .append(" WHERE linked_rows.time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND linked_rows.time <= ?").addInt(checkEndTime.intValue());
        }
        sb.append(" AND (spawn_rows.time <= 0 OR (linked_rows.time >= spawn_rows.time - 60 AND linked_rows.time <= spawn_rows.time + 60))");
        appendCurrentSpawnSpatial(sb, "spawn_rows.");
        sb.append(") entity_locations)");
    }

    void appendNegatedSpawnOriginSpatial(LookupRaw.SqlBuilder sb, String spawnQualifier) {
        if (worldId == null) {
            return;
        }
        if (location == null) {
            sb.append(" AND ").append(spawnQualifier).append("wid <> ?").addInt(worldId.intValue());
            return;
        }
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (radius > 0) {
            int minX = clampToInt((long) x - radius);
            int maxX = clampToInt((long) x + radius);
            int minZ = clampToInt((long) z - radius);
            int maxZ = clampToInt((long) z + radius);
            sb.append(" AND NOT (").append(spawnQualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(spawnQualifier).append("origin_x >= ?").addInt(minX)
                    .append(" AND ").append(spawnQualifier).append("origin_x < ?").addLong((long) maxX + 1L)
                    .append(" AND ").append(spawnQualifier).append("origin_z >= ?").addInt(minZ)
                    .append(" AND ").append(spawnQualifier).append("origin_z < ?").addLong((long) maxZ + 1L)
                    .append(')');
        }
        else {
            sb.append(" AND NOT (").append(spawnQualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(spawnQualifier).append("origin_x >= ?").addInt(x)
                    .append(" AND ").append(spawnQualifier).append("origin_x < ?").addLong((long) x + 1L)
                    .append(" AND ").append(spawnQualifier).append("origin_y >= ?").addInt(y)
                    .append(" AND ").append(spawnQualifier).append("origin_y < ?").addLong((long) y + 1L)
                    .append(" AND ").append(spawnQualifier).append("origin_z >= ?").addInt(z)
                    .append(" AND ").append(spawnQualifier).append("origin_z < ?").addLong((long) z + 1L)
                    .append(')');
        }
    }

    /**
     * Appends the tracked-entity current-location arm WHERE clause for {@code EntityAPI} {@code UNION ALL} queries.
     * Matches moved {@code ENTITY_SPAWN} rows whose current location is in bounds while excluding rows already
     * matched by the original-location arm.
     */
    void appendEntityCurrentSpawnWhere(LookupRaw.SqlBuilder sb, String blockAlias, String spawnAlias, DatabaseType type) {
        appendTimeAndUserWhere(sb, blockAlias, type);
        String blk = qualifier(blockAlias);
        String sp = qualifier(spawnAlias);
        sb.append(" AND ").append(sp).append("block_rowid IS NOT NULL")
                .append(" AND (").append(sp).append("time <= 0 OR (").append(blk).append("time >= ").append(sp)
                .append("time - 60 AND ").append(blk).append("time <= ").append(sp).append("time + 60))");
        if (worldId != null) {
            appendCurrentSpawnSpatial(sb, sp);
            appendNegatedSpawnOriginSpatial(sb, sp);
            appendNegatedOriginalSpatial(sb, blk);
        }
    }

    /**
     * Appends rollback state filter predicate.
     * On PostgreSQL/TimescaleDB with Plan B {@code hp_rollback_state}, emits {@code EXISTS}/{@code NOT EXISTS}
     * with {@code rs.event_time = time} (works uniformly for {@code block}, {@code container}, {@code item},
     * {@code entity_container}, {@code sign}, and {@code entity_interaction} without requiring {@code *_read} views).
     */
    void appendRollbackWhere(LookupRaw.SqlBuilder sb, String baseTable, String alias, boolean inventory, TablePrefix prefix, DatabaseType type) {
        if (rollbackState == null || rollbackState == RollbackState.ANY) {
            return;
        }
        String qualifier = qualifier(alias);
        if (LookupRaw.useRollbackStateTable(type)) {
            short tableId = LookupRaw.rollbackStateTableId(baseTable);
            if (tableId < 0) {
                sb.append(" AND 1 = 0");
                return;
            }
            String rolledValues = inventory ? "(2,3)" : "(1,3)";
            boolean wantRolledBack = rollbackState == RollbackState.ROLLED_BACK;
            sb.append(wantRolledBack ? " AND EXISTS (" : " AND NOT EXISTS (")
                    .append("SELECT 1 FROM ").append(prefix.table("rollback_state"))
                    .append(" rs WHERE rs.table_id = ? AND rs.event_rowid = ").append(qualifier).append("rowid")
                    .append(" AND rs.event_time = ").append(qualifier).append("time")
                    .append(" AND rs.rolled_back IN ").append(rolledValues).append(')')
                    .addShort(tableId);
            return;
        }
        String values;
        if (inventory) {
            values = rollbackState == RollbackState.ROLLED_BACK ? "(2,3)" : "(0,1)";
        }
        else {
            values = rollbackState == RollbackState.ROLLED_BACK ? "(1,3)" : "(0,2)";
        }
        sb.append(" AND ").append(qualifier).append("rolled_back IN ").append(values);
    }

    static void appendActionWhere(LookupRaw.SqlBuilder sb, String alias, int[] actions, DatabaseType type) {
        if (actions != null && actions.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(qualifier(alias) + "action", actions, false, type);
        }
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias) {
        appendMaterialWhere(sb, alias, false, effectiveDialect());
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type) {
        appendMaterialWhere(sb, alias, false, type);
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, boolean inventoryBlock) {
        appendMaterialWhere(sb, alias, inventoryBlock, effectiveDialect());
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, boolean inventoryBlock, DatabaseType type) {
        appendMaterialWhere(sb, alias, inventoryBlock, type, false);
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, boolean inventoryBlock, DatabaseType type, boolean skipInclude) {
        String qualifier = qualifier(alias);
        if (!skipInclude && !includeMaterials.isEmpty()) {
            appendIdWhere(sb, qualifier + "type", materialIds(includeMaterials, inventoryBlock), true, type);
        }
        if (!excludeMaterials.isEmpty()) {
            String ids = materialIds(excludeMaterials, inventoryBlock);
            if (!ids.isEmpty()) {
                appendIdWhere(sb, qualifier + "type", ids, false, type);
            }
            else {
                sb.append(" AND ").append(qualifier).append("type IS NOT NULL");
            }
        }
    }

    void appendBlockMaterialWhere(LookupRaw.SqlBuilder sb) {
        appendBlockMaterialWhere(sb, "", effectiveDialect(), false);
    }

    void appendBlockMaterialWhere(LookupRaw.SqlBuilder sb, DatabaseType type) {
        appendBlockMaterialWhere(sb, "", type, false);
    }

    void appendBlockMaterialWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type, boolean skipInclude) {
        String q = qualifier(alias);
        String entityActions = LookupActions.ENTITY_KILL + "," + LookupActions.ENTITY_SPAWN;
        if (!includeMaterials.isEmpty()) {
            if (skipInclude) {
                sb.append(" AND ").append(q).append("action NOT IN (").append(entityActions).append(')');
            }
            else {
                LookupRaw.BoundSql predicate = buildBlockMaterialPredicate(includeMaterials, type, q);
                if (predicate == null) {
                    sb.append(" AND 1 = 0");
                }
                else {
                    sb.append(" AND ").append(q).append("action NOT IN (").append(entityActions).append(") AND ").append(predicate);
                }
            }
        }
        if (!excludeMaterials.isEmpty()) {
            LookupRaw.BoundSql predicate = buildBlockMaterialPredicate(excludeMaterials, type, q);
            if (predicate != null) {
                sb.append(" AND (").append(q).append("action IN (").append(entityActions).append(") OR NOT ").append(predicate).append(")");
            }
            else {
                sb.append(" AND (").append(q).append("action IN (").append(entityActions).append(") OR ").append(q).append("type IS NOT NULL)");
            }
        }
    }

    private DatabaseType effectiveDialect() {
        return lastDialect != null ? lastDialect : activeType();
    }

    void appendLimit(LookupRaw.SqlBuilder sb) {
        int safeLimit = effectiveLimitCount();
        if (hasExplicitLimit()) {
            sb.append(" LIMIT ? OFFSET ?").addInt(safeLimit).addInt(effectiveLimitOffset());
        }
        else {
            sb.append(" LIMIT ?").addInt(safeLimit);
        }
    }

    static String descendingOrderForAlias(String alias, DatabaseType type) {
        String base = InspectorLookup.descendingEventOrder(type);
        if (alias == null || alias.isEmpty()) {
            return base;
        }
        String q = alias + ".";
        return base.replace("time", q + "time").replace("rowid", q + "rowid");
    }

    /**
     * Wraps a limited PostgreSQL/TimescaleDB API query with deferred {@code LEFT JOIN hp_item_meta_map}
     * and/or {@code LEFT JOIN hp_rollback_state} so dictionary/override joins execute ONLY on the final
     * returned rows outside {@code LIMIT}.
     */
    static LookupRaw.BoundSql wrapDeferredPgJoins(LookupRaw.BoundSql innerLimitedQuery, short rollbackTableId,
            boolean resolveMeta, String metaAlias, String rawMetaColumn, String outerOrderBy,
            TablePrefix prefix, DatabaseType type) {
        if (type == null || !type.isPostgreSQL()) {
            return innerLimitedQuery;
        }
        boolean joinRollback = shouldJoinDeferredRollback(rollbackTableId, type);
        if (!resolveMeta && !joinRollback) {
            return innerLimitedQuery;
        }

        LookupRaw.SqlBuilder wrapped = new LookupRaw.SqlBuilder();
        wrapped.append("SELECT q.*");
        if (resolveMeta) {
            wrapped.append(", COALESCE(m.data, q.").append(rawMetaColumn).append(") AS ").append(metaAlias);
        }
        if (joinRollback) {
            wrapped.append(", COALESCE(rs.rolled_back, 0) AS effective_rolled_back");
        }
        wrapped.append(" FROM (").append(innerLimitedQuery).append(") AS q");
        appendDeferredPgLeftJoins(wrapped, rollbackTableId, resolveMeta, joinRollback, prefix);
        if (outerOrderBy != null && !outerOrderBy.isEmpty()) {
            wrapped.append(" ORDER BY ").append(outerOrderBy);
        }
        return wrapped.build();
    }

    private static boolean shouldJoinDeferredRollback(short rollbackTableId, DatabaseType type) {
        return LookupRaw.useRollbackStateTable(type)
                && (rollbackTableId >= 0 || rollbackTableId == MULTI_TABLE_RS_ID);
    }

    private static void appendDeferredPgLeftJoins(LookupRaw.SqlBuilder wrapped, short rollbackTableId,
            boolean resolveMeta, boolean joinRollback, TablePrefix prefix) {
        if (resolveMeta) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("item_meta_map"))
                    .append(" m ON m.id = q.meta_id");
        }
        if (joinRollback) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("rollback_state")).append(" rs ON ");
            if (rollbackTableId >= 0) {
                wrapped.append("rs.table_id = ? AND rs.event_rowid = q.id").addShort(rollbackTableId);
            }
            else {
                wrapped.append("rs.table_id = q.rs_table_id AND rs.event_rowid = q.id");
            }
        }
    }

    static int readRolledBack(ResultSet results, DatabaseType type) throws SQLException {
        return LookupRaw.useRollbackStateTable(type) ? results.getInt("effective_rolled_back") : results.getInt("rolled_back");
    }

    private LookupRaw.BoundSql buildBlockMaterialPredicate(List<Material> materials, DatabaseType type, String qualifier) {
        boolean isPg = type != null && type.isPostgreSQL();
        List<Material> blockMaterials = materials.stream().filter(material -> material != Material.STONE).collect(Collectors.toList());
        int[] nonStoneIds = materialIdArray(blockMaterials, false);
        LookupRaw.BoundSql stone = buildLegacyStonePredicate(materials, type, qualifier);
        if (nonStoneIds.length == 0) {
            return stone;
        }
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append('(');
        if (isPg) {
            sb.appendIntList(qualifier + "type", nonStoneIds, false, type);
        }
        else {
            sb.append(qualifier).append("type IN (").append(joinIntIds(nonStoneIds)).append(')');
        }
        if (stone != null) {
            sb.append(" OR ").append(stone);
        }
        sb.append(')');
        return sb.build();
    }

    private LookupRaw.BoundSql buildLegacyStonePredicate(List<Material> materials, DatabaseType type, String qualifier) {
        boolean isPg = type != null && type.isPostgreSQL();
        int[] stoneDataValues = collectLegacyStoneDataValues(materials);
        boolean includeBaseStone = materials.contains(Material.STONE);
        if (!includeBaseStone && stoneDataValues.length == 0) {
            return null;
        }
        int[] stoneIds = materialIdArray(List.of(Material.STONE), false);
        if (stoneIds.length == 0) {
            return null;
        }

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append('(');
        if (isPg) {
            sb.appendIntList(qualifier + "type", stoneIds, false, type);
        }
        else {
            sb.append(qualifier).append("type IN (").append(joinIntIds(stoneIds)).append(')');
        }
        sb.append(" AND (");
        appendLegacyStoneDataClause(sb, includeBaseStone, stoneDataValues, isPg, type, qualifier);
        sb.append("))");
        return sb.build();
    }

    private static int[] collectLegacyStoneDataValues(List<Material> materials) {
        List<Integer> stoneDataList = new ArrayList<>();
        for (int data = 1; data <= 6; data++) {
            Material material = Material.getMaterial(StringUtils.nameFilter("stone", data).toUpperCase(Locale.ROOT));
            if (material != null && materials.contains(material)) {
                stoneDataList.add(Integer.valueOf(data));
            }
        }
        return stoneDataList.stream().mapToInt(Integer::intValue).toArray();
    }

    private static void appendLegacyStoneDataClause(LookupRaw.SqlBuilder sb, boolean includeBaseStone,
            int[] stoneDataValues, boolean isPg, DatabaseType type, String qualifier) {
        if (includeBaseStone) {
            // On PG, hp_block.data is INTEGER NOT NULL DEFAULT 0; avoid non-sargable COALESCE(data, 0).
            if (isPg) {
                sb.append(qualifier).append("data NOT BETWEEN 1 AND 6");
            }
            else {
                sb.append("COALESCE(").append(qualifier).append("data,0) NOT BETWEEN 1 AND 6");
            }
        }
        if (stoneDataValues.length > 0) {
            if (includeBaseStone) {
                sb.append(" OR ");
            }
            if (isPg) {
                sb.appendIntList(qualifier + "data", stoneDataValues, false, type);
            }
            else {
                sb.append("COALESCE(").append(qualifier).append("data,0) IN (").append(joinIntIds(stoneDataValues)).append(')');
            }
        }
    }

    static String userIds(Connection connection, List<String> users) throws Exception {
        StringJoiner result = new StringJoiner(",");
        for (String user : users) {
            Integer id = getUserId(connection, user);
            if (id == null) {
                // An empty name or #global matches every user.
                return null;
            }
            if (id >= 0) {
                result.add(String.valueOf(id));
            }
        }
        return result.toString();
    }

    private static void appendUserWhere(LookupRaw.SqlBuilder sb, String alias, String includeUserIds,
            String excludeUserIds, boolean hasExcludeUsers, DatabaseType type) {
        String column = qualifier(alias) + type.getUserColumn();
        if (includeUserIds != null) {
            appendIdWhere(sb, column, includeUserIds, true, type);
        }
        if (excludeUserIds == null) {
            sb.append(" AND 1 = 0");
        }
        else if (!excludeUserIds.isEmpty()) {
            appendIdWhere(sb, column, excludeUserIds, false, type);
        }
        else if (hasExcludeUsers) {
            sb.append(" AND ").append(column).append(" IS NOT NULL");
        }
    }

    private static void appendIdWhere(LookupRaw.SqlBuilder sb, String column, String ids, boolean include, DatabaseType type) {
        if (!ids.isEmpty()) {
            if (type != null && type.isPostgreSQL()) {
                int[] parsed = parseIntIds(ids);
                if (parsed.length > 0) {
                    sb.append(" AND ");
                    sb.appendIntList(column, parsed, !include, type);
                    return;
                }
            }
            sb.append(" AND ").append(column).append(include ? " IN (" : " NOT IN (").append(ids).append(")");
        }
        else if (include) {
            sb.append(" AND 1 = 0");
        }
    }

    private static int[] parseDistinctIntIds(String ids) {
        return distinctIntArray(parseIntIds(ids));
    }

    private static int[] distinctIntArray(int[] ids) {
        if (ids == null || ids.length <= 1) {
            return ids == null ? new int[0] : ids;
        }
        Set<Integer> unique = new LinkedHashSet<>(ids.length * 2);
        for (int id : ids) {
            unique.add(Integer.valueOf(id));
        }
        int[] result = new int[unique.size()];
        int idx = 0;
        for (Integer id : unique) {
            result[idx++] = id.intValue();
        }
        return result;
    }

    private static int[] rangeArray(int start, int length) {
        int[] values = new int[length];
        for (int i = 0; i < length; i++) {
            values[i] = start + i;
        }
        return values;
    }

    private static int[] parseIntIds(String ids) {
        String[] parts = ids.split(",");
        List<Integer> values = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(Integer.valueOf(trimmed));
            }
        }
        int[] result = new int[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = values.get(i).intValue();
        }
        return result;
    }

    private static String joinIntIds(int[] ids) {
        StringJoiner joiner = new StringJoiner(",");
        for (int id : ids) {
            joiner.add(Integer.toString(id));
        }
        return joiner.toString();
    }

    private int[] materialIdArray(List<Material> materials, boolean inventoryBlock) {
        List<Integer> result = new ArrayList<>();
        for (Map.Entry<Integer, Material> entry : materialTypes.entrySet()) {
            Material material = inventoryBlock ? ItemUtils.itemFilter(entry.getValue(), true) : entry.getValue();
            if (entry.getKey() >= 0 && material != null && materials.contains(material)) {
                result.add(entry.getKey());
            }
        }
        int[] arr = new int[result.size()];
        for (int i = 0; i < result.size(); i++) {
            arr[i] = result.get(i).intValue();
        }
        Arrays.sort(arr);
        return arr;
    }

    private String materialIds(List<Material> materials, boolean inventoryBlock) {
        return joinIntIds(materialIdArray(materials, inventoryBlock));
    }

    private static String qualifier(String alias) {
        return alias == null || alias.isEmpty() ? "" : alias + ".";
    }

    private static String alias(String alias) {
        return alias == null || alias.isEmpty() ? "" : " AS " + alias;
    }

    static Integer getUserId(Connection connection, String user) throws Exception {
        if (user == null || user.isEmpty() || user.equalsIgnoreCase("#global")) {
            return null;
        }

        return UserStatement.findId(connection, user);
    }

    static int clampToInt(long value) {
        return Util.clampCoordinate(value);
    }
}
