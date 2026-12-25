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
import org.bukkit.entity.EntityType;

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
import net.coreprotect.model.entity.EntityInteractionAction;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.WorldUtils;

public final class EntityInteractionLookup {

    private EntityInteractionLookup() {
        throw new IllegalStateException("Lookup class");
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId) {
        return performLookup(command, statement, commandSender, page, limit, entitySpawnRowId, null);
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId, Location liveLocation) {
        return performLookup(command, statement, commandSender, page, limit, entitySpawnRowId, liveLocation, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId, Location liveLocation, long inspectGeneration) {
        List<String> result = new ArrayList<>();
        if (entitySpawnRowId == null) {
            clearLookup(commandSender, inspectGeneration);
            result.add(noData());
            return result;
        }

        try {
            String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            long currentTime = System.currentTimeMillis() / 1000L;

            EntitySpawnRecord record = EntitySpawnStatement.loadLocationRecords(statement.getConnection(), Collections.singleton(entitySpawnRowId)).get(entitySpawnRowId);
            Long minTime = (record != null && record.getSpawnTime() > 0L)
                    ? Long.valueOf(Math.max(0L, record.getSpawnTime() - 60L))
                    : null;
            DisplayLocation displayLocation = resolveDisplayLocation(record, liveLocation);
            boolean found = false;
            String columns = "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,type,action,rolled_back";
            String order = type.isPostgreSQL() ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : "time DESC,rowid DESC";

            long existingMinTime = minTime != null ? minTime.longValue() : 0L;
            String name = ConfigHandler.sessionIdentity(commandSender);
            TablePrefix prefix = TablePrefix.current();
            String targetKey = "entity-interaction:" + entitySpawnRowId;
            InspectorLookup.PageCursor seek = InspectorLookup.resume(name, inspectGeneration, targetKey, safePage, safeLimit, type);
            InspectorLookup.PreparedPage pageQuery = null;
            List<InteractionRow> fetchedRows = null;
            boolean hasMore = false;

            pageQuery = InspectorLookup.buildPage("entity_interaction", "",
                    buildEntityInteractionWhere(entitySpawnRowId.intValue(), minTime),
                    columns, order, true, false, safePage, safeLimit, -1, prefix, type, seek);
            if (type.isPostgreSQL() && seek == null) {
                if (safePage == 1) {
                    InspectorLookup.SlicePage<InteractionRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                            currentTime, existingMinTime, safeLimit, (minT, maxExcl, remaining) -> {
                                Long sliceMin = minT > 0L ? Long.valueOf(minT) : minTime;
                                Long sliceMax = maxExcl > 0L ? Long.valueOf(maxExcl) : null;
                                InspectorLookup.PreparedPage sliceQuery = InspectorLookup.preparePage("entity_interaction", "",
                                        buildEntityInteractionWhere(entitySpawnRowId.intValue(), sliceMin, sliceMax),
                                        columns, order, true, 1, remaining);
                                FetchResult sliceRes = fetchInteractionRows(statement, sliceQuery, remaining);
                                return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                            });
                    fetchedRows = slicePage.rows();
                    hasMore = slicePage.hasMore();
                }
                else {
                    for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(currentTime, existingMinTime, false)) {
                        InspectorLookup.PreparedPage probePage = InspectorLookup.preparePage("entity_interaction", "",
                                buildEntityInteractionWhere(entitySpawnRowId.intValue(), Long.valueOf(probeTime)),
                                columns, order, true, safePage, safeLimit);
                        FetchResult probeResult = fetchInteractionRows(statement, probePage, safeLimit);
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
                FetchResult fullResult = fetchInteractionRows(statement, pageQuery, safeLimit);
                fetchedRows = fullResult.rows;
                hasMore = fullResult.hasMore;
            }

            int rowsRead = fetchedRows.size();
            UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
            for (InteractionRow row : fetchedRows) {
                String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
                int displayWorldId = displayLocation == null ? row.originWorldId : displayLocation.worldId;
                int displayX = displayLocation == null ? row.originX : displayLocation.x;
                int displayY = displayLocation == null ? row.originY : displayLocation.y;
                int displayZ = displayLocation == null ? row.originZ : displayLocation.z;
                if (!found) {
                    String header = Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.INTERACTIONS_HEADER) + Color.WHITE + " -----";
                    if (displayLocation != null) {
                        TeleportCommand.recordLookupCoordinate(commandSender, displayWorldId, displayX, displayY, displayZ);
                        header += " " + ChatUtils.getCoordinates(resolvedCommand, displayWorldId, displayX, displayY, displayZ, false, false);
                    }
                    result.add(header);
                }
                found = true;

                String rollbackFormat = row.rolledBack == 1 || row.rolledBack == 3 ? Color.STRIKETHROUGH : "";
                String target = entityName(row.typeId);
                String tooltipType = entityTooltipType(row.typeId);
                String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, null, rollbackFormat.length() > 0);
                String coordinateInfo = displayWorldId == row.originWorldId && displayX == row.originX && displayY == row.originY && displayZ == row.originZ ? "" : ChatUtils.getCoordinateTooltip(row.originWorldId, row.originX, row.originY, row.originZ, Phrase.build(Phrase.LOOKUP_ENTITY_INTERACTION_ORIGIN), true);
                String selector = actionSelector(row.actionId);
                String timeAgo = ChatUtils.getTimeSince(row.time, currentTime, true);
                String actorDisplay = LocalizedNames.formatActorComponent(resultUser, resolvedCommand);
                String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                String targetComponent = LocalizedNames.formatEntityComponent(targetIdentifier, tooltip);
                result.add(timeAgo + " " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_ENTITY_INTERACTION, Color.DARK_AQUA + rollbackFormat + actorDisplay + Color.WHITE + rollbackFormat, Color.DARK_AQUA + rollbackFormat + targetComponent + Color.WHITE + coordinateInfo, selector));
                // Without a shared entity position, each interaction can have a different origin.
                if (displayLocation == null) {
                    TeleportCommand.recordLookupCoordinate(commandSender, displayWorldId, displayX, displayY, displayZ);
                    result.add(Color.GREY + "^ " + ChatUtils.getCoordinates(resolvedCommand, displayWorldId, displayX, displayY, displayZ, true, true));
                }
                PluginChannelListener.getInstance().sendData(commandSender, row.time, Phrase.LOOKUP_ENTITY_INTERACTION, selector, resultUser, target, -1, displayX, displayY, displayZ, displayWorldId, rollbackFormat, false, false);
            }

