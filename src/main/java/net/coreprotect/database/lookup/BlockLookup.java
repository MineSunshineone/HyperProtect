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
            BlockQuerySpec spec = createBlockQuerySpec(
                    command, commandSender, worldId, x, y, z, offset, page, limit, entitySpawnRowId);
            ExecutedBlockPage executedPage = executeBlockPageQuery(statement, spec, inspectGeneration);
            RenderedBlockRows rendered = renderBlockRows(statement, commandSender, spec, executedPage.rows());
            InspectorLookup.PageCursor lastRowCursor = resolveLastBlockCursor(executedPage.rows(), executedPage.hasMore());
            InspectorLookup.CountResolution countResolution = resolveBlockTotalCount(
                    statement, spec, executedPage, lastRowCursor);
            resultText = formatBlockLookupResult(rendered, spec, blockName, executedPage.pageQuery(), countResolution);
            publishBlockInspectSession(spec, inspectGeneration, lastRowCursor);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
        return resultText;
    }

    private record BlockQuerySpec(
            String command,
            int worldId,
            int x,
            int y,
            int z,
            int safePage,
            int safeLimit,
            Integer entitySpawnRowId,
            DatabaseType type,
            long time,
            long checkTime,
            String columns,
            String order,
            String sessionName,
            TablePrefix prefix,
            String targetKey) {
    }

    private record ExecutedBlockPage(
            InspectorLookup.PreparedPage pageQuery,
            List<BlockRow> rows,
            boolean hasMore,
            String index,
            LookupRaw.BoundSql where,
            int[] placedTypes) {
    }

    private record RenderedBlockRows(String text, boolean found) {
    }

    private record BlockActionStyle(Phrase phrase, String selector, String tag) {
    }

    private record BlockTargetDisplay(String displayTarget, String tooltipType, String targetComponent) {
    }

    private static BlockQuerySpec createBlockQuerySpec(String command, CommandSender commandSender,
            int worldId, int x, int y, int z, int offset, int page, int limit, Integer entitySpawnRowId) {
        String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
        int safePage = InspectorLookup.clampPage(page);
        int safeLimit = InspectorLookup.clampLimit(limit);
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        long time = System.currentTimeMillis() / 1000L;
        long checkTime = offset > 0 ? time - offset : 0L;
        String columns = "rowid as id,time," + type.getUserColumn() + ",action,type,data,rolled_back"
                + (entitySpawnRowId == null ? "" : ",wid,x,y,z");
        String order = InspectorLookup.descendingEventOrder(type);
        String sessionName = ConfigHandler.sessionIdentity(commandSender);
        TablePrefix prefix = TablePrefix.current();
        String targetKey = entitySpawnRowId != null
                ? ("block-entity:" + entitySpawnRowId + ":" + offset)
                : ("block:" + worldId + ":" + x + ":" + y + ":" + z + ":" + offset);
        return new BlockQuerySpec(resolvedCommand, worldId, x, y, z, safePage, safeLimit,
                entitySpawnRowId, type, time, checkTime, columns, order, sessionName, prefix, targetKey);
    }

    private static ExecutedBlockPage executeBlockPageQuery(Statement statement, BlockQuerySpec spec,
            long inspectGeneration) throws SQLException {
        if (spec.entitySpawnRowId() == null) {
            return executeCoordinateBlockPage(statement, spec, inspectGeneration);
        }
        return executeEntityBlockPage(statement, spec, inspectGeneration);
    }

    private static ExecutedBlockPage executeCoordinateBlockPage(Statement statement, BlockQuerySpec spec,
            long inspectGeneration) throws SQLException {
        String index = WorldUtils.getWidIndex("block");
        InspectorLookup.PageCursor seek = InspectorLookup.resume(
                spec.sessionName(), inspectGeneration, spec.targetKey(), spec.safePage(), spec.safeLimit(), spec.type());
        int[] placedTypes = placedEntityTypeIds();
        LookupRaw.BoundSql where = buildBlockWhere(
                spec.worldId(), spec.x(), spec.y(), spec.z(), spec.checkTime(), placedTypes, spec.type());
        InspectorLookup.PreparedPage pageQuery = InspectorLookup.buildPage(
                "block", index, where, spec.columns(), spec.order(), true, false,
                spec.safePage(), spec.safeLimit(), -1, spec.prefix(), spec.type(), seek);
        if (spec.type().isPostgreSQL() && seek == null) {
            ExecutedBlockPage pgPage = executePostgresCoordinateBlockPage(
                    statement, spec, index, where, placedTypes, pageQuery);
            if (pgPage != null) {
                return pgPage;
            }
        }
        FetchResult fullResult = fetchBlockRows(statement, pageQuery, spec.safeLimit(), false);
        return new ExecutedBlockPage(pageQuery, fullResult.rows, fullResult.hasMore, index, where, placedTypes);
    }

    private static ExecutedBlockPage executePostgresCoordinateBlockPage(Statement statement, BlockQuerySpec spec,
            String index, LookupRaw.BoundSql baseWhere, int[] placedTypes,
            InspectorLookup.PreparedPage defaultPageQuery) throws SQLException {
        if (spec.safePage() == 1) {
            InspectorLookup.SlicePage<BlockRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                    spec.time(), spec.checkTime(), spec.safeLimit(), (minT, maxExcl, remaining) -> {
                        LookupRaw.BoundSql sliceWhere = buildBlockWhere(
                                spec.worldId(), spec.x(), spec.y(), spec.z(), minT, maxExcl, placedTypes, spec.type());
                        InspectorLookup.PreparedPage sliceQuery = InspectorLookup.preparePage(
                                "block", index, sliceWhere, spec.columns(), spec.order(), true, false, -1, 1, remaining);
                        FetchResult sliceRes = fetchBlockRows(statement, sliceQuery, remaining, false);
                        return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                    });
            return new ExecutedBlockPage(defaultPageQuery, slicePage.rows(), slicePage.hasMore(), index, baseWhere, placedTypes);
        }
        for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(spec.time(), spec.checkTime(), false)) {
            LookupRaw.BoundSql probeWhere = buildBlockWhere(
                    spec.worldId(), spec.x(), spec.y(), spec.z(), probeTime, placedTypes, spec.type());
            InspectorLookup.PreparedPage probePage = InspectorLookup.preparePage(
                    "block", index, probeWhere, spec.columns(), spec.order(), true, false, -1, spec.safePage(), spec.safeLimit());
            FetchResult probeResult = fetchBlockRows(statement, probePage, spec.safeLimit(), false);
            if (probeResult.hasMore) {
                return new ExecutedBlockPage(probePage, probeResult.rows, true, index, baseWhere, placedTypes);
            }
        }
        return null;
    }

    private static ExecutedBlockPage executeEntityBlockPage(Statement statement, BlockQuerySpec spec,
            long inspectGeneration) throws SQLException {
        var target = EntityHistory.resolve(statement, spec.entitySpawnRowId(), spec.checkTime(), spec.type());
        long[] entityRowIds = target.rowIds();
        LookupRaw.BoundSql where = buildEntityBlockWhere(entityRowIds, target.minTime(), target.maxTime(),
                target.worldIds(), target.gridXs(), target.gridZs(), spec.type());
        int maxFetchRows = spec.safePage() == 1 ? Math.max(1, entityRowIds.length) : -1;
        InspectorLookup.PageCursor seek = InspectorLookup.resume(
                spec.sessionName(), inspectGeneration, spec.targetKey(), spec.safePage(), spec.safeLimit(), spec.type());
        InspectorLookup.PreparedPage pageQuery = InspectorLookup.buildPage(
                "block", "", where, spec.columns(), spec.order(), true, false,
                spec.safePage(), spec.safeLimit(), maxFetchRows, spec.prefix(), spec.type(), seek);
        if (entityRowIds != null && entityRowIds.length == 1 && entityRowIds[0] == 0L) {
            return new ExecutedBlockPage(pageQuery, List.of(), false, "", where, null);
        }
        FetchResult fullResult = fetchBlockRows(statement, pageQuery, spec.safeLimit(), true);
        return new ExecutedBlockPage(pageQuery, fullResult.rows, fullResult.hasMore, "", where, null);
    }

    private static RenderedBlockRows renderBlockRows(Statement statement, CommandSender commandSender,
            BlockQuerySpec spec, List<BlockRow> fetchedRows) throws Exception {
        StringBuilder resultTextBuilder = new StringBuilder();
        boolean found = false;
        UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
        for (BlockRow row : fetchedRows) {
            String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
            if (!found) {
                TeleportCommand.recordLookupCoordinate(commandSender, spec.worldId(), spec.x(), spec.y(), spec.z());
                resultTextBuilder.append(Color.WHITE).append("----- ").append(Color.DARK_AQUA).append("HyperProtect ")
                        .append(Color.WHITE).append("----- ")
                        .append(ChatUtils.getCoordinates(spec.command(), spec.worldId(), spec.x(), spec.y(), spec.z(), false, false))
                        .append("\n");
                found = true;
            }
            appendFormattedBlockRow(resultTextBuilder, commandSender, spec, row, resultUser);
        }
        return new RenderedBlockRows(resultTextBuilder.toString(), found);
    }

    private static void appendFormattedBlockRow(StringBuilder resultTextBuilder, CommandSender commandSender,
            BlockQuerySpec spec, BlockRow row, String resultUser) throws Exception {
        String timeAgo = ChatUtils.getTimeSince(row.time, spec.time(), true);
        BlockActionStyle style = resolveBlockActionStyle(row);
        boolean rolledBack = row.rolledBack == 1 || row.rolledBack == 3;
        String rbFormat = rolledBack ? Color.STRIKETHROUGH : "";
        BlockTargetDisplay targetDisplay = resolveBlockRowTarget(row, rolledBack);
        String coordinateInfo = resolveBlockOriginCoordinateInfo(spec, row);
        String actorDisplay = LocalizedNames.formatActorComponent(resultUser, spec.command());
        resultTextBuilder.append(timeAgo).append(" ").append(style.tag()).append(" ")
                .append(Phrase.build(style.phrase(),
                        Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat,
                        Color.DARK_AQUA + rbFormat + targetDisplay.targetComponent() + Color.WHITE + coordinateInfo,
                        style.selector()))
                .append("\n");
        PluginChannelListener.getInstance().sendData(commandSender, row.time, style.phrase(), style.selector(),
                resultUser, targetDisplay.displayTarget(), -1, spec.x(), spec.y(), spec.z(), spec.worldId(),
                rbFormat, false, style.tag().contains("+"));
    }

    private static BlockActionStyle resolveBlockActionStyle(BlockRow row) {
        if (row.action == LookupActions.ENTITY_SPAWN) {
            boolean placed = EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(row.type));
            return new BlockActionStyle(
                    placed ? Phrase.LOOKUP_BLOCK : Phrase.LOOKUP_ENTITY_SPAWN,
                    Selector.FIRST,
                    Color.GREEN + "+");
        }
        if (row.action == LookupActions.INTERACTION || row.action == LookupActions.ENTITY_KILL) {
            return resolveBlockInteractionOrKillStyle(row.action, row.type);
        }
        boolean notBreak = row.action != LookupActions.BLOCK_BREAK;
        return new BlockActionStyle(
                Phrase.LOOKUP_BLOCK,
                notBreak ? Selector.FIRST : Selector.SECOND,
                notBreak ? Color.GREEN + "+" : Color.RED + "-");
    }

    private static BlockActionStyle resolveBlockInteractionOrKillStyle(int action, int type) {
        if (action == LookupActions.ENTITY_KILL
                && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(type))) {
            return new BlockActionStyle(Phrase.LOOKUP_BLOCK, Selector.SECOND, Color.RED + "-");
        }
        boolean notKill = action != LookupActions.ENTITY_KILL;
        return new BlockActionStyle(
                Phrase.LOOKUP_INTERACTION,
                notKill ? Selector.FIRST : Selector.SECOND,
                notKill ? Color.WHITE + "-" : Color.RED + "-");
    }

    private static BlockTargetDisplay resolveBlockRowTarget(BlockRow row, boolean rolledBack) {
        boolean entityRow = row.action == LookupActions.ENTITY_KILL || row.action == LookupActions.ENTITY_SPAWN;
        String rawTarget;
        String tooltipType;
        if (entityRow) {
            rawTarget = EntityInteractionLookup.entityName(row.type);
            tooltipType = EntityInteractionLookup.entityTooltipType(row.type);
        }
        else {
            rawTarget = qualifyBlockDisplayName(MaterialUtils.getBlockDisplayName(row.type, row.data));
            String storedBlockName = MaterialUtils.getBlockName(row.type);
            String rawTooltip = (storedBlockName != null && !storedBlockName.isEmpty()) ? storedBlockName : rawTarget;
            tooltipType = ChatUtils.normalizeTooltipType(rawTooltip);
        }
        String displayTarget = InspectorLookup.displayTarget(rawTarget);
        String dataText = (!entityRow && row.data > 0) ? Integer.toString(row.data) : null;
        String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, rolledBack);
        String targetIdentifier = hasKnownBlockTooltipType(tooltipType) ? tooltipType : displayTarget;
        String targetComponent = entityRow
                ? LocalizedNames.formatEntityComponent(targetIdentifier, tooltip)
                : LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
        return new BlockTargetDisplay(displayTarget, tooltipType, targetComponent);
    }

    private static String qualifyBlockDisplayName(String target) {
        if (!target.isEmpty() && !target.contains(":")) {
            return "minecraft:" + target.toLowerCase(Locale.ROOT);
        }
        return target;
    }

    private static boolean hasKnownBlockTooltipType(String tooltipType) {
        return tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType);
    }

    private static String resolveBlockOriginCoordinateInfo(BlockQuerySpec spec, BlockRow row) {
        if (spec.entitySpawnRowId() == null) {
            return "";
        }
        boolean moved = row.originWorldId != spec.worldId()
                || row.originX != spec.x()
                || row.originY != spec.y()
                || row.originZ != spec.z();
        if (!moved) {
            return "";
        }
        return ChatUtils.getCoordinateTooltip(row.originWorldId, row.originX, row.originY, row.originZ,
                Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
    }

    private static InspectorLookup.PageCursor resolveLastBlockCursor(List<BlockRow> fetchedRows, boolean hasMore) {
        if (!hasMore || fetchedRows.isEmpty()) {
            return null;
        }
        BlockRow last = fetchedRows.get(fetchedRows.size() - 1);
        return new InspectorLookup.PageCursor(last.time, last.id);
    }

    private static InspectorLookup.CountResolution resolveBlockTotalCount(Statement statement, BlockQuerySpec spec,
            ExecutedBlockPage executedPage, InspectorLookup.PageCursor lastRowCursor) throws SQLException {
        int rowsRead = executedPage.rows().size();
        String countIndex = executedPage.index();
        LookupRaw.BoundSql entityWhere = executedPage.where();
        int[] placedTypes = executedPage.placedTypes();
        InspectorLookup.CursorCountSliceQueryBuilder countSliceBuilder = spec.entitySpawnRowId() != null
                ? (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql(
                        "block", countIndex, entityWhere, capLimit, cursor, spec.prefix(), spec.type())
                : (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql(
                        "block", countIndex,
                        buildBlockWhere(spec.worldId(), spec.x(), spec.y(), spec.z(),
                                minTime, maxTimeExclusive, placedTypes, spec.type()),
                        capLimit, cursor, spec.prefix(), spec.type());
        return InspectorLookup.resolveTotalCount(
                statement, executedPage.pageQuery(), rowsRead, executedPage.hasMore(),
                spec.sessionName(), spec.targetKey(), spec.time(), spec.checkTime(),
                spec.entitySpawnRowId() == null, lastRowCursor, countSliceBuilder);
    }

    private static String formatBlockLookupResult(RenderedBlockRows rendered, BlockQuerySpec spec, String blockName,
            InspectorLookup.PreparedPage pageQuery, InspectorLookup.CountResolution countResolution) {
        long count = countResolution.count();
        if (rendered.found()) {
            if (count <= spec.safeLimit()) {
                return rendered.text();
            }
            int totalPages = InspectorLookup.totalPages(count, spec.safeLimit());
            return rendered.text() + Color.WHITE + "-----\n"
                    + ChatUtils.getPageNavigation(spec.command(), spec.safePage(), totalPages,
                            InspectorLookup.isLowerBoundCount(countResolution))
                    + "\n";
        }
        if (pageQuery.end > count && count > 0) {
            return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                    + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND);
        }
        if (hasDisplayableBlockName(spec.entitySpawnRowId(), blockName)) {
            return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                    + Phrase.build(Phrase.NO_DATA, Color.ITALIC + LocalizedNames.formatMaterialPlain(blockName) + Color.WHITE)
                    + "\n";
        }
        return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FIRST);
    }

    private static boolean hasDisplayableBlockName(Integer entitySpawnRowId, String blockName) {
        return entitySpawnRowId == null && blockName != null && !blockName.isEmpty() && !BlockTypeUtils.isAir(blockName);
    }

    private static void publishBlockInspectSession(BlockQuerySpec spec, long inspectGeneration,
            InspectorLookup.PageCursor lastRowCursor) {
        String suffix = spec.entitySpawnRowId() == null ? "" : "." + spec.entitySpawnRowId();
        String history = spec.x() + "." + spec.y() + "." + spec.z() + "." + spec.worldId() + ".0." + spec.safeLimit() + suffix;
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                2, spec.x(), spec.y(), spec.z(), spec.worldId(), spec.x(), spec.y(), spec.z(),
                spec.safePage(), spec.safeLimit(), spec.entitySpawnRowId(), history, updatedAt);
        String name = spec.sessionName();
        String targetKey = spec.targetKey();
        int safePage = spec.safePage();
        LookupThrottle.publish(name, () -> {
            if (!ConfigHandler.inspectSessionStore().putIfCurrent(
                    inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
                return;
            }
            ConfigHandler.lookupPage.put(name, safePage);
            ConfigHandler.lookupType.put(name, 2);
            ConfigHandler.lookupCommand.put(name, history);
        });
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
