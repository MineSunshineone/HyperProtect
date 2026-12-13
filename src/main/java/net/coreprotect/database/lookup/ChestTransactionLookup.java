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
        if (entitySpawnRowId == null) {
            LookupThrottle.publish(name, () -> {
                if (ConfigHandler.inspectSessionStore().isCurrentGeneration(inspectGeneration)) {
                    ConfigHandler.lookupEntityContainer.remove(name);
                }
            });
        }

        try {
            if (l == null || l.getWorld() == null) {
                return result;
            }

            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            boolean found = false;
            int x = (int) Math.floor(l.getX());
            int y = (int) Math.floor(l.getY());
            int z = (int) Math.floor(l.getZ());
            int x2 = (int) Math.ceil(l.getX());
            int y2 = (int) Math.ceil(l.getY());
            int z2 = (int) Math.ceil(l.getZ());
            long time = (System.currentTimeMillis() / 1000L);
            int worldId = WorldUtils.getWorldId(l.getWorld().getName());
            int displayWorldId = worldId;
            int displayX = l.getBlockX();
            int displayY = l.getBlockY();
            int displayZ = l.getBlockZ();

            String baseTable = "container";
            String index = WorldUtils.getWidIndex("container");
            String order = InspectorLookup.descendingEventOrder(type);
            boolean resolveItemMeta = type.isPostgreSQL();
            String columns = resolveItemMeta
                    ? "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,meta_id,metadata as raw_metadata,rolled_back"
                    : "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,metadata,rolled_back";
            TablePrefix prefix = TablePrefix.current();

            Long entityMinTime = null;
            if (entitySpawnRowId != null) {
                baseTable = "entity_container";
                index = "";
                order = type.isPostgreSQL() ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : "time DESC,rowid DESC";

                EntitySpawnRecord record = EntitySpawnStatement.loadLocationRecords(statement.getConnection(), Collections.singleton(entitySpawnRowId)).get(entitySpawnRowId);
                if (record != null) {
                    if (record.getSpawnTime() > 0L) {
                        entityMinTime = Long.valueOf(Math.max(0L, record.getSpawnTime() - 60L));
                    }
                    displayWorldId = record.getWorldId();
                    displayX = (int) Math.floor(record.getX());
                    displayY = (int) Math.floor(record.getY());
                    displayZ = (int) Math.floor(record.getZ());
                    Map<UUID, Location> loadedLocations = EntitySpawnTracking.findLoadedLocations(Collections.singleton(record.getUuid()));
                    Location loadedLocation = loadedLocations.get(record.getUuid());
                    if (loadedLocation != null && loadedLocation.getWorld() != null) {
                        displayWorldId = WorldUtils.getWorldId(loadedLocation.getWorld().getName());
                        displayX = loadedLocation.getBlockX();
                        displayY = loadedLocation.getBlockY();
                        displayZ = loadedLocation.getBlockZ();
                    }
                }
            }

            long existingMinTime = entityMinTime != null ? entityMinTime.longValue() : 0L;
            boolean doubleChestUnion = entitySpawnRowId == null && type.isPostgreSQL() && !exact && ((x != x2) ^ (z != z2));
            final int blockX = l.getBlockX();
            final int blockZ = l.getBlockZ();
            String targetKey;
            if (entitySpawnRowId != null) {
                targetKey = "entity-container:" + entitySpawnRowId;
            }
            else {
                int qx1 = exact ? blockX : x;
                int qx2 = exact ? blockX : x2;
                int qz1 = exact ? blockZ : z;
                int qz2 = exact ? blockZ : z2;
                targetKey = "container:" + worldId + ":" + qx1 + ":" + y + ":" + qz1 + ":" + qx2 + ":" + qz2;
            }
            InspectorLookup.PageCursor seek = InspectorLookup.resume(name, inspectGeneration, targetKey, safePage, safeLimit, type);
            InspectorLookup.PreparedPage pageQuery = null;
            List<ChestRow> fetchedRows = null;
            boolean hasMore = false;

            pageQuery = buildContainerPage(baseTable, index, order, columns, resolveItemMeta,
                    entitySpawnRowId, entityMinTime, null, doubleChestUnion, exact,
                    worldId, l.getBlockX(), x, x2, y, l.getBlockZ(), z, z2,
                    safePage, safeLimit, prefix, type, seek);
            if (type.isPostgreSQL() && seek == null) {
                if (safePage == 1) {
                    String finalBaseTable = baseTable;
                    String finalIndex = index;
                    String finalOrder = order;
                    String finalColumns = columns;
                    boolean finalResolveItemMeta = resolveItemMeta;
                    boolean finalExact = exact;
                    Long finalEntityMinTime = entityMinTime;
                    int finalX = x;
                    int finalX2 = x2;
                    int finalZ = z;
                    int finalZ2 = z2;
                    InspectorLookup.SlicePage<ChestRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                            time, existingMinTime, safeLimit, (minT, maxExcl, remaining) -> {
                                Long sliceMin = minT > 0L ? Long.valueOf(minT) : finalEntityMinTime;
                                Long sliceMax = maxExcl > 0L ? Long.valueOf(maxExcl) : null;
                                InspectorLookup.PreparedPage sliceQuery = buildContainerPage(finalBaseTable, finalIndex, finalOrder, finalColumns, finalResolveItemMeta,
                                        entitySpawnRowId, sliceMin, sliceMax, doubleChestUnion, finalExact,
                                        worldId, l.getBlockX(), finalX, finalX2, y, l.getBlockZ(), finalZ, finalZ2,
                                        1, remaining, prefix, type, null);
                                FetchResult sliceRes = fetchChestRows(statement, sliceQuery, remaining);
                                return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                            });
                    fetchedRows = slicePage.rows();
                    hasMore = slicePage.hasMore();
                }
                else {
                    for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(time, existingMinTime, false)) {
                        InspectorLookup.PreparedPage probePage = buildContainerPage(baseTable, index, order, columns, resolveItemMeta,
                                entitySpawnRowId, Long.valueOf(probeTime), null, doubleChestUnion, exact,
                                worldId, l.getBlockX(), x, x2, y, l.getBlockZ(), z, z2,
                                safePage, safeLimit, prefix, type, null);
                        FetchResult probeResult = fetchChestRows(statement, probePage, safeLimit);
                        if (probeResult.hasMore) {
                            pageQuery = probePage;
                            fetchedRows = probeResult.rows;
                            hasMore = true;
                            break;
                        }
                    }
                }
            }

            if (fetchedRows == null) {
                FetchResult fullResult = fetchChestRows(statement, pageQuery, safeLimit);
                fetchedRows = fullResult.rows;
                hasMore = fullResult.hasMore;
            }

            int rowsRead = fetchedRows.size();
            UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
            for (ChestRow row : fetchedRows) {
                String itemTooltip = ItemUtils.getEnchantments(row.metadata, row.type, row.amount);
                RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(row.metadata, row.type, row.amount);
                Integer slot = (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) ? Integer.valueOf(containerItem.slot()) : null;
                String faceData = containerItem != null ? containerItem.faceData() : null;
                String dataText = (faceData != null && !faceData.isEmpty()) ? faceData : (row.data != 0 ? Integer.toString(row.data) : null);

                String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
                String timeAgo = ChatUtils.getTimeSince(row.time, time, true);

                if (!found) {
                    TeleportCommand.recordLookupCoordinate(commandSender, displayWorldId, displayX, displayY, displayZ);
                    result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.CONTAINER_HEADER) + Color.WHITE + " ----- " + ChatUtils.getCoordinates(command, displayWorldId, displayX, displayY, displayZ, false, false));
                }
                found = true;

                String selector = (row.action != 0 ? Selector.FIRST : Selector.SECOND);
                String tag = (row.action != 0 ? Color.GREEN + "+" : Color.RED + "-");
                String rbFormat = "";
                if (row.rolledBack == 1 || row.rolledBack == 3) {
                    rbFormat = Color.STRIKETHROUGH;
                }

                String target = MaterialUtils.getBlockDisplayName(row.type, row.data);
                if (target.length() > 0 && !target.contains(":")) {
                    target = "minecraft:" + target.toLowerCase(Locale.ROOT);
                }
                String storedBlockName = MaterialUtils.getBlockName(row.type);
                String tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : target);

                target = InspectorLookup.displayTarget(target);
                String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, tooltipType, slot, dataText, rbFormat.length() > 0);

                String coordinateInfo = "";
                if (entitySpawnRowId != null && (displayWorldId != row.worldId || displayX != row.x || displayY != row.y || displayZ != row.z)) {
                    coordinateInfo = ChatUtils.getCoordinateTooltip(row.worldId, row.x, row.y, row.z, Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
                }
                String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip, true);
                result.add(timeAgo + " " + tag + " " + Phrase.build(Phrase.LOOKUP_CONTAINER, Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat, "x" + row.amount, Color.DARK_AQUA + rbFormat + targetComponent + coordinateInfo + Color.WHITE, selector));
                PluginChannelListener.getInstance().sendData(commandSender, row.time, Phrase.LOOKUP_CONTAINER, selector, resultUser, target, row.amount, displayX, displayY, displayZ, displayWorldId, rbFormat, true, tag.contains("+"));
            }
            final String countBaseTable = baseTable;
            final String countIndex = index;
            InspectorLookup.PageCursor lastRowCursor = (hasMore && rowsRead > 0)
                    ? new InspectorLookup.PageCursor(fetchedRows.get(rowsRead - 1).time, fetchedRows.get(rowsRead - 1).id)
                    : null;
            InspectorLookup.CountResolution countResolution = InspectorLookup.resolveTotalCount(
                    statement, pageQuery, rowsRead, hasMore, name, targetKey, time, existingMinTime, true, lastRowCursor,
                    (minTime, maxTimeExclusive, capLimit, cursor) -> buildContainerCountSql(countBaseTable, countIndex,
                            entitySpawnRowId, minTime > 0L ? Long.valueOf(minTime) : null,
                            maxTimeExclusive > 0L ? Long.valueOf(maxTimeExclusive) : null,
                            doubleChestUnion, exact, worldId, blockX, x, x2, y, blockZ, z, z2, capLimit, cursor, prefix, type));
            long count = countResolution.count();
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    result.add(Color.WHITE + "-----");
                    result.add(ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(countResolution)));
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND));
                }
                else {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.SECOND));
                }
            }

            String history = entitySpawnRowId == null && !exact
                    ? x + "." + y + "." + z + "." + worldId + "." + x2 + "." + y2 + "." + z2 + "." + safeLimit
                    : displayX + "." + displayY + "." + displayZ + "." + displayWorldId + "." + displayX + "." + displayY + "." + displayZ + "." + safeLimit;
            int scopeX = entitySpawnRowId == null && !exact ? x : displayX;
            int scopeY = entitySpawnRowId == null && !exact ? y : displayY;
            int scopeZ = entitySpawnRowId == null && !exact ? z : displayZ;
            int scopeWorldId = entitySpawnRowId == null && !exact ? worldId : displayWorldId;
            int scopeX2 = entitySpawnRowId == null && !exact ? x2 : displayX;
            int scopeY2 = entitySpawnRowId == null && !exact ? y2 : displayY;
            int scopeZ2 = entitySpawnRowId == null && !exact ? z2 : displayZ;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    1, scopeX, scopeY, scopeZ, scopeWorldId, scopeX2, scopeY2, scopeZ2, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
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
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    public static LookupRaw.BoundSql buildEntityContainerWhere(int entitySpawnRowId, Long minTime) {
        return buildEntityContainerWhere(entitySpawnRowId, minTime, null);
    }

    public static LookupRaw.BoundSql buildEntityContainerWhere(int entitySpawnRowId, Long minTime, Long maxTimeExclusive) {
        LookupRaw.SqlBuilder entityWhere = new LookupRaw.SqlBuilder();
        entityWhere.append("entity_spawn_rowid = ?").addInt(entitySpawnRowId);
        if (minTime != null && minTime.longValue() > 0L) {
            entityWhere.append(" AND time >= ?").addLong(minTime.longValue());
        }
        if (maxTimeExclusive != null && maxTimeExclusive.longValue() > 0L) {
            entityWhere.append(" AND time < ?").addLong(maxTimeExclusive.longValue());
        }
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
        if (exact || x == x2) {
            where.append(" AND x = ?").addInt(x);
        }
        else {
            where.append(" AND x IN (?, ?)").addInt(x).addInt(x2);
        }
        if (exact || z == z2) {
            where.append(" AND z = ?").addInt(z);
        }
        else {
            where.append(" AND z IN (?, ?)").addInt(z).addInt(z2);
        }
        where.append(" AND y = ?").addInt(y);

        if (LookupRaw.supportsGridPruning(type, baseTable)) {
            int minGridX = exact ? (x >> 7) : (Math.min(x, x2) >> 7);
            int maxGridX = exact ? (x >> 7) : (Math.max(x, x2) >> 7);
            int minGridZ = exact ? (z >> 7) : (Math.min(z, z2) >> 7);
            int maxGridZ = exact ? (z >> 7) : (Math.max(z, z2) >> 7);
            if (minGridX == maxGridX) {
                where.append(" AND grid_x = ?").addInt(minGridX);
            }
            else {
                where.append(" AND grid_x BETWEEN ? AND ?").addInt(minGridX).addInt(maxGridX);
            }
            if (minGridZ == maxGridZ) {
                where.append(" AND grid_z = ?").addInt(minGridZ);
            }
            else {
                where.append(" AND grid_z BETWEEN ? AND ?").addInt(minGridZ).addInt(maxGridZ);
            }
        }
        if (minTime != null && minTime.longValue() > 0L) {
            where.append(" AND time >= ?").addLong(minTime.longValue());
        }
        if (maxTimeExclusive != null && maxTimeExclusive.longValue() > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive.longValue());
        }
        return where.build();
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