            InspectorLookup.PageCursor lastRowCursor = (hasMore && rowsRead > 0)
                    ? new InspectorLookup.PageCursor(fetchedRows.get(rowsRead - 1).time, fetchedRows.get(rowsRead - 1).id)
                    : null;
            InspectorLookup.CountResolution countResolution = InspectorLookup.resolveTotalCount(
                    statement, pageQuery, rowsRead, hasMore, name, targetKey, currentTime, existingMinTime, true, lastRowCursor,
                    (sliceMinTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql("entity_interaction", "",
                            buildEntityInteractionWhere(entitySpawnRowId.intValue(),
                                    sliceMinTime > 0L ? Long.valueOf(sliceMinTime) : null,
                                    maxTimeExclusive > 0L ? Long.valueOf(maxTimeExclusive) : null),
                            capLimit, cursor, prefix, type));
            long count = countResolution.count();
            if (found && count > safeLimit) {
                int totalPages = InspectorLookup.totalPages(count, safeLimit);
                result.add(Color.WHITE + "-----");
                result.add(ChatUtils.getPageNavigation(resolvedCommand, safePage, totalPages, InspectorLookup.isLowerBoundCount(countResolution)));
            }
            else if (!found) {
                result.add(pageQuery.end > count && count > 0 ? Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND) : noData());
            }

