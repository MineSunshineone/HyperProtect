package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.bukkit.block.BlockState;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.utility.BlockTypeUtils;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

import top.minesunshineone.hyperprotect.lookup.EntityHistory;

public class BlockLookup {

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, null);
    }

    public static String performEntityLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int page, int limit, UUID entityUuid) throws SQLException {
        return performEntityLookup(command, statement, block, commandSender, page, limit, entityUuid, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performEntityLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int page, int limit, UUID entityUuid, long inspectGeneration) throws SQLException {
        Integer entitySpawnRowId = EntitySpawnStatement.findRowIdByUuid(statement.getConnection(), entityUuid);
        if (entitySpawnRowId == null) {
            String name = ConfigHandler.sessionIdentity(commandSender);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().removeIfCurrent(inspectGeneration, name)) {
                    return;
                }
                if (!Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name))) {
                    ConfigHandler.lookupType.remove(name);
                }
                ConfigHandler.lookupCommand.remove(name);
                ConfigHandler.lookupPage.remove(name);
            });
            return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FIRST);
        }
        return performLookup(command, statement, block, commandSender, 0, page, limit, entitySpawnRowId, inspectGeneration);
    }

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId, long inspectGeneration) {
        if (block == null || block.getWorld() == null) {
            return "";
        }
        int worldId = WorldUtils.getWorldId(block.getWorld().getName());
        String blockName = block.getType().name().toLowerCase(Locale.ROOT);
        return performCoordinateLookup(command, statement, worldId, block.getX(), block.getY(), block.getZ(), blockName,
                commandSender, offset, page, limit, entitySpawnRowId, inspectGeneration);
    }

    /**
     * Folia-safe coordinate-only block lookup that never touches {@code World.getBlockAt().getState()}.
     */
    public static String performCoordinateLookup(String command, Statement statement, int worldId, int x, int y, int z,
            String blockName, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId, long inspectGeneration) {
        String resultText = "";

        try {
            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);

            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            boolean found = false;
            long time = (System.currentTimeMillis() / 1000L);
            long checkTime = offset > 0 ? time - offset : 0L;

            LookupRaw.BoundSql where = null;
            String index = "";
            int maxFetchRows = -1;
            long[] entityRowIds = null;
            if (entitySpawnRowId == null) {
                index = WorldUtils.getWidIndex("block");
            }
            else {
                var target = EntityHistory.resolve(statement, entitySpawnRowId, checkTime, type);
                entityRowIds = target.rowIds();
                where = buildEntityBlockWhere(target.rowIds(), target.minTime(), target.maxTime(),
                        target.worldIds(), target.gridXs(), target.gridZs(), type);
                if (safePage == 1) {
                    maxFetchRows = Math.max(1, target.rowIds().length);
                }
            }

            String columns = "rowid as id,time," + type.getUserColumn() + ",action,type,data,rolled_back"
                    + (entitySpawnRowId == null ? "" : ",wid,x,y,z");
            String order = InspectorLookup.descendingEventOrder(type);

            String name = ConfigHandler.sessionIdentity(commandSender);
            TablePrefix prefix = TablePrefix.current();
            String targetKey = entitySpawnRowId != null
                    ? ("block-entity:" + entitySpawnRowId + ":" + offset)
                    : ("block:" + worldId + ":" + x + ":" + y + ":" + z + ":" + offset);
            InspectorLookup.PageCursor seek = InspectorLookup.resume(name, inspectGeneration, targetKey, safePage, safeLimit, type);
            InspectorLookup.PreparedPage pageQuery = null;
            List<BlockRow> fetchedRows = null;
            boolean hasMore = false;
            int[] placedTypes = null;

            if (entitySpawnRowId == null) {
                placedTypes = placedEntityTypeIds();
                where = buildBlockWhere(worldId, x, y, z, checkTime, placedTypes, type);
                pageQuery = InspectorLookup.buildPage("block", index, where,
                        columns, order, true, false, safePage, safeLimit, -1, prefix, type, seek);
                if (type.isPostgreSQL() && seek == null) {
                    if (safePage == 1) {
                        int[] finalPlaced = placedTypes;
                        String finalIndex = index;
                        InspectorLookup.SlicePage<BlockRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                                time, checkTime, safeLimit, (minT, maxExcl, remaining) -> {
                                    LookupRaw.BoundSql sliceWhere = buildBlockWhere(worldId, x, y, z, minT, maxExcl, finalPlaced, type);
                                    InspectorLookup.PreparedPage sliceQuery = InspectorLookup.preparePage("block", finalIndex, sliceWhere,
                                            columns, order, true, false, -1, 1, remaining);
                                    FetchResult sliceRes = fetchBlockRows(statement, sliceQuery, remaining, false);
                                    return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                                });
                        fetchedRows = slicePage.rows();
                        hasMore = slicePage.hasMore();
                    }
                    else {
                        for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(time, checkTime, false)) {
                            LookupRaw.BoundSql probeWhere = buildBlockWhere(worldId, x, y, z, probeTime, placedTypes, type);
                            InspectorLookup.PreparedPage probePage = InspectorLookup.preparePage("block", index, probeWhere,
                                    columns, order, true, false, -1, safePage, safeLimit);
                            FetchResult probeResult = fetchBlockRows(statement, probePage, safeLimit, false);
                            if (probeResult.hasMore) {
                                pageQuery = probePage;
                                fetchedRows = probeResult.rows;
                                hasMore = true;
                                break;
                            }
                        }
                    }
                }
            }
            else {
                pageQuery = InspectorLookup.buildPage("block", index, where,
                        columns, order, true, false, safePage, safeLimit, maxFetchRows, prefix, type, seek);
            }

            if (fetchedRows == null) {
                if (entitySpawnRowId != null && entityRowIds != null && entityRowIds.length == 1 && entityRowIds[0] == 0L) {
                    fetchedRows = List.of();
                    hasMore = false;
                }
                else {
                    FetchResult fullResult = fetchBlockRows(statement, pageQuery, safeLimit, entitySpawnRowId != null);
                    fetchedRows = fullResult.rows;
                    hasMore = fullResult.hasMore;
                }
            }

            StringBuilder resultTextBuilder = new StringBuilder();
            int rowsRead = fetchedRows.size();
            UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
            for (BlockRow row : fetchedRows) {
                String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
                String timeAgo = ChatUtils.getTimeSince(row.time, time, true);

                if (!found) {
                    TeleportCommand.recordLookupCoordinate(commandSender, worldId, x, y, z);
                    resultTextBuilder = new StringBuilder(Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "----- " + ChatUtils.getCoordinates(command, worldId, x, y, z, false, false) + "\n");
                }
                found = true;

                Phrase phrase = Phrase.LOOKUP_BLOCK;
                String selector = Selector.FIRST;
                String tag = Color.WHITE + "-";
                if (row.action == LookupActions.ENTITY_SPAWN) {
                    phrase = EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(row.type)) ? Phrase.LOOKUP_BLOCK : Phrase.LOOKUP_ENTITY_SPAWN;
                    selector = Selector.FIRST;
                    tag = Color.GREEN + "+";
                }
                else if (row.action == LookupActions.ENTITY_KILL && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(row.type))) {
                    phrase = Phrase.LOOKUP_BLOCK;
                    selector = Selector.SECOND;
                    tag = Color.RED + "-";
                }
                else if (row.action == LookupActions.INTERACTION || row.action == LookupActions.ENTITY_KILL) {
                    phrase = Phrase.LOOKUP_INTERACTION;
                    selector = (row.action != LookupActions.ENTITY_KILL ? Selector.FIRST : Selector.SECOND);
                    tag = (row.action != LookupActions.ENTITY_KILL ? Color.WHITE + "-" : Color.RED + "-");
                }
                else {
                    phrase = Phrase.LOOKUP_BLOCK;
                    selector = (row.action != LookupActions.BLOCK_BREAK ? Selector.FIRST : Selector.SECOND);
                    tag = (row.action != LookupActions.BLOCK_BREAK ? Color.GREEN + "+" : Color.RED + "-");
                }

                String rbFormat = "";
                if (row.rolledBack == 1 || row.rolledBack == 3) {
                    rbFormat = Color.STRIKETHROUGH;
                }

                String target;
                String tooltipType;
                boolean entityRow = row.action == LookupActions.ENTITY_KILL || row.action == LookupActions.ENTITY_SPAWN;
                if (entityRow) {
                    target = EntityInteractionLookup.entityName(row.type);
                    tooltipType = EntityInteractionLookup.entityTooltipType(row.type);
                }
                else {
                    target = MaterialUtils.getBlockDisplayName(row.type, row.data);
                    if (target.length() > 0 && !target.contains(":")) {
                        target = "minecraft:" + target.toLowerCase(Locale.ROOT);
                    }
                    String storedBlockName = MaterialUtils.getBlockName(row.type);
                    tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : target);
                }

                target = InspectorLookup.displayTarget(target);
                String dataText = (!entityRow && row.data > 0) ? Integer.toString(row.data) : null;
                String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, rbFormat.length() > 0);

                String coordinateInfo = "";
                if (entitySpawnRowId != null) {
                    if (row.originWorldId != worldId || row.originX != x || row.originY != y || row.originZ != z) {
                        coordinateInfo = ChatUtils.getCoordinateTooltip(row.originWorldId, row.originX, row.originY, row.originZ, Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
                    }
                }
                String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                String targetComponent = entityRow
                        ? LocalizedNames.formatEntityComponent(targetIdentifier, tooltip)
                        : LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
                resultTextBuilder.append(timeAgo + " " + tag + " ")
                        .append(Phrase.build(phrase, Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat, Color.DARK_AQUA + rbFormat + targetComponent + Color.WHITE + coordinateInfo, selector))
                        .append("\n");
                PluginChannelListener.getInstance().sendData(commandSender, row.time, phrase, selector, resultUser, target, -1, x, y, z, worldId, rbFormat, false, tag.contains("+"));
            }

            final String countIndex = index;
            final LookupRaw.BoundSql entityWhere = where;
            final int[] finalPlacedTypes = placedTypes;
            InspectorLookup.PageCursor lastRowCursor = (hasMore && rowsRead > 0)
                    ? new InspectorLookup.PageCursor(fetchedRows.get(rowsRead - 1).time, fetchedRows.get(rowsRead - 1).id)
                    : null;
            InspectorLookup.CursorCountSliceQueryBuilder countSliceBuilder = entitySpawnRowId != null
                    ? (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql("block", countIndex, entityWhere, capLimit, cursor, prefix, type)
                    : (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql("block", countIndex,
                            buildBlockWhere(worldId, x, y, z, minTime, maxTimeExclusive, finalPlacedTypes, type), capLimit, cursor, prefix, type);
            InspectorLookup.CountResolution countResolution = InspectorLookup.resolveTotalCount(
                    statement, pageQuery, rowsRead, hasMore, name, targetKey, time, checkTime, entitySpawnRowId == null, lastRowCursor, countSliceBuilder);
            long count = countResolution.count();
            resultText = resultTextBuilder.toString();
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    String pageInfo = Color.WHITE + "-----\n";
                    pageInfo = pageInfo + ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(countResolution)) + "\n";
                    resultText = resultText + pageInfo;
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND);
                }
                else {
                    resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FIRST);
                    if (entitySpawnRowId == null && blockName != null && !blockName.isEmpty() && !BlockTypeUtils.isAir(blockName)) {
                        resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA, Color.ITALIC + LocalizedNames.formatMaterialPlain(blockName) + Color.WHITE) + "\n";
                    }
                }
            }

            String history = x + "." + y + "." + z + "." + worldId + ".0." + safeLimit + (entitySpawnRowId == null ? "" : "." + entitySpawnRowId);
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(2, x, y, z, worldId, x, y, z, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
                    return;
                }
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupType.put(name, 2);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
        return resultText;
    }

    public static LookupRaw.BoundSql buildBlockWhere(int worldId, int x, int y, int z, long checkTime,
            int[] placedEntityTypes, DatabaseType type) {
        return buildBlockWhere(worldId, x, y, z, checkTime, 0L, placedEntityTypes, type);
    }

    public static LookupRaw.BoundSql buildBlockWhere(int worldId, int x, int y, int z, long checkTime,
            long maxTimeExclusive, int[] placedEntityTypes, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ? AND x = ? AND z = ? AND y = ?").addInt(worldId).addInt(x).addInt(z).addInt(y);
        if (LookupRaw.supportsGridPruning(type, "block")) {
            where.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
        }
        if (placedEntityTypes != null && placedEntityTypes.length > 0) {
            where.append(" AND ");
            where.appendIntList("action", new int[] {
                    LookupActions.BLOCK_BREAK,
                    LookupActions.BLOCK_PLACE,
                    LookupActions.ENTITY_KILL,
                    LookupActions.ENTITY_SPAWN
            }, false, type);
            where.append(" AND (action <> ? OR ").addInt(LookupActions.ENTITY_KILL);
            where.appendIntList("type", placedEntityTypes, false, type);
            where.append(") AND time >= ?").addLong(checkTime);
        }
        else {
            where.append(" AND ");
            where.appendIntList("action", new int[] {
                    LookupActions.BLOCK_BREAK,
                    LookupActions.BLOCK_PLACE,
                    LookupActions.ENTITY_SPAWN
            }, false, type);
            where.append(" AND time >= ?").addLong(checkTime);
        }
        if (maxTimeExclusive > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive);
        }
        return where.build();
    }

    public static LookupRaw.BoundSql buildEntityBlockWhere(long[] rowIds, long checkTime, DatabaseType type) {
        return buildEntityBlockWhere(rowIds, checkTime, null, null, null, null, type);
    }

    public static LookupRaw.BoundSql buildEntityBlockWhere(long[] rowIds, long minTime, Long maxTime,
            int[] worldIds, int[] gridXs, int[] gridZs, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.appendLongList("rowid", rowIds, false, type);
        if (worldIds != null && worldIds.length > 0) {
            where.append(" AND ");
            where.appendIntList("wid", worldIds, false, type);
        }
        if (LookupRaw.supportsGridPruning(type, "block")) {
            if (gridXs != null && gridXs.length > 0) {
                where.append(" AND ");
                where.appendIntList("grid_x", gridXs, false, type);
            }
            if (gridZs != null && gridZs.length > 0) {
                where.append(" AND ");
                where.appendIntList("grid_z", gridZs, false, type);
            }
        }
        where.append(" AND ");
        where.appendIntList("action", new int[] { LookupActions.ENTITY_SPAWN, LookupActions.ENTITY_KILL }, false, type);
        if (maxTime != null && maxTime.longValue() >= minTime) {
            where.append(" AND time BETWEEN ? AND ?").addLong(minTime).addLong(maxTime.longValue());
        }
        else {
            where.append(" AND time >= ?").addLong(minTime);
        }
        return where.build();
    }

    public static LookupRaw.BoundSql buildEntityKillBlockLookupSql(TablePrefix prefix, DatabaseType type,
            long killRowId, long minTime, Long maxTime, long minRowId, Integer worldId, Integer blockX, Integer blockZ) {
        LookupRaw.SqlBuilder sql = new LookupRaw.SqlBuilder();
        sql.append("SELECT rowid AS id FROM ").append(prefix.table("block")).append(" WHERE ");
        if (worldId != null && blockX != null && blockZ != null) {
            sql.append("wid = ? AND ").addInt(worldId.intValue());
            if (LookupRaw.supportsGridPruning(type, "block")) {
                sql.append("grid_x = ? AND grid_z = ? AND ").addInt(blockX.intValue() >> 7).addInt(blockZ.intValue() >> 7);
            }
        }
        sql.append("action = ? AND data = ?").addInt(LookupActions.ENTITY_KILL).addLong(killRowId);
        if (maxTime != null) {
            sql.append(" AND time BETWEEN ? AND ?").addLong(minTime).addLong(maxTime.longValue());
        }
        else {
            sql.append(" AND time >= ?").addLong(minTime);
        }
        if (minRowId > 0L) {
            sql.append(" AND rowid > ?").addLong(minRowId);
        }
        sql.append(" ORDER BY ").append(InspectorLookup.descendingEventOrder(type)).append(" LIMIT 1");
        return sql.build();
    }

    private static FetchResult fetchBlockRows(Statement statement, InspectorLookup.PreparedPage pageQuery,
            int safeLimit, boolean includeOrigin) throws SQLException {
        List<BlockRow> rows = new ArrayList<>(safeLimit);
        boolean hasMore = false;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            while (results.next()) {
                if (rows.size() >= safeLimit) {
                    hasMore = true;
                    break;
                }
                int originWid = includeOrigin ? results.getInt("wid") : 0;
                int originX = includeOrigin ? results.getInt("x") : 0;
                int originY = includeOrigin ? results.getInt("y") : 0;
                int originZ = includeOrigin ? results.getInt("z") : 0;
                rows.add(new BlockRow(
                        results.getLong("id"),
                        results.getInt("user"),
                        results.getInt("action"),
                        results.getInt("type"),
                        results.getInt("data"),
                        results.getLong("time"),
                        InspectorLookup.readRolledBack(results, pageQuery),
                        originWid, originX, originY, originZ));
            }
        }
        return new FetchResult(rows, hasMore);
    }

    private static final class BlockRow {
        private final long id;
        private final int userId;
        private final int action;
        private final int type;
        private final int data;
        private final long time;
        private final int rolledBack;
        private final int originWorldId;
        private final int originX;
        private final int originY;
        private final int originZ;

        private BlockRow(long id, int userId, int action, int type, int data, long time, int rolledBack,
                int originWorldId, int originX, int originY, int originZ) {
            this.id = id;
            this.userId = userId;
            this.action = action;
            this.type = type;
            this.data = data;
            this.time = time;
            this.rolledBack = rolledBack;
            this.originWorldId = originWorldId;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
        }
    }

    private static final class FetchResult {
        private final List<BlockRow> rows;
        private final boolean hasMore;

        private FetchResult(List<BlockRow> rows, boolean hasMore) {
            this.rows = rows;
            this.hasMore = hasMore;
        }
    }

    private static int[] placedEntityTypeIds() {
        Set<Integer> ids = EntitySpawnTracking.getPlacedEntityTypeIds();
        if (ids.isEmpty()) {
            return new int[] { 0 };
        }
        int[] result = new int[ids.size()];
        int index = 0;
        for (Integer id : ids) {
            result[index++] = id.intValue();
        }
        return result;
    }
}
