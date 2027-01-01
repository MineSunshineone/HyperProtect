package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.rollback.RollbackUtil;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class ChestTransactionLookup {

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact) {
        return performLookup(command, statement, l, commandSender, page, limit, exact, null);
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact, Integer entitySpawnRowId) {
        return performLookup(command, statement, l, commandSender, page, limit, exact, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact, Integer entitySpawnRowId, long inspectGeneration) {
        List<String> result = new ArrayList<>();
        String name = ConfigHandler.sessionIdentity(commandSender);
        clearEntityContainerIfBlockLookup(name, entitySpawnRowId, inspectGeneration);

        try {
            if (l == null || l.getWorld() == null) {
                return result;
            }

            String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
            ChestQuerySpec spec = createChestQuerySpec(statement, l, page, limit, exact, entitySpawnRowId);
            InspectorLookup.PageCursor seek = InspectorLookup.resume(
                    name, inspectGeneration, spec.targetKey(), spec.safePage(), spec.safeLimit(), spec.type());
            ExecutedChestPage executedPage = executeChestPage(statement, spec, seek);
            boolean found = appendChestRows(result, statement, commandSender, resolvedCommand, spec, executedPage.rows());
            InspectorLookup.PageCursor lastRowCursor = resolveLastChestCursor(executedPage.rows(), executedPage.hasMore());
            InspectorLookup.CountResolution countResolution = resolveChestTotalCount(
                    statement, name, spec, executedPage, lastRowCursor);
            appendChestFooterOrEmptyState(
                    result, resolvedCommand, found, executedPage.pageQuery(), countResolution, spec.safePage(), spec.safeLimit());
            publishChestInspectSession(name, inspectGeneration, spec, lastRowCursor);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    private record ChestTarget(
            String baseTable,
            String index,
            String order,
            Long entityMinTime,
            int displayWorldId,
            int displayX,
            int displayY,
            int displayZ) {
    }

    private record ChestQuerySpec(
            int safePage,
            int safeLimit,
            DatabaseType type,
            int x,
            int y,
            int z,
            int x2,
            int y2,
            int z2,
            int blockX,
            int blockZ,
            long time,
            int worldId,
            int displayWorldId,
            int displayX,
            int displayY,
            int displayZ,
            String baseTable,
            String index,
            String order,
            boolean resolveItemMeta,
            String columns,
            TablePrefix prefix,
            Long entityMinTime,
            long existingMinTime,
            boolean doubleChestUnion,
            boolean exact,
            Integer entitySpawnRowId,
            String targetKey) {
    }

    private record ExecutedChestPage(
            InspectorLookup.PreparedPage pageQuery,
            List<ChestRow> rows,
            boolean hasMore) {
    }

    private record ChestTargetNames(
            String displayTarget,
            String tooltipType,
            String targetIdentifier) {
    }

    private static void clearEntityContainerIfBlockLookup(String name, Integer entitySpawnRowId, long inspectGeneration) {
        if (entitySpawnRowId == null) {
            LookupThrottle.publish(name, () -> {
                if (ConfigHandler.inspectSessionStore().isCurrentGeneration(inspectGeneration)) {
                    ConfigHandler.lookupEntityContainer.remove(name);
                }
            });
        }
    }

    private static ChestQuerySpec createChestQuerySpec(Statement statement, Location location,
            int page, int limit, boolean exact, Integer entitySpawnRowId) throws Exception {
        int safePage = InspectorLookup.clampPage(page);
        int safeLimit = InspectorLookup.clampLimit(limit);
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        int x = (int) Math.floor(location.getX());
        int y = (int) Math.floor(location.getY());
        int z = (int) Math.floor(location.getZ());
        int x2 = (int) Math.ceil(location.getX());
        int y2 = (int) Math.ceil(location.getY());
        int z2 = (int) Math.ceil(location.getZ());
        int blockX = location.getBlockX();
        int blockZ = location.getBlockZ();
        long time = System.currentTimeMillis() / 1000L;
        int worldId = WorldUtils.getWorldId(location.getWorld().getName());
        boolean resolveItemMeta = type.isPostgreSQL();
        String columns = resolveItemMeta
                ? "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,meta_id,metadata as raw_metadata,rolled_back"
                : "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,metadata,rolled_back";
        TablePrefix prefix = TablePrefix.current();
        ChestTarget target = resolveChestTarget(statement, location, worldId, entitySpawnRowId, type);
        long existingMinTime = target.entityMinTime() != null ? target.entityMinTime().longValue() : 0L;
        boolean doubleChestUnion = entitySpawnRowId == null && type.isPostgreSQL() && !exact && ((x != x2) ^ (z != z2));
        String targetKey = buildChestTargetKey(entitySpawnRowId, exact, worldId, blockX, x, x2, y, blockZ, z, z2);
        return new ChestQuerySpec(safePage, safeLimit, type, x, y, z, x2, y2, z2, blockX, blockZ, time, worldId,
                target.displayWorldId(), target.displayX(), target.displayY(), target.displayZ(),
                target.baseTable(), target.index(), target.order(), resolveItemMeta, columns, prefix,
                target.entityMinTime(), existingMinTime, doubleChestUnion, exact, entitySpawnRowId, targetKey);
    }

    private static ChestTarget resolveChestTarget(Statement statement, Location location, int worldId,
            Integer entitySpawnRowId, DatabaseType type) throws Exception {
        int displayWorldId = worldId;
        int displayX = location.getBlockX();
        int displayY = location.getBlockY();
        int displayZ = location.getBlockZ();
        if (entitySpawnRowId == null) {
            return new ChestTarget("container", WorldUtils.getWidIndex("container"),
                    InspectorLookup.descendingEventOrder(type), null,
                    displayWorldId, displayX, displayY, displayZ);
        }
        String order = type.isPostgreSQL() ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : "time DESC,rowid DESC";
        EntitySpawnRecord record = EntitySpawnStatement.loadLocationRecords(
                statement.getConnection(), Collections.singleton(entitySpawnRowId)).get(entitySpawnRowId);
        if (record == null) {
            return new ChestTarget("entity_container", "", order, null,
                    displayWorldId, displayX, displayY, displayZ);
        }
        Long entityMinTime = record.getSpawnTime() > 0L
                ? Long.valueOf(Math.max(0L, record.getSpawnTime() - 60L))
                : null;
        displayWorldId = record.getWorldId();
        displayX = (int) Math.floor(record.getX());
        displayY = (int) Math.floor(record.getY());
        displayZ = (int) Math.floor(record.getZ());
        Map<UUID, Location> loadedLocations = EntitySpawnTracking.findLoadedLocations(
                Collections.singleton(record.getUuid()));
        Location loadedLocation = loadedLocations.get(record.getUuid());
        if (loadedLocation != null && loadedLocation.getWorld() != null) {
            displayWorldId = WorldUtils.getWorldId(loadedLocation.getWorld().getName());
            displayX = loadedLocation.getBlockX();
            displayY = loadedLocation.getBlockY();
            displayZ = loadedLocation.getBlockZ();
        }
        return new ChestTarget("entity_container", "", order, entityMinTime,
                displayWorldId, displayX, displayY, displayZ);
    }

    private static String buildChestTargetKey(Integer entitySpawnRowId, boolean exact, int worldId,
            int blockX, int x, int x2, int y, int blockZ, int z, int z2) {
        if (entitySpawnRowId != null) {
            return "entity-container:" + entitySpawnRowId;
        }
        int qx1 = exact ? blockX : x;
        int qx2 = exact ? blockX : x2;
        int qz1 = exact ? blockZ : z;
        int qz2 = exact ? blockZ : z2;
        return "container:" + worldId + ":" + qx1 + ":" + y + ":" + qz1 + ":" + qx2 + ":" + qz2;
    }

    private static ExecutedChestPage executeChestPage(Statement statement, ChestQuerySpec spec,
            InspectorLookup.PageCursor seek) throws SQLException {
        InspectorLookup.PreparedPage pageQuery = buildContainerPageForSpec(
                spec, spec.entityMinTime(), null, spec.safePage(), spec.safeLimit(), seek);
        if (spec.type().isPostgreSQL() && seek == null) {
            ExecutedChestPage pgPage = executePostgresChestPage(statement, spec, pageQuery);
            if (pgPage != null) {
                return pgPage;
            }
        }
        FetchResult fullResult = fetchChestRows(statement, pageQuery, spec.safeLimit());
        return new ExecutedChestPage(pageQuery, fullResult.rows, fullResult.hasMore);
    }

    private static ExecutedChestPage executePostgresChestPage(Statement statement, ChestQuerySpec spec,
            InspectorLookup.PreparedPage defaultPageQuery) throws SQLException {
        if (spec.safePage() == 1) {
            InspectorLookup.SlicePage<ChestRow> slicePage = fetchPostgresChestPageOne(statement, spec);
            return new ExecutedChestPage(defaultPageQuery, slicePage.rows(), slicePage.hasMore());
        }
        for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(spec.time(), spec.existingMinTime(), false)) {
            InspectorLookup.PreparedPage probePage = buildContainerPageForSpec(
                    spec, Long.valueOf(probeTime), null, spec.safePage(), spec.safeLimit(), null);
            FetchResult probeResult = fetchChestRows(statement, probePage, spec.safeLimit());
            if (probeResult.hasMore) {
                return new ExecutedChestPage(probePage, probeResult.rows, true);
            }
        }
        return null;
    }

    private static InspectorLookup.SlicePage<ChestRow> fetchPostgresChestPageOne(Statement statement,
            ChestQuerySpec spec) throws SQLException {
        return InspectorLookup.fetchDisjointPageOne(
                spec.time(), spec.existingMinTime(), spec.safeLimit(), (minT, maxExcl, remaining) -> {
                    Long sliceMin = minT > 0L ? Long.valueOf(minT) : spec.entityMinTime();
                    Long sliceMax = maxExcl > 0L ? Long.valueOf(maxExcl) : null;
                    InspectorLookup.PreparedPage sliceQuery = buildContainerPageForSpec(
                            spec, sliceMin, sliceMax, 1, remaining, null);
                    FetchResult sliceRes = fetchChestRows(statement, sliceQuery, remaining);
                    return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                });
    }

    private static InspectorLookup.PreparedPage buildContainerPageForSpec(ChestQuerySpec spec,
            Long minTime, Long maxTimeExclusive, int page, int limit, InspectorLookup.PageCursor cursor) {
        return buildContainerPage(spec.baseTable(), spec.index(), spec.order(), spec.columns(), spec.resolveItemMeta(),
                spec.entitySpawnRowId(), minTime, maxTimeExclusive, spec.doubleChestUnion(), spec.exact(),
                spec.worldId(), spec.blockX(), spec.x(), spec.x2(), spec.y(), spec.blockZ(), spec.z(), spec.z2(),
                page, limit, spec.prefix(), spec.type(), cursor);
    }

    private static boolean appendChestRows(List<String> result, Statement statement, CommandSender commandSender,
            String command, ChestQuerySpec spec, List<ChestRow> fetchedRows) throws Exception {
        boolean found = false;
        UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
        for (ChestRow row : fetchedRows) {
            String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
            if (!found) {
                TeleportCommand.recordLookupCoordinate(
                        commandSender, spec.displayWorldId(), spec.displayX(), spec.displayY(), spec.displayZ());
                result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.CONTAINER_HEADER)
                        + Color.WHITE + " ----- " + ChatUtils.getCoordinates(
                                command, spec.displayWorldId(), spec.displayX(), spec.displayY(), spec.displayZ(), false, false));
                found = true;
            }
            appendFormattedChestRow(result, commandSender, command, spec, row, resultUser);
        }
        return found;
    }

    private static void appendFormattedChestRow(List<String> result, CommandSender commandSender, String command,
            ChestQuerySpec spec, ChestRow row, String resultUser) throws Exception {
        String itemTooltip = ItemUtils.getEnchantments(row.metadata, row.type, row.amount);
        RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(row.metadata, row.type, row.amount);
        Integer slot = resolveContainerSlot(containerItem);
        String dataText = resolveContainerDataText(containerItem, row.data);
        String timeAgo = ChatUtils.getTimeSince(row.time, spec.time(), true);
        boolean added = row.action != 0;
        String selector = added ? Selector.FIRST : Selector.SECOND;
        String tag = added ? Color.GREEN + "+" : Color.RED + "-";
        boolean rolledBack = row.rolledBack == 1 || row.rolledBack == 3;
        String rbFormat = rolledBack ? Color.STRIKETHROUGH : "";
        ChestTargetNames names = resolveChestTargetNames(row.type, row.data);
        String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, names.tooltipType(), slot, dataText, rolledBack);
        String coordinateInfo = resolveChestEntityOriginTooltip(spec, row);
        String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
        String targetComponent = LocalizedNames.formatMaterialComponent(names.targetIdentifier(), tooltip, true);
        result.add(timeAgo + " " + tag + " " + Phrase.build(Phrase.LOOKUP_CONTAINER,
                Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat,
                "x" + row.amount,
                Color.DARK_AQUA + rbFormat + targetComponent + coordinateInfo + Color.WHITE,
                selector));
        PluginChannelListener.getInstance().sendData(commandSender, row.time, Phrase.LOOKUP_CONTAINER, selector,
                resultUser, names.displayTarget(), row.amount, spec.displayX(), spec.displayY(), spec.displayZ(),
                spec.displayWorldId(), rbFormat, true, tag.contains("+"));
    }

    private static Integer resolveContainerSlot(RollbackUtil.ContainerItem containerItem) {
        if (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) {
            return Integer.valueOf(containerItem.slot());
        }
        return null;
    }

    private static String resolveContainerDataText(RollbackUtil.ContainerItem containerItem, int rawData) {
        String faceData = containerItem != null ? containerItem.faceData() : null;
        if (faceData != null && !faceData.isEmpty()) {
            return faceData;
        }
        return rawData != 0 ? Integer.toString(rawData) : null;
    }

    private static ChestTargetNames resolveChestTargetNames(int typeId, int data) {
        String rawTarget = MaterialUtils.getBlockDisplayName(typeId, data);
        if (!rawTarget.isEmpty() && !rawTarget.contains(":")) {
            rawTarget = "minecraft:" + rawTarget.toLowerCase(Locale.ROOT);
        }
        String storedBlockName = MaterialUtils.getBlockName(typeId);
        String rawTooltip = (storedBlockName != null && !storedBlockName.isEmpty()) ? storedBlockName : rawTarget;
        String tooltipType = ChatUtils.normalizeTooltipType(rawTooltip);
        String displayTarget = InspectorLookup.displayTarget(rawTarget);
        String targetIdentifier = hasKnownChestTooltipType(tooltipType) ? tooltipType : displayTarget;
        return new ChestTargetNames(displayTarget, tooltipType, targetIdentifier);
    }

    private static boolean hasKnownChestTooltipType(String tooltipType) {
        return tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType);
    }

    private static String resolveChestEntityOriginTooltip(ChestQuerySpec spec, ChestRow row) {
        if (spec.entitySpawnRowId() == null) {
            return "";
        }
        boolean moved = spec.displayWorldId() != row.worldId
                || spec.displayX() != row.x
                || spec.displayY() != row.y
                || spec.displayZ() != row.z;
        if (!moved) {
            return "";
        }
        return ChatUtils.getCoordinateTooltip(row.worldId, row.x, row.y, row.z,
                Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
    }

    private static InspectorLookup.PageCursor resolveLastChestCursor(List<ChestRow> fetchedRows, boolean hasMore) {
        if (!hasMore || fetchedRows.isEmpty()) {
            return null;
        }
        ChestRow last = fetchedRows.get(fetchedRows.size() - 1);
        return new InspectorLookup.PageCursor(last.time, last.id);
    }

    private static InspectorLookup.CountResolution resolveChestTotalCount(Statement statement, String name,
            ChestQuerySpec spec, ExecutedChestPage executedPage,
            InspectorLookup.PageCursor lastRowCursor) throws SQLException {
        return InspectorLookup.resolveTotalCount(
                statement, executedPage.pageQuery(), executedPage.rows().size(), executedPage.hasMore(),
                name, spec.targetKey(), spec.time(), spec.existingMinTime(), true, lastRowCursor,
                (minTime, maxTimeExclusive, capLimit, cursor) -> buildContainerCountSql(
                        spec.baseTable(), spec.index(), spec.entitySpawnRowId(),
                        minTime > 0L ? Long.valueOf(minTime) : null,
                        maxTimeExclusive > 0L ? Long.valueOf(maxTimeExclusive) : null,
                        spec.doubleChestUnion(), spec.exact(), spec.worldId(),
                        spec.blockX(), spec.x(), spec.x2(), spec.y(), spec.blockZ(), spec.z(), spec.z2(),
                        capLimit, cursor, spec.prefix(), spec.type()));
    }

    private static void appendChestFooterOrEmptyState(List<String> result, String command, boolean found,
            InspectorLookup.PreparedPage pageQuery, InspectorLookup.CountResolution countResolution,
            int safePage, int safeLimit) {
        long count = countResolution.count();
        if (found) {
            if (count > safeLimit) {
                int totalPages = InspectorLookup.totalPages(count, safeLimit);
                result.add(Color.WHITE + "-----");
                result.add(ChatUtils.getPageNavigation(command, safePage, totalPages,
                        InspectorLookup.isLowerBoundCount(countResolution)));
            }
            return;
        }
        if (pageQuery.end > count && count > 0) {
            result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                    + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND));
        }
        else {
            result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                    + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.SECOND));
        }
    }

    private static void publishChestInspectSession(String name, long inspectGeneration, ChestQuerySpec spec,
            InspectorLookup.PageCursor lastRowCursor) {
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        InspectSessionStore.InspectSession inspectSession = buildChestInspectSession(spec, updatedAt);
        String history = inspectSession.history();
        int safePage = spec.safePage();
        String targetKey = spec.targetKey();
        Integer entitySpawnRowId = spec.entitySpawnRowId();
        LookupThrottle.publish(name, () -> applyPublishedChestSession(
                name, inspectGeneration, inspectSession, targetKey, lastRowCursor, safePage, history, entitySpawnRowId));
    }

    private static InspectSessionStore.InspectSession buildChestInspectSession(ChestQuerySpec spec, long updatedAt) {
        if (spec.entitySpawnRowId() == null && !spec.exact()) {
            String history = spec.x() + "." + spec.y() + "." + spec.z() + "." + spec.worldId() + "."
                    + spec.x2() + "." + spec.y2() + "." + spec.z2() + "." + spec.safeLimit();
            return new InspectSessionStore.InspectSession(
                    1, spec.x(), spec.y(), spec.z(), spec.worldId(),
                    spec.x2(), spec.y2(), spec.z2(),
                    spec.safePage(), spec.safeLimit(), spec.entitySpawnRowId(), history, updatedAt);
        }
        String history = spec.displayX() + "." + spec.displayY() + "." + spec.displayZ() + "." + spec.displayWorldId() + "."
                + spec.displayX() + "." + spec.displayY() + "." + spec.displayZ() + "." + spec.safeLimit();
        return new InspectSessionStore.InspectSession(
                1, spec.displayX(), spec.displayY(), spec.displayZ(), spec.displayWorldId(),
                spec.displayX(), spec.displayY(), spec.displayZ(),
                spec.safePage(), spec.safeLimit(), spec.entitySpawnRowId(), history, updatedAt);
    }

    private static void applyPublishedChestSession(String name, long inspectGeneration,
            InspectSessionStore.InspectSession inspectSession, String targetKey,
            InspectorLookup.PageCursor lastRowCursor, int safePage, String history, Integer entitySpawnRowId) {
        if (!ConfigHandler.inspectSessionStore().putIfCurrent(
                inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
            return;
        }
        ConfigHandler.lookupType.put(name, 1);
        ConfigHandler.lookupPage.put(name, safePage);
        ConfigHandler.lookupCommand.put(name, history);
        if (entitySpawnRowId != null) {
            ConfigHandler.lookupEntityContainer.put(name, entitySpawnRowId);
        }
        else {
            ConfigHandler.lookupEntityContainer.remove(name);
        }
    }

    public static LookupRaw.BoundSql buildEntityContainerWhere(int entitySpawnRowId, Long minTime) {
        return buildEntityContainerWhere(entitySpawnRowId, minTime, null);
    }

    public static LookupRaw.BoundSql buildEntityContainerWhere(int entitySpawnRowId, Long minTime, Long maxTimeExclusive) {
        LookupRaw.SqlBuilder entityWhere = new LookupRaw.SqlBuilder();
        entityWhere.append("entity_spawn_rowid = ?").addInt(entitySpawnRowId);
        appendTimeBounds(entityWhere, minTime, maxTimeExclusive);
        return entityWhere.build();
    }

    /**
     * Builds a 2-arm {@code UNION ALL} page query for double-chest lookups on PostgreSQL/TimescaleDB.
     * Each arm uses exact equality on {@code (wid, x, z, y, grid_x, grid_z)} with per-arm
     * {@code ORDER BY time DESC, rowid DESC LIMIT (offset + limit + 1)}, enabling sort-free top-N index scans
     * and exact Hypercore {@code segmentby} matching even across 128-block grid boundaries.
     */
    public static InspectorLookup.PreparedPage buildDoubleChestPage(String baseTable, int worldId,
            int x1, int x2, int y, int z1, int z2, Long minTime, String columns, String order,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        return buildDoubleChestPage(baseTable, worldId, x1, x2, y, z1, z2, minTime, null, columns, order, page, limit, prefix, type);
    }

    public static InspectorLookup.PreparedPage buildDoubleChestPage(String baseTable, int worldId,
            int x1, int x2, int y, int z1, int z2, Long minTime, Long maxTimeExclusive, String columns, String order,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        return buildDoubleChestPage(baseTable, worldId, x1, x2, y, z1, z2, minTime, maxTimeExclusive, columns, order,
                page, limit, prefix, type, null);
    }

    static InspectorLookup.PreparedPage buildDoubleChestPage(String baseTable, int worldId,
            int x1, int x2, int y, int z1, int z2, Long minTime, Long maxTimeExclusive, String columns, String order,
            int page, int limit, TablePrefix prefix, DatabaseType type, InspectorLookup.PageCursor cursor) {
        LookupRaw.BoundSql arm1 = buildSpatialWhere(baseTable, worldId, x1, x1, y, z1, z1, true, minTime, maxTimeExclusive, type);
        LookupRaw.BoundSql arm2 = buildSpatialWhere(baseTable, worldId, x2, x2, y, z2, z2, true, minTime, maxTimeExclusive, type);
        return InspectorLookup.buildUnionPage(baseTable, new LookupRaw.BoundSql[] { arm1, arm2 },
                columns, order, true, type != null && type.isPostgreSQL(), page, limit, prefix, type, cursor);
    }

    /**
     * Builds the container spatial WHERE clause with exact equality on single axes and
     * TimescaleDB Hypercore {@code grid_x}/{@code grid_z} equality pushdown (falling back to
     * {@code BETWEEN} only when a double chest straddles a 128-block grid boundary).
     */
    public static LookupRaw.BoundSql buildSpatialWhere(String baseTable, int worldId, int x, int x2, int y,
            int z, int z2, boolean exact, DatabaseType type) {
        return buildSpatialWhere(baseTable, worldId, x, x2, y, z, z2, exact, null, type);
    }

    public static LookupRaw.BoundSql buildSpatialWhere(String baseTable, int worldId, int x, int x2, int y,
            int z, int z2, boolean exact, Long minTime, DatabaseType type) {
        return buildSpatialWhere(baseTable, worldId, x, x2, y, z, z2, exact, minTime, null, type);
    }

    public static LookupRaw.BoundSql buildSpatialWhere(String baseTable, int worldId, int x, int x2, int y,
            int z, int z2, boolean exact, Long minTime, Long maxTimeExclusive, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ?").addInt(worldId);
        appendAxisPredicate(where, "x", x, x2, exact);
        appendAxisPredicate(where, "z", z, z2, exact);
        where.append(" AND y = ?").addInt(y);

        if (LookupRaw.supportsGridPruning(type, baseTable)) {
            appendGridAxisPredicate(where, "grid_x", x, x2, exact);
            appendGridAxisPredicate(where, "grid_z", z, z2, exact);
        }
        appendTimeBounds(where, minTime, maxTimeExclusive);
        return where.build();
    }

    private static void appendAxisPredicate(LookupRaw.SqlBuilder where, String column, int v1, int v2, boolean exact) {
        if (exact || v1 == v2) {
            where.append(" AND ").append(column).append(" = ?").addInt(v1);
        }
        else {
            where.append(" AND ").append(column).append(" IN (?, ?)").addInt(v1).addInt(v2);
        }
    }

    private static void appendGridAxisPredicate(LookupRaw.SqlBuilder where, String column, int v1, int v2, boolean exact) {
        int minGrid = exact ? (v1 >> 7) : (Math.min(v1, v2) >> 7);
        int maxGrid = exact ? (v1 >> 7) : (Math.max(v1, v2) >> 7);
        if (minGrid == maxGrid) {
            where.append(" AND ").append(column).append(" = ?").addInt(minGrid);
        }
        else {
            where.append(" AND ").append(column).append(" BETWEEN ? AND ?").addInt(minGrid).addInt(maxGrid);
        }
    }

    private static void appendTimeBounds(LookupRaw.SqlBuilder where, Long minTime, Long maxTimeExclusive) {
        if (minTime != null && minTime.longValue() > 0L) {
            where.append(" AND time >= ?").addLong(minTime.longValue());
        }
        if (maxTimeExclusive != null && maxTimeExclusive.longValue() > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive.longValue());
        }
    }

    public static LookupRaw.BoundSql buildContainerCountSql(String baseTable, String index, Integer entitySpawnRowId,
            Long minTime, Long maxTimeExclusive, boolean doubleChestUnion, boolean exact, int worldId,
            int blockX, int x, int x2, int y, int blockZ, int z, int z2, int capLimit,
            TablePrefix prefix, DatabaseType type) {
        return buildContainerCountSql(baseTable, index, entitySpawnRowId, minTime, maxTimeExclusive, doubleChestUnion, exact,
                worldId, blockX, x, x2, y, blockZ, z, z2, capLimit, null, prefix, type);
    }

    public static LookupRaw.BoundSql buildContainerCountSql(String baseTable, String index, Integer entitySpawnRowId,
            Long minTime, Long maxTimeExclusive, boolean doubleChestUnion, boolean exact, int worldId,
            int blockX, int x, int x2, int y, int blockZ, int z, int z2, int capLimit,
            InspectorLookup.PageCursor cursor, TablePrefix prefix, DatabaseType type) {
        if (doubleChestUnion) {
            LookupRaw.BoundSql arm1 = buildSpatialWhere(baseTable, worldId, x, x, y, z, z, true, minTime, maxTimeExclusive, type);
            LookupRaw.BoundSql arm2 = buildSpatialWhere(baseTable, worldId, x2, x2, y, z2, z2, true, minTime, maxTimeExclusive, type);
            return InspectorLookup.buildUnionCountSql(baseTable, new LookupRaw.BoundSql[] { arm1, arm2 }, capLimit, cursor, prefix, type);
        }
        LookupRaw.BoundSql where;
        if (entitySpawnRowId != null) {
            where = buildEntityContainerWhere(entitySpawnRowId.intValue(), minTime, maxTimeExclusive);
        }
        else if (exact) {
            where = buildSpatialWhere(baseTable, worldId, blockX, blockX, y, blockZ, blockZ, true, minTime, maxTimeExclusive, type);
        }
        else {
            where = buildSpatialWhere(baseTable, worldId, x, x2, y, z, z2, false, minTime, maxTimeExclusive, type);
        }
        return InspectorLookup.buildCountSql(baseTable, index, where, capLimit, cursor, prefix, type);
    }

    private static InspectorLookup.PreparedPage buildContainerPage(String baseTable, String index, String order,
            String columns, boolean resolveItemMeta, Integer entitySpawnRowId, Long minTime, Long maxTimeExclusive,
            boolean doubleChestUnion, boolean exact, int worldId, int blockX, int x, int x2, int y,
            int blockZ, int z, int z2, int safePage, int safeLimit, TablePrefix prefix, DatabaseType type,
            InspectorLookup.PageCursor cursor) {
        if (doubleChestUnion) {
            return buildDoubleChestPage(baseTable, worldId, x, x2, y, z, z2, minTime, maxTimeExclusive, columns, order, safePage, safeLimit, prefix, type, cursor);
        }
        LookupRaw.BoundSql where;
        if (entitySpawnRowId != null) {
            where = buildEntityContainerWhere(entitySpawnRowId.intValue(), minTime, maxTimeExclusive);
        }
        else if (exact) {
            where = buildSpatialWhere(baseTable, worldId, blockX, blockX, y, blockZ, blockZ, true, minTime, maxTimeExclusive, type);
        }
        else {
            where = buildSpatialWhere(baseTable, worldId, x, x2, y, z, z2, false, minTime, maxTimeExclusive, type);
        }
        return InspectorLookup.buildPage(baseTable, index, where, columns, order, true, resolveItemMeta, safePage, safeLimit, -1, prefix, type, cursor);
    }

    private static FetchResult fetchChestRows(Statement statement, InspectorLookup.PreparedPage pageQuery, int safeLimit) throws SQLException {
        List<ChestRow> rows = new ArrayList<>(safeLimit);
        boolean hasMore = false;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            while (results.next()) {
                if (rows.size() >= safeLimit) {
                    hasMore = true;
                    break;
                }
                rows.add(new ChestRow(
                        results.getLong("id"),
                        results.getInt("user"),
                        results.getInt("action"),
                        results.getInt("type"),
                        results.getInt("data"),
                        results.getLong("time"),
                        results.getInt("amount"),
                        InspectorLookup.readRolledBack(results, pageQuery),
                        results.getInt("wid"),
                        results.getInt("x"),
                        results.getInt("y"),
                        results.getInt("z"),
                        DatabaseUtils.getBytes(results, "metadata")));
            }
        }
        return new FetchResult(rows, hasMore);
    }

    private static final class ChestRow {
        private final long id;
        private final int userId;
        private final int action;
        private final int type;
        private final int data;
        private final long time;
        private final int amount;
        private final int rolledBack;
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;
        private final byte[] metadata;

        private ChestRow(long id, int userId, int action, int type, int data, long time, int amount, int rolledBack,
                int worldId, int x, int y, int z, byte[] metadata) {
            this.id = id;
            this.userId = userId;
            this.action = action;
            this.type = type;
            this.data = data;
            this.time = time;
            this.amount = amount;
            this.rolledBack = rolledBack;
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
            this.metadata = metadata;
        }
    }

    private static final class FetchResult {
        private final List<ChestRow> rows;
        private final boolean hasMore;

        private FetchResult(List<ChestRow> rows, boolean hasMore) {
            this.rows = rows;
            this.hasMore = hasMore;
        }
    }
}
