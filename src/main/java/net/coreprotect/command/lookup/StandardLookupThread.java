package net.coreprotect.command.lookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.LookupCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.lookup.PlayerLookup;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupOutputMode;
import net.coreprotect.model.lookup.LookupPage;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.lookup.LookupSummaryPage;
import net.coreprotect.model.lookup.LookupSummaryRow;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.OperationTiming;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;

public class StandardLookupThread implements Runnable {
    private static final int SUMMARY_QUERY_TIMEOUT_SECONDS = 30;
    private final LookupPageCache pages;
    private final LookupSessionStore sessions;
    private final CommandSender player;
    private final LookupResultRenderer renderer;
    private final StandardLookupRequest request;
    private final LookupSession previousSession;
    private final LookupThrottle.Claim claim;
    private final Util.SenderConnection senderConnection;
    private final long sessionGeneration;
    private final String identity;
    private final Object cacheTicket;
    private final LookupSessionStore.Session expectedStoreEntry;
    private final Integer capturedEntityContainerId;
    private final OperationTiming.AsyncTimer timing;

    public StandardLookupThread(CommandSender player, Command command, StandardLookupRequest request, LookupSession previousSession) {
        var owner = CoreProtectRuntime.active().commandState();
        this.pages = owner.lookupPages();
        this.sessions = owner.sessions().lookups();
        this.player = player;
        this.request = request;
        this.previousSession = previousSession;
        this.claim = LookupThrottle.acquire(player, 50);
        this.senderConnection = Util.captureSenderConnection(player);
        this.renderer = new LookupResultRenderer(player, command, request, senderConnection);
        this.timing = OperationTiming.handoff(player, "/hp lookup");
        this.identity = ConfigHandler.sessionIdentity(player);
        synchronized (ConfigHandler.lookupThrottle) {
            this.cacheTicket = claim == null ? null : pages.beginWrite(identity);
            this.sessionGeneration = sessions.generation();
            LookupSessionStore.Session storeEntry = sessions.get(identity);
            this.expectedStoreEntry = (previousSession != null && storeEntry != null && storeEntry.session() == previousSession) ? storeEntry : null;
            if (request != null && request.filters != null && request.filters.actions.contains(LookupActions.INSPECT_CONTAINER)) {
                Integer resolved = previousSession != null ? previousSession.entityContainerId() : LookupCommand.resolveContainerEntityId(identity);
                if (resolved == null && identity != null) {
                    resolved = ConfigHandler.lookupEntityContainer.get(identity);
                }
                this.capturedEntityContainerId = resolved;
            }
            else {
                this.capturedEntityContainerId = null;
            }
        }
    }

    @Override
    public void run() {
        try {
            if (claim == null) {
                sendLookupThrottled();
                return;
            }
            claim.runLookup(this::execute);
        }
        finally {
            if (cacheTicket != null) pages.endWrite(identity, cacheTicket);
            timing.finish();
        }
    }

    public void cancel() {
        try {
            if (claim != null) {
                claim.close();
            }
        }
        finally {
            if (cacheTicket != null) pages.endWrite(identity, cacheTicket);
            timing.finish();
        }
    }

    private void execute() {
        if (!senderConnection.isConnected() || pages != activePages()) {
            return;
        }
        boolean summaryLookup = request.outputMode == LookupOutputMode.SUMMARY;
        if (summaryLookup && !pages.tryBeginSummary()) {
            sendLookupBusy();
            return;
        }
        try {
            if (!CoreProtectRuntime.canAcquireActiveUnscopedRead()) {
                sendLookupBusy();
                return;
            }
            executeWithConnection(summaryLookup);
        }
        finally {
            // Only the acquiring request releases the slot, once, after output and JDBC cleanup.
            if (summaryLookup) {
                pages.endSummary();
            }
        }
    }

    private record ResolvedWorldScope(int scopedWorldId, String scopedWorldName) {
    }

    private record ValidatedUsers(boolean valid, String badUser, List<String> userList, List<String> uuidList) {
    }

    private record LookupExecutionContext(
            String identity,
            int scopedWorldId,
            List<String> userList,
            List<String> uuidList,
            Location finalLocation,
            Integer[] radius,
            boolean restrictWorld,
            EntityLookupContext entityContext,
            int unixtimestamp) {
    }

    private static final class LookupExecutionState {
        private Long[] rowData = new Long[] { 0L, 0L, 0L, 0L, 0L };
        private final long pageStart;
        private long rows;
        private long recordRows;
        private boolean checkRows = true;
        private LookupCursor activeCursor;
        private int activeCursorOffset;
        private long skipProbeAtOrAbove;
        private LookupCursor cursor;
        private List<Lookup.CountMilestone> capturedMilestones;
        private LookupPage lookupPage;
        private boolean totalRowsLowerBound;
        private List<LookupSummaryRow> summaryRows;

        private LookupExecutionState(long pageStart) {
            this.pageStart = pageStart;
        }
    }