            String history = displayLocation == null ? "0.0.0.0.9." + safeLimit : displayLocation.x + "." + displayLocation.y + "." + displayLocation.z + "." + displayLocation.worldId + ".9." + safeLimit;
            int scopeX = displayLocation == null ? 0 : displayLocation.x;
            int scopeY = displayLocation == null ? 0 : displayLocation.y;
            int scopeZ = displayLocation == null ? 0 : displayLocation.z;
            int scopeWorldId = displayLocation == null ? 0 : displayLocation.worldId;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    9, scopeX, scopeY, scopeZ, scopeWorldId, scopeX, scopeY, scopeZ, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
                    return;
                }
                ConfigHandler.lookupEntityInteraction.put(name, entitySpawnRowId);
                ConfigHandler.lookupType.put(name, 9);
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
        return result;
    }

    public static LookupRaw.BoundSql buildEntityInteractionWhere(int entitySpawnRowId, Long minTime) {
        return buildEntityInteractionWhere(entitySpawnRowId, minTime, null);
    }

    public static LookupRaw.BoundSql buildEntityInteractionWhere(int entitySpawnRowId, Long minTime, Long maxTimeExclusive) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("entity_spawn_rowid = ?").addInt(entitySpawnRowId);
        if (minTime != null && minTime.longValue() > 0L) {
            where.append(" AND time >= ?").addLong(minTime.longValue());
        }
        if (maxTimeExclusive != null && maxTimeExclusive.longValue() > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive.longValue());
        }
        return where.build();
    }

    private static FetchResult fetchInteractionRows(Statement statement, InspectorLookup.PreparedPage pageQuery, int safeLimit) throws SQLException {
        List<InteractionRow> rows = new ArrayList<>(safeLimit);
        boolean hasMore = false;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            while (results.next()) {
                if (rows.size() >= safeLimit) {
                    hasMore = true;
                    break;
                }
                rows.add(new InteractionRow(
                        results.getLong("id"),
                        results.getInt("user"),
                        results.getInt("wid"),
                        results.getInt("x"),
                        results.getInt("y"),
                        results.getInt("z"),
                        results.getInt("action"),
                        results.getInt("type"),
                        InspectorLookup.readRolledBack(results, pageQuery),
                        results.getLong("time")));
            }
        }
        return new FetchResult(rows, hasMore);
    }

    public static String actionSelector(int actionId) {
        switch (EntityInteractionAction.fromId(actionId)) {
            case SHEAR:
                return Selector.SECOND;
            case LEASH:
                return Selector.THIRD;
            case UNLEASH:
                return Selector.FOURTH;
            case GENERIC:
            default:
                return Selector.FIRST;
        }
    }

    public static String entityName(int typeId) {
        EntityType type = EntityUtils.getEntityType(typeId);
        return type == null ? "unknown" : type.name().toLowerCase(Locale.ROOT);
    }

    public static String entityTooltipType(int typeId) {
        EntityType type = EntityUtils.getEntityType(typeId);
        if (type != null && type != EntityType.UNKNOWN) {
            try {
                if (type.getKey() != null) {
                    return type.getKey().toString().toLowerCase(Locale.ROOT);
                }
            }
            catch (RuntimeException ignored) {
            }
            return "minecraft:" + type.name().toLowerCase(Locale.ROOT);
        }
        String storedName = EntityUtils.getEntityName(typeId);
        if (storedName != null && !storedName.isEmpty()) {
            return ChatUtils.normalizeTooltipType(storedName);
        }
        return "unknown";
    }

    private static DisplayLocation resolveDisplayLocation(EntitySpawnRecord record, Location liveLocation) throws Exception {
        if (liveLocation != null && liveLocation.getWorld() != null) {
            return new DisplayLocation(WorldUtils.getWorldId(liveLocation.getWorld().getName()), liveLocation.getBlockX(), liveLocation.getBlockY(), liveLocation.getBlockZ());
        }
        if (record == null) {
            return null;
        }

        int worldId = record.getWorldId();
        int x = (int) Math.floor(record.getX());
        int y = (int) Math.floor(record.getY());
        int z = (int) Math.floor(record.getZ());
        Map<UUID, Location> loadedLocations = EntitySpawnTracking.findLoadedLocations(Collections.singleton(record.getUuid()));
        Location loaded = loadedLocations.get(record.getUuid());
        if (loaded != null && loaded.getWorld() != null) {
            worldId = WorldUtils.getWorldId(loaded.getWorld().getName());
            x = loaded.getBlockX();
            y = loaded.getBlockY();
            z = loaded.getBlockZ();
        }
        return new DisplayLocation(worldId, x, y, z);
    }

    private static String noData() {
        return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.THIRD);
    }

    private static void clearLookup(CommandSender commandSender, long inspectGeneration) {
        String name = ConfigHandler.sessionIdentity(commandSender);
        InspectorLookup.clearCountCache(name);
        LookupThrottle.publish(name, () -> {
            if (!ConfigHandler.inspectSessionStore().removeIfCurrent(inspectGeneration, name)) {
                return;
            }
            ConfigHandler.lookupEntityInteraction.remove(name);
            if (!Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name))) {
                ConfigHandler.lookupType.remove(name);
            }
            ConfigHandler.lookupCommand.remove(name);
        });
    }

    private static final class InteractionRow {
        private final long id;
        private final int userId;
        private final int originWorldId;
        private final int originX;
        private final int originY;
        private final int originZ;
        private final int actionId;
        private final int typeId;
        private final int rolledBack;
        private final long time;

        private InteractionRow(long id, int userId, int originWorldId, int originX, int originY, int originZ,
                int actionId, int typeId, int rolledBack, long time) {
            this.id = id;
            this.userId = userId;
            this.originWorldId = originWorldId;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.actionId = actionId;
            this.typeId = typeId;
            this.rolledBack = rolledBack;
            this.time = time;
        }
    }

    private static final class FetchResult {
        private final List<InteractionRow> rows;
        private final boolean hasMore;

        private FetchResult(List<InteractionRow> rows, boolean hasMore) {
            this.rows = rows;
            this.hasMore = hasMore;
        }
    }

    private static final class DisplayLocation {
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;

        private DisplayLocation(int worldId, int x, int y, int z) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }
}
