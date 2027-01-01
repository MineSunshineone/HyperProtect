package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class InteractionLookup {

    public static String performLookup(String command, Statement statement, Block block, CommandSender commandSender, int offset, int page, int limit) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performLookup(String command, Statement statement, Block block, CommandSender commandSender, int offset, int page, int limit, long inspectGeneration) {
        if (block == null || block.getWorld() == null) {
            return "";
        }
        int worldId = WorldUtils.getWorldId(block.getWorld().getName());
        return performCoordinateLookup(command, statement, worldId, block.getX(), block.getY(), block.getZ(),
                commandSender, offset, page, limit, inspectGeneration);
    }

    /**
     * Folia-safe coordinate-only interaction lookup that never reads {@code World.getBlockAt()}.
     */
    public static String performCoordinateLookup(String command, Statement statement, int worldId, int x, int y, int z,
            CommandSender commandSender, int offset, int page, int limit, long inspectGeneration) {
        String result = "";

        try {
            String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            long time = System.currentTimeMillis() / 1000L;
            long checkTime = offset > 0 ? time - offset : 0L;

            String columns = "rowid as id,time," + type.getUserColumn() + ",action,type,data,rolled_back";
            String index = WorldUtils.getWidIndex("block");
            String order = InspectorLookup.descendingEventOrder(type);
            BlockInteractionScope scope = new BlockInteractionScope(worldId, x, y, z, checkTime, index, columns, order, type);

            String name = ConfigHandler.sessionIdentity(commandSender);
            TablePrefix prefix = TablePrefix.current();
            String targetKey = "interaction:" + worldId + ":" + x + ":" + y + ":" + z + ":" + offset;
            InspectorLookup.PageCursor seek = InspectorLookup.resume(name, inspectGeneration, targetKey, safePage, safeLimit, type);

            BlockPageExecution pageExecution = executeBlockInteractionPage(statement, scope, time, safePage, safeLimit, prefix, seek);
            List<InteractionRow> fetchedRows = pageExecution.rows();
            boolean hasMore = pageExecution.hasMore();
            int rowsRead = fetchedRows.size();

            FormattedBlockRows formatted = formatBlockInteractionRows(statement, commandSender, resolvedCommand, scope, time, fetchedRows);
            InspectorLookup.PageCursor lastRowCursor = buildLastBlockCursor(fetchedRows, hasMore);
            InspectorLookup.CountResolution countResolution = InspectorLookup.resolveTotalCount(
                    statement, pageExecution.pageQuery(), rowsRead, hasMore, name, targetKey, time, checkTime, true, lastRowCursor,
                    (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql("block", index,
                            buildInteractionWhere(worldId, x, y, z, minTime, maxTimeExclusive, type), capLimit, cursor, prefix, type));
            result = finalizeBlockInteractionText(formatted, resolvedCommand, pageExecution.pageQuery(), countResolution, safePage, safeLimit);
            publishBlockInteractionSession(name, inspectGeneration, targetKey, worldId, x, y, z, safePage, safeLimit, lastRowCursor);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    private record BlockInteractionScope(int worldId, int x, int y, int z, long checkTime,
            String index, String columns, String order, DatabaseType type) {
    }

    private record BlockPageExecution(InspectorLookup.PreparedPage pageQuery, List<InteractionRow> rows, boolean hasMore) {
    }

    private record FormattedBlockRows(String text, boolean found) {
    }

    private static InspectorLookup.PageCursor buildLastBlockCursor(List<InteractionRow> rows, boolean hasMore) {
        if (!hasMore || rows.isEmpty()) {
            return null;
        }
        InteractionRow last = rows.get(rows.size() - 1);
        return new InspectorLookup.PageCursor(last.time, last.id);
    }

    private static BlockPageExecution executeBlockInteractionPage(Statement statement, BlockInteractionScope scope,
            long nowSeconds, int safePage, int safeLimit, TablePrefix prefix,
            InspectorLookup.PageCursor seek) throws SQLException {
        LookupRaw.BoundSql where = buildInteractionWhere(scope.worldId, scope.x, scope.y, scope.z, scope.checkTime, scope.type);
        InspectorLookup.PreparedPage pageQuery = InspectorLookup.buildPage("block", scope.index, where,
                scope.columns, scope.order, true, false, safePage, safeLimit, -1, prefix, scope.type, seek);
        if (scope.type.isPostgreSQL() && seek == null) {
            BlockPageExecution pgPage = probePostgresBlockPage(statement, scope, nowSeconds, safePage, safeLimit, pageQuery);
            if (pgPage != null) {
                return pgPage;
            }
        }
        FetchResult fullResult = fetchInteractionRows(statement, pageQuery, safeLimit);
        return new BlockPageExecution(pageQuery, fullResult.rows, fullResult.hasMore);
    }

    private static BlockPageExecution probePostgresBlockPage(Statement statement, BlockInteractionScope scope,
            long nowSeconds, int safePage, int safeLimit, InspectorLookup.PreparedPage defaultPageQuery) throws SQLException {
        if (safePage == 1) {
            InspectorLookup.SlicePage<InteractionRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                    nowSeconds, scope.checkTime, safeLimit, (minT, maxExcl, remaining) -> {
                        LookupRaw.BoundSql sliceWhere = buildInteractionWhere(scope.worldId, scope.x, scope.y, scope.z, minT, maxExcl, scope.type);
                        InspectorLookup.PreparedPage sliceQuery = InspectorLookup.preparePage("block", scope.index,
                                sliceWhere, scope.columns, scope.order, true, 1, remaining);
                        FetchResult sliceRes = fetchInteractionRows(statement, sliceQuery, remaining);
                        return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                    });
            return new BlockPageExecution(defaultPageQuery, slicePage.rows(), slicePage.hasMore());
        }
        for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(nowSeconds, scope.checkTime, false)) {
            LookupRaw.BoundSql probeWhere = buildInteractionWhere(scope.worldId, scope.x, scope.y, scope.z, probeTime, scope.type);
            InspectorLookup.PreparedPage probePage = InspectorLookup.preparePage("block", scope.index,
                    probeWhere, scope.columns, scope.order, true, safePage, safeLimit);
            FetchResult probeResult = fetchInteractionRows(statement, probePage, safeLimit);
            if (probeResult.hasMore) {
                return new BlockPageExecution(probePage, probeResult.rows, true);
            }
        }
        return null;
    }

    private static FormattedBlockRows formatBlockInteractionRows(Statement statement, CommandSender commandSender,
            String command, BlockInteractionScope scope, long nowSeconds, List<InteractionRow> fetchedRows) throws Exception {
        UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
        StringBuilder resultBuilder = new StringBuilder();
        boolean found = false;
        for (InteractionRow row : fetchedRows) {
            String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
            String timeAgo = ChatUtils.getTimeSince(row.time, nowSeconds, true);
            if (!found) {
                TeleportCommand.recordLookupCoordinate(commandSender, scope.worldId, scope.x, scope.y, scope.z);
                resultBuilder.append(Color.WHITE).append("----- ").append(Color.DARK_AQUA)
                        .append(Phrase.build(Phrase.INTERACTIONS_HEADER)).append(Color.WHITE).append(" ----- ")
                        .append(ChatUtils.getCoordinates(command, scope.worldId, scope.x, scope.y, scope.z, false, false))
                        .append('\n');
                found = true;
            }
            appendBlockInteractionRow(resultBuilder, commandSender, command, scope, row, resultUser, timeAgo);
        }
        return new FormattedBlockRows(resultBuilder.toString(), found);
    }

    private static void appendBlockInteractionRow(StringBuilder resultBuilder, CommandSender commandSender,
            String command, BlockInteractionScope scope, InteractionRow row, String resultUser, String timeAgo) throws Exception {
        String rbFormat = (row.rolledBack == 1 || row.rolledBack == 3) ? Color.STRIKETHROUGH : "";
        String qualifiedTarget = qualifyBlockTarget(MaterialUtils.getBlockDisplayName(row.type, row.data));
        String tooltipType = resolveBlockTooltipType(row.type, qualifiedTarget);
        String target = InspectorLookup.displayTarget(qualifiedTarget);
        String dataText = row.data > 0 ? Integer.toString(row.data) : null;
        String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, !rbFormat.isEmpty());

        String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
        String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
        String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
        resultBuilder.append(timeAgo).append(' ').append(Color.WHITE).append("- ")
                .append(Phrase.build(Phrase.LOOKUP_INTERACTION,
                        Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat,
                        Color.DARK_AQUA + rbFormat + targetComponent + Color.WHITE,
                        Selector.FIRST))
                .append('\n');
        PluginChannelListener.getInstance().sendData(commandSender, row.time, Phrase.LOOKUP_INTERACTION,
                Selector.FIRST, resultUser, target, -1, scope.x, scope.y, scope.z, scope.worldId, rbFormat, false, false);
    }

    private static String qualifyBlockTarget(String rawTarget) {
        if (!rawTarget.isEmpty() && !rawTarget.contains(":")) {
            return "minecraft:" + rawTarget.toLowerCase(Locale.ROOT);
        }
        return rawTarget;
    }

    private static String resolveBlockTooltipType(int blockType, String fallbackTarget) {
        String storedBlockName = MaterialUtils.getBlockName(blockType);
        String source = (storedBlockName != null && !storedBlockName.isEmpty()) ? storedBlockName : fallbackTarget;
        return ChatUtils.normalizeTooltipType(source);
    }

    private static String finalizeBlockInteractionText(FormattedBlockRows formatted, String command,
            InspectorLookup.PreparedPage pageQuery, InspectorLookup.CountResolution countResolution,
            int safePage, int safeLimit) {
        long count = countResolution.count();
        if (formatted.found()) {
            if (count <= safeLimit) {
                return formatted.text();
            }
            int totalPages = InspectorLookup.totalPages(count, safeLimit);
            String pageNav = ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(countResolution));
            return formatted.text() + Color.WHITE + "-----\n" + pageNav + "\n";
        }
        if (pageQuery.end > count && count > 0) {
            return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND);
        }
        return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.THIRD);
    }

    private static void publishBlockInteractionSession(String name, long inspectGeneration, String targetKey,
            int worldId, int x, int y, int z, int safePage, int safeLimit, InspectorLookup.PageCursor lastRowCursor) {
        String history = x + "." + y + "." + z + "." + worldId + ".2." + safeLimit;
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                7, x, y, z, worldId, x, y, z, safePage, safeLimit, null, history, updatedAt);
        LookupThrottle.publish(name, () -> {
            if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
                return;
            }
            ConfigHandler.lookupPage.put(name, safePage);
            ConfigHandler.lookupType.put(name, 7);
            ConfigHandler.lookupCommand.put(name, history);
        });
    }

    public static LookupRaw.BoundSql buildInteractionWhere(int worldId, int x, int y, int z, long checkTime, DatabaseType type) {
        return buildInteractionWhere(worldId, x, y, z, checkTime, 0L, type);
    }

    public static LookupRaw.BoundSql buildInteractionWhere(int worldId, int x, int y, int z, long checkTime, long maxTimeExclusive, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ? AND x = ? AND z = ? AND y = ?").addInt(worldId).addInt(x).addInt(z).addInt(y);
        if (LookupRaw.supportsGridPruning(type, "block")) {
            where.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
        }
        where.append(" AND action = ? AND time >= ?").addInt(LookupActions.INTERACTION).addLong(checkTime);
        if (maxTimeExclusive > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive);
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
                        results.getInt("type"),
                        results.getInt("data"),
                        results.getLong("time"),
                        InspectorLookup.readRolledBack(results, pageQuery)));
            }
        }
        return new FetchResult(rows, hasMore);
    }

    private static final class InteractionRow {
        private final long id;
        private final int userId;
        private final int type;
        private final int data;
        private final long time;
        private final int rolledBack;

        private InteractionRow(long id, int userId, int type, int data, long time, int rolledBack) {
            this.id = id;
            this.userId = userId;
            this.type = type;
            this.data = data;
            this.time = time;
            this.rolledBack = rolledBack;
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
}
