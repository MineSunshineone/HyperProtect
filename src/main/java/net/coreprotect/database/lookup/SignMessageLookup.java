package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.bukkit.Location;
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
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class SignMessageLookup {

    private static final Pattern HEX_FORMATTING = Pattern.compile("§x(§[a-fA-F0-9]){6}");

    public static String actorAndSeparator(String actorDisplay, int rolledBack) {
        String strike = MaterialUtils.rolledBack(rolledBack, false) == 1 ? Color.STRIKETHROUGH : "";
        return Color.DARK_AQUA + strike + actorDisplay + Color.WHITE + ": " + strike;
    }

    public static String stripHexFormatting(String message) {
        return message == null ? "" : HEX_FORMATTING.matcher(message).replaceAll("");
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit) {
        return performLookup(command, statement, l, commandSender, page, limit, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, long inspectGeneration) {
        List<String> result = new ArrayList<>();

        try {
            if (l == null || l.getWorld() == null) {
                return result;
            }

            String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            int x = l.getBlockX();
            int y = l.getBlockY();
            int z = l.getBlockZ();
            long time = System.currentTimeMillis() / 1000L;
            int worldId = WorldUtils.getWorldId(l.getWorld().getName());

            String columns = "rowid as id,time," + type.getUserColumn() + ",face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8,rolled_back";
            String index = WorldUtils.getWidIndex("sign");
            String order = InspectorLookup.descendingEventOrder(type);
            SignQueryContext ctx = new SignQueryContext(worldId, x, y, z, index, columns, order, type);

            String name = ConfigHandler.sessionIdentity(commandSender);
            TablePrefix prefix = TablePrefix.current();
            String targetKey = "sign:" + worldId + ":" + x + ":" + y + ":" + z;
            InspectorLookup.PageCursor seek = InspectorLookup.resume(name, inspectGeneration, targetKey, safePage, safeLimit, type);

            SignPageExecution pageExecution = executeSignLookupPage(statement, ctx, time, safePage, safeLimit, prefix, seek);
            List<SignRow> fetchedRows = pageExecution.rows();
            boolean hasMore = pageExecution.hasMore();
            int rowsRead = fetchedRows.size();

            boolean found = appendSignLookupRows(statement, commandSender, resolvedCommand, ctx, time, fetchedRows, result);
            InspectorLookup.PageCursor lastRowCursor = buildLastSignCursor(fetchedRows, hasMore);
            InspectorLookup.CountResolution countResolution = InspectorLookup.resolveTotalCount(
                    statement, pageExecution.pageQuery(), rowsRead, hasMore, name, targetKey, time, 0L, true, lastRowCursor,
                    (minTime, maxTimeExclusive, capLimit, cursor) -> InspectorLookup.buildCountSql("sign", index,
                            buildSignWhere(worldId, x, y, z, minTime, maxTimeExclusive, type), capLimit, cursor, prefix, type));
            appendSignPaginationOrEmpty(result, found, countResolution, pageExecution.pageQuery(), resolvedCommand, safePage, safeLimit);
            publishSignLookupSession(name, inspectGeneration, targetKey, worldId, x, y, z, safePage, safeLimit, lastRowCursor);
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    private record SignQueryContext(int worldId, int x, int y, int z,
            String index, String columns, String order, DatabaseType type) {
    }

    private record SignPageExecution(InspectorLookup.PreparedPage pageQuery, List<SignRow> rows, boolean hasMore) {
    }

    private static InspectorLookup.PageCursor buildLastSignCursor(List<SignRow> rows, boolean hasMore) {
        if (!hasMore || rows.isEmpty()) {
            return null;
        }
        SignRow last = rows.get(rows.size() - 1);
        return new InspectorLookup.PageCursor(last.time, last.id);
    }

    private static SignPageExecution executeSignLookupPage(Statement statement, SignQueryContext ctx, long nowSeconds,
            int safePage, int safeLimit, TablePrefix prefix, InspectorLookup.PageCursor seek) throws SQLException {
        LookupRaw.BoundSql where = buildSignWhere(ctx.worldId, ctx.x, ctx.y, ctx.z, 0L, ctx.type);
        InspectorLookup.PreparedPage pageQuery = InspectorLookup.buildPage("sign", ctx.index, where,
                ctx.columns, ctx.order, true, false, safePage, safeLimit, -1, prefix, ctx.type, seek);
        if (ctx.type.isPostgreSQL() && seek == null) {
            SignPageExecution pgExecution = probePostgresSignPage(statement, ctx, nowSeconds, safePage, safeLimit, pageQuery);
            if (pgExecution != null) {
                return pgExecution;
            }
        }
        FetchResult fullResult = fetchSignRows(statement, pageQuery, safeLimit);
        return new SignPageExecution(pageQuery, fullResult.rows, fullResult.hasMore);
    }

    private static SignPageExecution probePostgresSignPage(Statement statement, SignQueryContext ctx, long nowSeconds,
            int safePage, int safeLimit, InspectorLookup.PreparedPage defaultPageQuery) throws SQLException {
        if (safePage == 1) {
            InspectorLookup.SlicePage<SignRow> slicePage = InspectorLookup.fetchDisjointPageOne(
                    nowSeconds, 0L, safeLimit, (minT, maxExcl, remaining) -> {
                        LookupRaw.BoundSql sliceWhere = buildSignWhere(ctx.worldId, ctx.x, ctx.y, ctx.z, minT, maxExcl, ctx.type);
                        InspectorLookup.PreparedPage sliceQuery = InspectorLookup.preparePage("sign", ctx.index,
                                sliceWhere, ctx.columns, ctx.order, true, 1, remaining);
                        FetchResult sliceRes = fetchSignRows(statement, sliceQuery, remaining);
                        return new InspectorLookup.SlicePage<>(sliceRes.rows, sliceRes.hasMore);
                    });
            return new SignPageExecution(defaultPageQuery, slicePage.rows(), slicePage.hasMore());
        }
        for (long probeTime : net.coreprotect.database.Lookup.steppedProbeStarts(nowSeconds, 0L, false)) {
            LookupRaw.BoundSql probeWhere = buildSignWhere(ctx.worldId, ctx.x, ctx.y, ctx.z, probeTime, ctx.type);
            InspectorLookup.PreparedPage probePage = InspectorLookup.preparePage("sign", ctx.index,
                    probeWhere, ctx.columns, ctx.order, true, safePage, safeLimit);
            FetchResult probeResult = fetchSignRows(statement, probePage, safeLimit);
            if (probeResult.hasMore) {
                return new SignPageExecution(probePage, probeResult.rows, true);
            }
        }
        return null;
    }

    private static boolean appendSignLookupRows(Statement statement, CommandSender commandSender, String command,
            SignQueryContext ctx, long nowSeconds, List<SignRow> fetchedRows, List<String> result) throws Exception {
        UserStatement.prefetchNames(statement.getConnection(), fetchedRows, row -> row.userId);
        boolean found = false;
        for (SignRow row : fetchedRows) {
            String parsedMessage = HEX_FORMATTING.matcher(row.message).replaceAll("");
            String resultUser = UserStatement.getName(statement.getConnection(), row.userId);
            String timeAgo = ChatUtils.getTimeSince(row.time, nowSeconds, true);
            if (!found) {
                TeleportCommand.recordLookupCoordinate(commandSender, ctx.worldId, ctx.x, ctx.y, ctx.z);
                result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.SIGN_HEADER)
                        + Color.WHITE + " ----- " + ChatUtils.getCoordinates(command, ctx.worldId, ctx.x, ctx.y, ctx.z, false, false));
                found = true;
            }
            String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
            result.add(timeAgo + Color.WHITE + " - " + actorAndSeparator(actorDisplay, row.rolledBack) + "\n" + parsedMessage);
            PluginChannelListener.getInstance().sendMessageData(commandSender, row.time, resultUser, row.message, true, ctx.x, ctx.y, ctx.z, ctx.worldId);
        }
        return found;
    }

    private static void appendSignPaginationOrEmpty(List<String> result, boolean found,
            InspectorLookup.CountResolution countResolution, InspectorLookup.PreparedPage pageQuery,
            String command, int safePage, int safeLimit) {
        long count = countResolution.count();
        if (found) {
            if (count > safeLimit) {
                int totalPages = InspectorLookup.totalPages(count, safeLimit);
                result.add(Color.WHITE + "-----");
                result.add(ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(countResolution)));
            }
            return;
        }
        if (pageQuery.end > count && count > 0) {
            result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND));
        }
        else {
            result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FOURTH));
        }
    }

    private static void publishSignLookupSession(String name, long inspectGeneration, String targetKey,
            int worldId, int x, int y, int z, int safePage, int safeLimit, InspectorLookup.PageCursor lastRowCursor) {
        String history = x + "." + y + "." + z + "." + worldId + ".8." + safeLimit;
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                8, x, y, z, worldId, x, y, z, safePage, safeLimit, null, history, updatedAt);
        LookupThrottle.publish(name, () -> {
            if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, InspectorLookup.withTail(inspectSession, targetKey, lastRowCursor))) {
                return;
            }
            ConfigHandler.lookupType.put(name, 8);
            ConfigHandler.lookupPage.put(name, safePage);
            ConfigHandler.lookupCommand.put(name, history);
        });
    }

    public static LookupRaw.BoundSql buildSignWhere(int worldId, int x, int y, int z, DatabaseType type) {
        return buildSignWhere(worldId, x, y, z, 0L, type);
    }

    public static LookupRaw.BoundSql buildSignWhere(int worldId, int x, int y, int z, long minTime, DatabaseType type) {
        return buildSignWhere(worldId, x, y, z, minTime, 0L, type);
    }

    public static LookupRaw.BoundSql buildSignWhere(int worldId, int x, int y, int z, long minTime, long maxTimeExclusive, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ? AND x = ? AND z = ? AND y = ? AND ")
                .addInt(worldId).addInt(x).addInt(z).addInt(y);
        where.appendIntList("action", new int[] { SignActions.PLACE, SignActions.EDIT }, false, type);
        where.append(" AND ").append(SignLookupText.HAS_VISIBLE_TEXT);
        if (minTime > 0L) {
            where.append(" AND time >= ?").addLong(minTime);
        }
        if (maxTimeExclusive > 0L) {
            where.append(" AND time < ?").addLong(maxTimeExclusive);
        }
        return where.build();
    }

    private static FetchResult fetchSignRows(Statement statement, InspectorLookup.PreparedPage pageQuery, int safeLimit) throws SQLException {
        List<SignRow> rows = new ArrayList<>(safeLimit);
        boolean hasMore = false;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            while (results.next()) {
                if (rows.size() >= safeLimit) {
                    hasMore = true;
                    break;
                }
                long resultId = results.getLong("id");
                long resultTime = results.getLong("time");
                int resultUserId = results.getInt("user");
                boolean isFront = results.getInt("face") == 0;
                String message = SignLookupText.read(results, isFront);
                int rolledBack = InspectorLookup.readRolledBack(results, pageQuery);
                rows.add(new SignRow(resultId, resultTime, resultUserId, message, rolledBack));
            }
        }
        return new FetchResult(rows, hasMore);
    }

    private static final class SignRow {
        private final long id;
        private final long time;
        private final int userId;
        private final String message;
        private final int rolledBack;

        private SignRow(long id, long time, int userId, String message, int rolledBack) {
            this.id = id;
            this.time = time;
            this.userId = userId;
            this.message = message;
            this.rolledBack = rolledBack;
        }
    }

    private static final class FetchResult {
        private final List<SignRow> rows;
        private final boolean hasMore;

        private FetchResult(List<SignRow> rows, boolean hasMore) {
            this.rows = rows;
            this.hasMore = hasMore;
        }
    }
}