    private void executeWithConnection(boolean summaryLookup) {
        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            executeConnectedLookup(connection, summaryLookup);
        }
        catch (Lookup.QueryFailure failure) {
            handleQueryFailure(failure);
        }
        catch (Exception failure) {
            handleUnexpectedFailure(failure);
        }
    }

    private void handleQueryFailure(Lookup.QueryFailure failure) {
        if (failure.getCause() != null) {
            Database.reportDatabaseFailure(failure.getCause());
        }
        sendLookupBusy();
    }

    private void handleUnexpectedFailure(Exception failure) {
        if (failure instanceof SQLException) {
            Database.reportDatabaseFailure(failure);
        }
        else {
            ErrorReporter.report(failure);
        }
        sendLookupBusy();
    }

    private void executeConnectedLookup(Connection connection, boolean summaryLookup) throws Exception {
        if (isStaleSession(identity)) return;
        ResolvedWorldScope worldScope = resolveWorldScope(connection);
        if (worldScope == null) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            configureStatementTimeout(statement, summaryLookup);
            ValidatedUsers validatedUsers = validateLookupUsers(connection);
            if (!validatedUsers.valid()) {
                if (senderConnection.isConnected()) {
                    if (!summaryLookup) claim.close();
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- "
                            + Phrase.build(Phrase.USER_NOT_FOUND, validatedUsers.badUser()));
                }
                return;
            }
            executeValidatedLookup(connection, statement, identity, worldScope, validatedUsers, summaryLookup);
        }
    }

    private boolean isStaleSession(String identity) {
        synchronized (ConfigHandler.lookupThrottle) {
            if (pages != activePages() || sessions.generation() != sessionGeneration || !pages.current(identity, cacheTicket)) {
                return true;
            }
            LookupSessionStore.Session currentStore = ConfigHandler.resolveLookupSession(identity);
            return previousSession != null && (currentStore == null || currentStore.session() != previousSession);
        }
    }

    private ResolvedWorldScope resolveWorldScope(Connection connection) {
        if (connection == null) {
            sendLookupBusy();
            return null;
        }
        int scopedWorldId = request.scope.explicitWorldId;
        String pendingWorldName = request.scope.pendingWorldName;
        if (pendingWorldName == null) {
            return new ResolvedWorldScope(scopedWorldId, null);
        }
        String scopedWorldName = null;
        try {
            int historicalWorldId = WorldUtils.findHistoricalWorldId(pendingWorldName);
            if (historicalWorldId > 0) {
                scopedWorldId = historicalWorldId;
                scopedWorldName = pendingWorldName;
            }
        }
        catch (SQLException e) {
            Database.reportDatabaseFailure(e);
            sendLookupBusy();
            return null;
        }
        if (scopedWorldId <= 0) {
            if (senderConnection.isConnected()) {
                Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, pendingWorldName)).build());
            }
            return null;
        }
        return new ResolvedWorldScope(scopedWorldId, scopedWorldName);
    }

    private static void configureStatementTimeout(Statement statement, boolean summaryLookup) throws SQLException {
        if (summaryLookup) {
            QueryGuard.applyTimeout(statement, SUMMARY_QUERY_TIMEOUT_SECONDS);
        }
        else {
            QueryGuard.applyDefaultTimeout(statement);
        }
    }

    private ValidatedUsers validateLookupUsers(Connection connection) throws SQLException {
        boolean usernameLookup = request.filters.actions.contains(LookupActions.USERNAME);
        ValidatedUsers included = validateIncludedUsers(connection, request.filters.users, usernameLookup);
        return validateExcludedUsers(connection, included);
    }

    private ValidatedUsers validateIncludedUsers(Connection connection, List<String> rollbackUsers,
            boolean usernameLookup) throws SQLException {
        List<String> uuidList = new ArrayList<>();
        boolean exists = false;
        String badUser = "";
        for (String check : rollbackUsers) {
            if ((!check.equals("#global") && !check.equals("#container")) || usernameLookup) {
                exists = UserStatement.findId(connection, check) >= 0;
                if (!exists) {
                    badUser = check;
                    break;
                }
                if (usernameLookup) {
                    addResolvedUuid(connection, check, uuidList);
                }
            }
            else {
                exists = true;
            }
        }
        List<String> userList = usernameLookup ? new ArrayList<>() : rollbackUsers;
        return new ValidatedUsers(exists, badUser, userList, uuidList);
    }

    private static void addResolvedUuid(Connection connection, String user, List<String> uuidList) throws SQLException {
        String uuid = UserStatement.getUuid(connection, user);
        if (uuid != null) {
            uuidList.add(uuid);
        }
    }

    private ValidatedUsers validateExcludedUsers(Connection connection, ValidatedUsers included) throws SQLException {
        if (!included.valid()) {
            return included;
        }
        String badUser = PlayerLookup.findInvalidExcludedUser(connection, request.filters.excludedUsers);
        return badUser == null ? included : new ValidatedUsers(false, badUser, included.userList(), included.uuidList());
    }

    private void executeValidatedLookup(Connection connection, Statement statement, String identity,
            ResolvedWorldScope worldScope, ValidatedUsers validatedUsers, boolean summaryLookup) throws Exception {
        LookupExecutionContext ctx = createExecutionContext(
                connection, identity, worldScope, validatedUsers, summaryLookup);
        LookupExecutionState state = createExecutionState(identity);
        executeQueryByOutputMode(statement, ctx, state);
        if (!senderConnection.isConnected() || isStaleSession(identity)) {
            return;
        }
        dispatchLookupOutput(connection, statement, ctx, state);
    }

    private LookupExecutionContext createExecutionContext(Connection connection, String identity,
            ResolvedWorldScope worldScope, ValidatedUsers validatedUsers, boolean summaryLookup) throws Exception {
        int unixtimestamp = (int) (System.currentTimeMillis() / 1000L);
        Integer[] radius = request.scope.radius();
        Location finalLocation = request.scope.location();
        boolean restrictWorld = radius != null && finalLocation != null;
        int scopedWorldId = worldScope.scopedWorldId();
        if (scopedWorldId > 0) {
            restrictWorld = true;
            String worldName = worldScope.scopedWorldName() != null
                    ? worldScope.scopedWorldName()
                    : WorldUtils.getWorldName(scopedWorldId);
            finalLocation = new Location(Bukkit.getServer().getWorld(worldName),
                    request.scope.x, request.scope.y, request.scope.z);
        }
        else if (finalLocation != null) {
            finalLocation = applyDefaultWorldToLocation(finalLocation);
        }
        EntityLookupContext entityContext = resolveEntityContext(
                connection, identity, finalLocation, radius, summaryLookup);
        return new LookupExecutionContext(identity, scopedWorldId, validatedUsers.userList(),
                validatedUsers.uuidList(), finalLocation, radius, restrictWorld, entityContext, unixtimestamp);
    }

    private Location applyDefaultWorldToLocation(Location finalLocation) {
        World world = Bukkit.getServer().getWorld(WorldUtils.getWorldName(request.scope.worldId));
        if (request.filters.actions.contains(LookupActions.INSPECT_CONTAINER)) {
            finalLocation.setWorld(world);
            return finalLocation;
        }
        return new Location(world, request.scope.x, request.scope.y, request.scope.z);
    }

    private EntityLookupContext resolveEntityContext(Connection connection, String identity,
            Location finalLocation, Integer[] radius, boolean summaryLookup) throws Exception {
        EntityLookupContext emptyContext = EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet());
        if (radius == null || finalLocation == null || finalLocation.getWorld() == null) {
            return emptyContext;
        }
        List<Integer> actions = request.filters.actions;
        boolean includeEntitySpawns = !summaryLookup && request.filters.entityActions.includesAnySpawn(actions, true);
        boolean includeEntityContainers = shouldIncludeEntityContainers(actions);
        boolean includeEntityInteractions = !summaryLookup
                && (actions.isEmpty() || actions.contains(LookupActions.INTERACTION));
        if (!includeEntitySpawns && !includeEntityContainers && !includeEntityInteractions) {
            return emptyContext;
        }
        boolean untimedEntityScope = includeEntityContainers || includeEntityInteractions;
        int entityWorldId = WorldUtils.getWorldId(finalLocation.getWorld().getName());
        long timeStart = request.scope.startTime;
        long timeEnd = request.scope.endTime;
        String entityScopeKey = buildEntityContextScopeKey(
                entityWorldId, radius, untimedEntityScope, timeStart, timeEnd);
        return pages.resolveCachedEntityLookupContext(
                identity,
                sessionGeneration,
                previousSession != null,
                entityScopeKey,
                () -> loadEntityLookupContext(connection, finalLocation, radius, untimedEntityScope, timeStart, timeEnd), cacheTicket);
    }

    private boolean shouldIncludeEntityContainers(List<Integer> actions) {
        return capturedEntityContainerId != null
                || actions.contains(LookupActions.CONTAINER)
                || LookupActions.isInventoryLookup(actions)
                || actions.isEmpty();
    }

    private static EntityLookupContext loadEntityLookupContext(Connection connection, Location entityLocation,
            Integer[] radius, boolean untimedEntityScope, long timeStart, long timeEnd) throws Exception {
        if (untimedEntityScope) {
            return EntitySpawnStatement.loadLookupContext(connection, entityLocation, radius);
        }
        return EntitySpawnStatement.loadLookupContext(connection, entityLocation, radius, timeStart, timeEnd);
    }

    private LookupExecutionState createExecutionState(String identity) {
        long pageStart = ((long) request.page * request.pageSize) - request.pageSize;
        LookupExecutionState state = new LookupExecutionState(pageStart);
        resolveDetailCursorState(identity, state);
        seedCachedRowCounts(state);
        return state;
    }

    private void resolveDetailCursorState(String identity, LookupExecutionState state) {
        if (request.outputMode != LookupOutputMode.DETAIL || request.page <= 1 || previousSession == null) {
            return;
        }
        int branch = LookupRaw.resolveLookupBranch(request.filters.actions, capturedEntityContainerId, true);
        List<Lookup.CountMilestone> cachedMilestones = pages.resolveHistoryMilestones(
                identity, sessionGeneration, previousSession, request.pageSize, branch);
        state.skipProbeAtOrAbove = Lookup.resolveSkipProbeAbove(
                cachedMilestones, state.pageStart + request.pageSize + 1L);
        CursorAnchor candidateAnchor = pages.resolveNearestPriorCursor(
                identity, sessionGeneration, previousSession, request.page, request.pageSize, branch);
        CursorAnchor selectedAnchor = selectCursorAnchor(
                candidateAnchor, state.pageStart, state.skipProbeAtOrAbove);
        if (selectedAnchor != null) {
            state.activeCursor = selectedAnchor.cursor();
            state.activeCursorOffset = selectedAnchor.residualOffset();
            state.cursor = state.activeCursor;
        }
    }

    private void seedCachedRowCounts(LookupExecutionState state) {
        if (state.cursor != null && state.cursor.getTotalRows() >= 0L) {
            state.rowData = previousSession.rowCounts();
            state.rows = state.cursor.getTotalRows();
            state.rowData[4] = state.rows;
            if (state.pageStart < state.rows) {
                state.checkRows = false;
            }
            return;
        }
        if (previousSession != null && request.page > 1 && previousSession.request.outputMode == request.outputMode) {
            applyPreviousSessionRowCounts(state);
        }
    }

    private void applyPreviousSessionRowCounts(LookupExecutionState state) {
        state.rowData = previousSession.rowCounts();
        state.rows = state.rowData[4];
        if (request.outputMode == LookupOutputMode.SUMMARY) {
            state.recordRows = state.rowData[0];
        }
        boolean canSkip = request.outputMode == LookupOutputMode.SUMMARY
                ? canSkipSummaryCountCheck(state.pageStart, state.rows, state.recordRows)
                : state.pageStart < state.rows;
        if (canSkip) {
            state.checkRows = false;
        }
    }

    private void executeQueryByOutputMode(Statement statement, LookupExecutionContext ctx, LookupExecutionState state) {
        boolean isPostgres = ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL();
        if (request.outputMode == LookupOutputMode.DETAIL) {
            executeDetailMode(statement, ctx, state, isPostgres);
        }
        else if (request.outputMode == LookupOutputMode.SUMMARY) {
            executeSummaryMode(statement, ctx, state, isPostgres);
        }
        else if (state.checkRows) {
            state.rows = countTotalLookupRows(statement, ctx, state.rowData);
            state.rowData[4] = state.rows;
        }
        if (state.lookupPage == null) {
            state.cursor = null;
        }
    }

    private void executeDetailMode(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state, boolean isPostgres) {
        Long[] previousCounts = resolvePreviousDetailCounts();
        long cachedTotal = previousCounts != null ? previousCounts[4] : 0L;
        boolean cachedLowerBound = isPostgres && previousCounts != null && previousCounts[3] == 1L;
        LookupRaw.EntitySpawnCache sharedEntitySpawnCache = isPostgres
                ? LookupRaw.newEntitySpawnCache(request.scope.startTime, request.scope.endTime)
                : null;
        state.lookupPage = Lookup.detailPage(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, request.filters.messages,
                ctx.entityContext, ctx.finalLocation, ctx.radius, state.rowData,
                request.scope.startTime, request.scope.endTime, (int) state.pageStart, request.pageSize,
                ctx.restrictWorld, capturedEntityContainerId, request.rollbackState,
                state.activeCursor, state.activeCursorOffset, ctx.scopedWorldId, request.page,
                sharedEntitySpawnCache, state.skipProbeAtOrAbove);
        applyDetailTotalResolution(
                statement, ctx, state, isPostgres, cachedTotal, cachedLowerBound, sharedEntitySpawnCache);
    }

    private Long[] resolvePreviousDetailCounts() {
        if (previousSession != null && previousSession.request.outputMode == LookupOutputMode.DETAIL) {
            return previousSession.rowCounts();
        }
        return null;
    }

    private void applyDetailTotalResolution(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state, boolean isPostgres, long cachedTotal, boolean cachedLowerBound,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache) {
        LookupPage lookupPage = state.lookupPage;
        long pageFloor = lookupPage.getTotalRows();
        long pageEndRows = state.pageStart + lookupPage.getRows().size();
        boolean emptyOutOfRange = lookupPage.getRows().isEmpty() && state.pageStart > 0L;
        long effectiveCachedTotal = (emptyOutOfRange && cachedTotal > state.pageStart) ? 0L : cachedTotal;
        boolean effectiveCachedLowerBound = effectiveCachedTotal > 0L && cachedLowerBound;
        LookupCursor pageTailCursor = lookupPage.getNextCursor();
        List<Lookup.CountMilestone> pageMilestones = isPostgres ? new ArrayList<>(6) : null;
        DetailTotalResolution resolution = resolveDetailTotalCount(
                isPostgres,
                pageTailCursor != null,
                emptyOutOfRange,
                pageFloor,
                pageEndRows,
                effectiveCachedTotal,
                effectiveCachedLowerBound,
                () -> countDetailRowsForPagination(
                        statement, ctx, state.rowData, sharedEntitySpawnCache, pageMilestones),
                buildFrontierCountSupplier(statement, ctx, pageTailCursor, sharedEntitySpawnCache));
        if (pageMilestones != null && !pageMilestones.isEmpty()) {
            state.capturedMilestones = pageMilestones;
        }
        applyResolvedDetailCounts(state, resolution, pageTailCursor, isPostgres);
    }

    private Lookup.CountResult countDetailRowsForPagination(Statement statement, LookupExecutionContext ctx,
            Long[] rowData, LookupRaw.EntitySpawnCache sharedEntitySpawnCache,
            List<Lookup.CountMilestone> pageMilestones) {
        return Lookup.countLookupRowsForPagination(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, request.filters.messages,
                ctx.entityContext, ctx.finalLocation, ctx.radius, rowData,
                request.scope.startTime, request.scope.endTime, ctx.restrictWorld, true,
                capturedEntityContainerId, request.rollbackState, ctx.scopedWorldId,
                sharedEntitySpawnCache, pageMilestones);
    }

    private java.util.function.IntFunction<Lookup.CountResult> buildFrontierCountSupplier(Statement statement,
            LookupExecutionContext ctx, LookupCursor pageTailCursor,
            LookupRaw.EntitySpawnCache sharedEntitySpawnCache) {
        if (pageTailCursor == null) {
            return null;
        }
        return remainingCap -> Lookup.countLookupRowsAfterCursor(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, request.filters.messages,
                ctx.entityContext, ctx.finalLocation, ctx.radius,
                request.scope.startTime, request.scope.endTime, ctx.restrictWorld, true,
                capturedEntityContainerId, request.rollbackState, ctx.scopedWorldId,
                pageTailCursor, remainingCap, sharedEntitySpawnCache);
    }

    private static void applyResolvedDetailCounts(LookupExecutionState state, DetailTotalResolution resolution,
            LookupCursor pageTailCursor, boolean isPostgres) {
        state.rows = resolution.rows();
        state.totalRowsLowerBound = resolution.lowerBound();
        if (isPostgres) {
            state.rowData[4] = state.rows;
            state.rowData[3] = state.totalRowsLowerBound ? 1L : 0L;
        }
        else {
            state.rowData[4] = state.totalRowsLowerBound
                    ? Math.max(state.rows, (long) LookupRaw.COUNT_CAP + 1L)
                    : state.rows;
        }
        state.cursor = pageTailCursor == null
                ? null
                : new LookupCursor(pageTailCursor.getPage(), pageTailCursor.getPageSize(),
                        pageTailCursor.getTime(), pageTailCursor.getSource(), pageTailCursor.getRowId(),
                        pageTailCursor.isOrderByTime(), state.rowData[4], pageTailCursor.getLookupBranch());
    }

    private void executeSummaryMode(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state, boolean isPostgres) {
        String summaryScopeKey = buildSummaryScopeKey(ctx.scopedWorldId, ctx.restrictWorld, ctx.radius,
                request.scope.startTime, request.scope.endTime, request.rollbackState, capturedEntityContainerId,
                request.filters.actions, request.filters.entityActions, ctx.userList,
                request.filters.excludedUsers, request.filters.includedBlocks, request.filters.excludedBlocks);
        SummaryCacheSlice cachedSummary = pages.resolveCachedSummarySlice(
                ctx.identity, sessionGeneration, previousSession != null,
                summaryScopeKey, (int) state.pageStart, request.pageSize);
        if (cachedSummary != null) {
            state.rows = cachedSummary.totalGroups();
            state.recordRows = cachedSummary.totalRecordRows();
            state.summaryRows = cachedSummary.pageRows();
            storeSummaryRowData(state);
            return;
        }
        boolean withinCacheWindow = state.pageStart + request.pageSize <= LookupPageCache.MAX_CACHED_SUMMARY_GROUPS;
        if (state.checkRows || (withinCacheWindow && supportsSummaryWindow(statement, isPostgres))) {
            querySummaryCountsAndPage(statement, ctx, state, isPostgres, withinCacheWindow, summaryScopeKey);
        }
    }

    private static boolean supportsSummaryWindow(Statement statement, boolean isPostgres) {
        return isPostgres || Lookup.supportsSummaryWindowFunctions(statement);
    }

    private void querySummaryCountsAndPage(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state, boolean isPostgres, boolean withinCacheWindow, String summaryScopeKey) {
        state.rows = 0L;
        long previousSummaryRecordRows = resolvePreviousSummaryRecordRows();
        boolean supportsWindow = supportsSummaryWindow(statement, isPostgres);
        if (supportsWindow && withinCacheWindow) {
            long[] summaryRecordRows = new long[1];
            LookupSummaryPage summaryPage = performSummaryPageQuery(
                    statement, ctx, 0, LookupPageCache.MAX_CACHED_SUMMARY_GROUPS, summaryRecordRows);
            state.rows = summaryPage.getTotalRows();
            state.recordRows = summaryRecordRows[0];
            pages.putCachedSummaryResult(ctx.identity, sessionGeneration, summaryScopeKey,
                    summaryPage.getRows(), state.rows, state.recordRows, cacheTicket);
            state.summaryRows = LookupPageCache.sliceSummaryRows(summaryPage.getRows(), (int) state.pageStart, request.pageSize);
        }
        else if (isPostgres || (state.pageStart == 0 && supportsWindow)) {
            queryWindowedSummaryPage(statement, ctx, state, previousSummaryRecordRows);
        }
        else {
            queryFallbackSummaryCounts(statement, ctx, state);
        }
        storeSummaryRowData(state);
    }

    private long resolvePreviousSummaryRecordRows() {
        if (previousSession != null && previousSession.request.outputMode == LookupOutputMode.SUMMARY) {
            return previousSession.rowCounts()[0];
        }
        return 0L;
    }

    private void queryWindowedSummaryPage(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state, long previousSummaryRecordRows) {
        long[] summaryRecordRows = new long[1];
        LookupSummaryPage summaryPage = performSummaryPageQuery(
                statement, ctx, (int) state.pageStart, request.pageSize, summaryRecordRows);
        state.rows = summaryPage.getTotalRows();
        state.summaryRows = summaryPage.getRows();
        state.recordRows = summaryRecordRows[0];
        if (state.rows == 0L && state.pageStart > 0L) {
            state.rows = countSummaryGroups(statement, ctx);
            state.recordRows = resolveSummaryRecordRows(state.rows, state.recordRows, previousSummaryRecordRows);
        }
    }

    private void queryFallbackSummaryCounts(Statement statement, LookupExecutionContext ctx,
            LookupExecutionState state) {
        state.recordRows = countTotalLookupRows(statement, ctx, state.rowData);
        if (state.recordRows > 0) {
            state.rows = countSummaryGroups(statement, ctx);
        }
    }

    private static void storeSummaryRowData(LookupExecutionState state) {
        state.rowData[0] = state.recordRows;
        state.rowData[1] = 0L;
        state.rowData[2] = 0L;
        state.rowData[3] = 0L;
        state.rowData[4] = state.rows;
    }

    private LookupSummaryPage performSummaryPageQuery(Statement statement, LookupExecutionContext ctx,
            int limitOffset, int limitCount, long[] summaryRecordRows) {
        return Lookup.performSummaryLookupPage(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, ctx.entityContext,
                ctx.finalLocation, ctx.radius, request.scope.startTime, request.scope.endTime,
                limitOffset, limitCount, ctx.restrictWorld, capturedEntityContainerId,
                request.rollbackState, ctx.scopedWorldId, true, summaryRecordRows);
    }

    private long countSummaryGroups(Statement statement, LookupExecutionContext ctx) {
        return Lookup.countSummaryRows(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, ctx.entityContext,
                ctx.finalLocation, ctx.radius, request.scope.startTime, request.scope.endTime,
                ctx.restrictWorld, capturedEntityContainerId, request.rollbackState, ctx.scopedWorldId, true);
    }

    private long countTotalLookupRows(Statement statement, LookupExecutionContext ctx, Long[] rowData) {
        return Lookup.countLookupRows(statement, player, ctx.uuidList, ctx.userList,
                request.filters.includedBlocks, request.filters.excludedBlocks, request.filters.excludedUsers,
                request.filters.actions, request.filters.entityActions, request.filters.messages,
                ctx.entityContext, ctx.finalLocation, ctx.radius, rowData,
                request.scope.startTime, request.scope.endTime, ctx.restrictWorld, true,
                capturedEntityContainerId, request.rollbackState, ctx.scopedWorldId, true);
    }

    private void dispatchLookupOutput(Connection connection, Statement statement,
            LookupExecutionContext ctx, LookupExecutionState state) throws Exception {
        if (request.outputMode == LookupOutputMode.COUNT) {
            finishAndOutputRowCount(ctx, state);
            return;
        }
        if (request.outputMode == LookupOutputMode.SUMMARY && canRenderSummaryPage(state)) {
            finishAndOutputSummary(connection, statement, ctx, state);
            return;
        }
        if (canRenderDetailPage(state)) {
            finishAndOutputDetailPage(connection, ctx, state);
            return;
        }
        finishAndOutputEmptyResult(ctx, state);
    }

    private static boolean canRenderSummaryPage(LookupExecutionState state) {
        return state.pageStart < state.rows || (state.pageStart == 0 && state.recordRows > 0);
    }

    private static boolean canRenderDetailPage(LookupExecutionState state) {
        return state.pageStart < state.rows && state.lookupPage != null && !state.lookupPage.getRows().isEmpty();
    }

    private void finishAndOutputRowCount(LookupExecutionContext ctx, LookupExecutionState state) {
        saveSession(ctx.scopedWorldId, state.rowData, state.cursor, capturedEntityContainerId);
        claim.close();
        boolean countLowerBound = state.rows > LookupRaw.COUNT_CAP;
        renderer.outputRowCount(countLowerBound ? LookupRaw.COUNT_CAP : state.rows, countLowerBound);
    }

    private void finishAndOutputSummary(Connection connection, Statement statement,
            LookupExecutionContext ctx, LookupExecutionState state) {
        List<LookupSummaryRow> summaryRows = state.summaryRows;
        if (summaryRows == null) {
            summaryRows = state.rows > 0
                    ? Lookup.performSummaryLookup(statement, player, ctx.uuidList, ctx.userList,
                            request.filters.includedBlocks, request.filters.excludedBlocks,
                            request.filters.excludedUsers, request.filters.actions,
                            request.filters.entityActions, ctx.entityContext, ctx.finalLocation,
                            ctx.radius, request.scope.startTime, request.scope.endTime,
                            (int) state.pageStart, request.pageSize, ctx.restrictWorld,
                            capturedEntityContainerId, request.rollbackState, ctx.scopedWorldId, true)
                    : Collections.emptyList();
        }
        if (!senderConnection.isConnected()) {
            return;
        }
        saveSession(ctx.scopedWorldId, state.rowData, state.cursor, capturedEntityContainerId);
        renderer.outputSummary(connection, summaryRows, state.rows, state.recordRows);
    }

    private void finishAndOutputEmptyResult(LookupExecutionContext ctx, LookupExecutionState state) {
        if (!senderConnection.isConnected()) {
            return;
        }
        boolean hasAnyResults = state.rows > 0
                || (request.outputMode == LookupOutputMode.SUMMARY && state.recordRows > 0);
        saveSession(ctx.scopedWorldId, state.rowData, state.cursor, capturedEntityContainerId, state.capturedMilestones);
        if (request.outputMode != LookupOutputMode.SUMMARY) claim.close();
        String message = hasAnyResults
                ? Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST)
                : Phrase.build(Phrase.NO_RESULTS);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }

    private void finishAndOutputDetailPage(Connection connection, LookupExecutionContext ctx,
            LookupExecutionState state) throws Exception {
        List<String[]> lookupList = state.lookupPage.getRows();
        var entityDisplayLocations = LookupResultRenderer.resolveEntityDisplayLocations(connection, lookupList);
        if (!senderConnection.isConnected()) {
            return;
        }
        saveSession(ctx.scopedWorldId, state.rowData, state.cursor, capturedEntityContainerId, state.capturedMilestones);
        claim.close();
        renderer.outputDetail(connection, lookupList, entityDisplayLocations, state.rows,
                state.totalRowsLowerBound, state.cursor, state.pageStart, ctx.unixtimestamp);
    }

    private void sendLookupBusy() {
        if (senderConnection.isConnected() && pages == activePages() && pages.current(identity, cacheTicket)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
        }
    }

    private void sendLookupThrottled() {
        if (senderConnection.isConnected()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
        }
    }

    private void saveSession(int scopedWorldId, Long[] rowData, LookupCursor cursor, Integer entityContainerId) {
        saveSession(scopedWorldId, rowData, cursor, entityContainerId, null);
    }

    private void saveSession(int scopedWorldId, Long[] rowData, LookupCursor cursor, Integer entityContainerId,
            List<Lookup.CountMilestone> countMilestones) {
        if (!senderConnection.isConnected()) {
            return;
        }
        String name = ConfigHandler.sessionIdentity(player);
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        LookupSession session = new LookupSession(request.forSession(scopedWorldId), rowData, cursor, updatedAt, entityContainerId);
        LookupThrottle.publish(name, () -> {
            if (pages != activePages() || !pages.current(name, cacheTicket) || sessions != ConfigHandler.lookupSessionStore()) {
                return;
            }
            if (previousSession == null) {
                if (!sessions.putIfCurrent(sessionGeneration, name, session, entityContainerId, updatedAt)) {
                    return;
                }
            }
            else if (expectedStoreEntry != null) {
                if (!sessions.replaceIfCurrent(sessionGeneration, name, expectedStoreEntry, session, entityContainerId, updatedAt)) {
                    return;
                }
            }
            else if (ConfigHandler.lookupSessions.get(name) != previousSession
                    || !sessions.putIfCurrent(sessionGeneration, name, session, entityContainerId, updatedAt)) {
                return;
            }
            ConfigHandler.lookupSessions.put(name, session);
            ConfigHandler.lookupType.put(name, LookupSession.STANDARD_LOOKUP);
            pages.recordHistoryCursor(name, sessionGeneration, previousSession, session, cursor,
                    request.pageSize, LookupRaw.resolveLookupBranch(request.filters.actions, entityContainerId, true),
                    countMilestones);
            if (request.filters.actions.contains(LookupActions.INSPECT_CONTAINER)) {
                if (entityContainerId != null) {
                    ConfigHandler.lookupEntityContainer.put(name, entityContainerId);
                }
                else {
                    ConfigHandler.lookupEntityContainer.remove(name);
                }
            }
        });
    }

    private static LookupPageCache activePages() {
        return CoreProtectRuntime.active().commandState().lookupPages();
    }

    public record CursorAnchor(LookupCursor cursor, int residualOffset) {
    }

    public static LookupCursor resolveHistoryCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch) {
        return activePages().resolveHistoryCursor(identity, generation, previousSession, targetPage, pageSize, branch);
    }

    public static CursorAnchor resolveNearestPriorCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch) {
        return activePages().resolveNearestPriorCursor(identity, generation, previousSession, targetPage, pageSize, branch);
    }

    public static CursorAnchor selectCursorAnchor(CursorAnchor candidate, long pageStart, long skipProbeAtOrAbove) {
        if (candidate == null) {
            return null;
        }
        if (candidate.residualOffset() == 0) {
            return candidate;
        }
        if (skipProbeAtOrAbove <= 0L
                || candidate.cursor().getTime() <= skipProbeAtOrAbove
                || candidate.residualOffset() <= pageStart / 2L) {
            return candidate;
        }
        return null;
    }

    public static List<Lookup.CountMilestone> resolveHistoryMilestones(String identity, long generation,
            LookupSession previousSession, int pageSize, int branch) {
        return activePages().resolveHistoryMilestones(identity, generation, previousSession, pageSize, branch);
    }

    public static void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch) {
        activePages().recordHistoryCursor(identity, generation, previousSession, newSession, nextCursor, pageSize, branch);
    }

    public static void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch,
            List<Lookup.CountMilestone> countMilestones) {
        activePages().recordHistoryCursor(identity, generation, previousSession, newSession, nextCursor,
                pageSize, branch, countMilestones);
    }

    public static void clearCursorHistoryForTesting() {
        activePages().clearCursorHistory();
    }

    @FunctionalInterface
    public interface EntityContextLoader {
        EntityLookupContext load() throws Exception;
    }

    public static String buildEntityContextScopeKey(int worldId, Integer[] radius, boolean untimed, long startTime, long endTime) {
        return worldId + ":" + radius[1] + ":" + radius[2] + ":" + radius[3] + ":" + radius[4] + ":" + radius[5] + ":" + radius[6]
                + ":" + (untimed ? "0:0" : (startTime + ":" + endTime));
    }

    public static EntityLookupContext resolveCachedEntityLookupContext(String identity, long generation,
            boolean allowCacheHit, String scopeKey, EntityContextLoader loader) throws Exception {
        return activePages().resolveCachedEntityLookupContext(identity, generation, allowCacheHit, scopeKey, loader);
    }

    public static void clearEntityContextCacheForTesting() {
        activePages().clearEntityContexts();
    }

    public record SummaryCacheSlice(List<LookupSummaryRow> pageRows, long totalGroups, long totalRecordRows) {
    }

    public static String buildSummaryScopeKey(int scopedWorldId, boolean restrictWorld, Integer[] radius,
            long startTime, long endTime, LookupRollbackState rollbackState, Integer entityContainerId,
            List<Integer> actions, EntityActionFilter entityActionFilter, List<String> users,
            List<String> excludedUsers, List<Object> includedBlocks, Map<Object, Boolean> excludedBlocks) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(scopedWorldId).append('|').append(restrictWorld).append('|');
        if (radius != null) {
            for (int i = 0; i < radius.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(radius[i]);
            }
        }
        sb.append('|').append(startTime).append('|').append(endTime)
                .append('|').append(rollbackState)
                .append('|').append(entityContainerId)
                .append('|').append(actions)
                .append('|').append(entityActionFilter)
                .append('|').append(users)
                .append('|').append(excludedUsers)
                .append('|').append(includedBlocks)
                .append('|').append(excludedBlocks == null ? null : excludedBlocks.keySet());
        return sb.toString();
    }

    public static SummaryCacheSlice resolveCachedSummarySlice(String identity, long generation, boolean allowCacheHit,
            String scopeKey, int pageStart, int pageSize) {
        return activePages().resolveCachedSummarySlice(identity, generation, allowCacheHit, scopeKey, pageStart, pageSize);
    }

    public static void putCachedSummaryResult(String identity, long generation, String scopeKey,
            List<LookupSummaryRow> groups, long totalGroups, long totalRecordRows) {
        activePages().putCachedSummaryResult(identity, generation, scopeKey, groups, totalGroups, totalRecordRows);
    }

    public static void clearSummaryCacheForTesting() {
        activePages().clearSummaries();
    }

    public record DetailTotalResolution(long rows, boolean lowerBound) {
    }

    public static boolean canSkipSummaryCountCheck(long pageStart, long cachedRows, long cachedRecordRows) {
        return LookupCountPolicy.canSkipSummaryCountCheck(pageStart, cachedRows, cachedRecordRows);
    }

    public static long resolveSummaryRecordRows(long summaryRows, long pageRecordRows, long previousRecordRows) {
        return LookupCountPolicy.resolveSummaryRecordRows(summaryRows, pageRecordRows, previousRecordRows);
    }

    public static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, long pageFloor,
            long cachedTotal, boolean cachedLowerBound, java.util.function.LongSupplier countLookupRowsSupplier) {
        return LookupCountPolicy.resolveDetailTotal(isPostgres, hasMore, pageFloor, cachedTotal, cachedLowerBound, countLookupRowsSupplier);
    }

    public static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, java.util.function.LongSupplier countLookupRowsSupplier) {
        return LookupCountPolicy.resolveDetailTotal(isPostgres, hasMore, emptyOutOfRange, pageFloor,
                cachedTotal, cachedLowerBound, countLookupRowsSupplier);
    }

    public static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, java.util.function.Supplier<Lookup.CountResult> countSupplier) {
        return LookupCountPolicy.resolveDetailTotalCount(isPostgres, hasMore, emptyOutOfRange, pageFloor,
                cachedTotal, cachedLowerBound, countSupplier);
    }

    public static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long pageEndRows, long cachedTotal, boolean cachedLowerBound,
            java.util.function.Supplier<Lookup.CountResult> countSupplier,
            java.util.function.IntFunction<Lookup.CountResult> frontierCountSupplier) {
        return LookupCountPolicy.resolveDetailTotalCount(isPostgres, hasMore, emptyOutOfRange, pageFloor,
                pageEndRows, cachedTotal, cachedLowerBound, countSupplier, frontierCountSupplier);
    }

    // Keep existing callers source-compatible while formatting stays in the renderer.
    public static String formatCount(long rows) {
        return LookupResultRenderer.formatCount(rows);
    }

    public static String formatCountLowerBound(long rows) {
        return LookupResultRenderer.formatCountLowerBound(rows);
    }

    static String inventoryTypeName(Material filteredType, int typeId, int data) {
        return LookupResultRenderer.inventoryTypeName(filteredType, typeId, data);
    }

    static String makeGivableLookupToken(CommandSender viewer, byte[] metadata, int dtype, int amount, Material fallbackMaterial, String sourceInfo) {
        return LookupResultRenderer.makeGivableLookupToken(viewer, metadata, dtype, amount, fallbackMaterial, sourceInfo);
    }

    static Integer makeGivableLookupItem(byte[] metadata, int dtype, int amount, Material fallbackMaterial) {
        return LookupResultRenderer.makeGivableLookupItem(metadata, dtype, amount, fallbackMaterial);
    }

    static String stripMinecraftNamespace(String name) {
        return LookupResultRenderer.stripMinecraftNamespace(name);
    }
}
