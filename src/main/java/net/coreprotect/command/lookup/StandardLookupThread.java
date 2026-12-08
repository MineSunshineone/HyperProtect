package net.coreprotect.command.lookup;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.command.GiveCommand;
import net.coreprotect.command.LookupCommand;
import net.coreprotect.command.TeleportCommand;
import net.coreprotect.command.ui.LookupBuilderUi;
import net.coreprotect.command.ui.LookupResultUi;
import net.coreprotect.command.ui.UiAction;
import net.coreprotect.command.ui.UiBodyLine;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiDeliveryMode;
import net.coreprotect.command.ui.UiFilterDraft;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.command.ui.UiInlineAction;
import net.coreprotect.command.ui.UiTokenStore;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.lookup.EntityInteractionLookup;
import net.coreprotect.database.rollback.RollbackUtil;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.lookup.SignMessageLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelHandshakeListener;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SessionActions;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.model.lookup.LookupOutputMode;
import net.coreprotect.model.lookup.LookupPage;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.lookup.LookupSummaryPage;
import net.coreprotect.model.lookup.LookupSummaryRow;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;

public class StandardLookupThread implements Runnable {
    private static final int SUMMARY_QUERY_TIMEOUT_SECONDS = 30;
    private static final AtomicBoolean SUMMARY_LOOKUP_ACTIVE = new AtomicBoolean(false);
    static final int MAX_CURSOR_HISTORY_SESSIONS = 512;
    static final int MAX_CACHED_CURSORS_PER_SESSION = 64;
    static final int MAX_ENTITY_CONTEXT_CACHE_SESSIONS = 512;
    static final long ENTITY_CONTEXT_CACHE_TTL_MILLIS = 5L * 60L * 1000L;
    static final int MAX_SUMMARY_CACHE_SESSIONS = 64;
    static final long SUMMARY_CACHE_TTL_MILLIS = 5L * 60L * 1000L;
    static final int MAX_CACHED_SUMMARY_GROUPS = 500;
    private static final DecimalFormatSymbols ROOT_DECIMAL_SYMBOLS = DecimalFormatSymbols.getInstance(Locale.ROOT);
    private static final ThreadLocal<DecimalFormat> COORDINATE_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> new DecimalFormat("#.##", ROOT_DECIMAL_SYMBOLS));
    private static final Map<String, PageCursorHistory> CURSOR_HISTORY = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, PageCursorHistory> eldest) {
            return size() > MAX_CURSOR_HISTORY_SESSIONS;
        }
    };
    private static final Map<String, CachedEntityLookupContext> ENTITY_CONTEXT_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedEntityLookupContext> eldest) {
            return size() > MAX_ENTITY_CONTEXT_CACHE_SESSIONS;
        }
    };
    private static final Map<String, CachedSummaryResult> SUMMARY_CACHE = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedSummaryResult> eldest) {
            return size() > MAX_SUMMARY_CACHE_SESSIONS;
        }
    };

    private final CommandSender player;
    private final Command command;
    private final StandardLookupRequest request;
    private final LookupSession previousSession;
    private final LookupThrottle.Claim claim;
    private final Util.SenderConnection senderConnection;
    private final long sessionGeneration;
    private final LookupSessionStore.Session expectedStoreEntry;
    private final Integer capturedEntityContainerId;
    private final UiFlag uiFlag;
    private final String commandLabel;
    private final UiFilterDraft sourceDraft;
    private final boolean dialogMode;
    private final long requestSeq;

    public StandardLookupThread(CommandSender player, Command command, StandardLookupRequest request, LookupSession previousSession) {
        this(player, command, request, previousSession, UiContext.current(), command != null ? command.getName() : "co", null);
    }

    public StandardLookupThread(CommandSender player, Command command, StandardLookupRequest request, LookupSession previousSession, UiFlag uiFlag, String commandLabel, UiFilterDraft sourceDraft) {
        this.player = player;
        this.command = command != null ? command : LookupCommand.commandForLabel(commandLabel);
        this.request = request;
        this.previousSession = previousSession;
        this.claim = LookupThrottle.acquire(player, 50);
        this.senderConnection = Util.captureSenderConnection(player);
        this.uiFlag = uiFlag == null ? UiFlag.DEFAULT : uiFlag;
        this.commandLabel = (commandLabel != null && !commandLabel.trim().isEmpty())
                ? commandLabel.trim()
                : (this.command != null && this.command.getName() != null && !this.command.getName().trim().isEmpty() ? this.command.getName().trim() : "co");
        this.sourceDraft = sourceDraft;
        this.dialogMode = player instanceof Player && UiDeliveryMode.resolve(player, this.uiFlag, false) == UiDeliveryMode.DIALOG;
        this.requestSeq = this.dialogMode ? UiTokenStore.nextRequestSeq((Player) player) : 0L;
        String identity = ConfigHandler.sessionIdentity(player);
        synchronized (ConfigHandler.lookupThrottle) {
            this.sessionGeneration = ConfigHandler.lookupSessionStore().generation();
            LookupSessionStore.Session storeEntry = ConfigHandler.lookupSessionStore().get(identity);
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
        try (UiContext.Scope ignored = UiContext.push(uiFlag)) {
            if (claim == null) {
                sendLookupThrottled();
                return;
            }
            claim.runLookup(this::execute);
        }
    }

    public void cancel() {
        if (claim != null) {
            claim.close();
        }
    }

    private void execute() {
        if (!senderConnection.isConnected()) {
            return;
        }
        List<String> rollbackUsers = request.filters.users;
        List<Object> blockList = request.filters.includedBlocks;
        Map<Object, Boolean> excludedBlocks = request.filters.excludedBlocks;
        List<String> excludedUsers = request.filters.excludedUsers;
        List<Integer> actions = request.filters.actions;
        EntityActionFilter entityActionFilter = request.filters.entityActions;
        List<String> messageFilters = request.filters.messages;
        Integer[] radius = request.scope.radius();
        long timeStart = request.scope.startTime;
        long timeEnd = request.scope.endTime;
        int page = request.page;
        int displayResults = request.pageSize;
        LookupOutputMode outputMode = request.outputMode;
        LookupRollbackState rollbackState = request.rollbackState;
        boolean summaryLookup = outputMode == LookupOutputMode.SUMMARY;
        if (summaryLookup && !SUMMARY_LOOKUP_ACTIVE.compareAndSet(false, true)) {
            sendLookupBusy();
            return;
        }

        if (!CoreProtectRuntime.canAcquireActiveUnscopedRead()) {
            if (summaryLookup) {
                SUMMARY_LOOKUP_ACTIVE.set(false);
            }
            sendLookupBusy();
            return;
        }
        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            String identity = ConfigHandler.sessionIdentity(player);
            boolean staleSession;
            synchronized (ConfigHandler.lookupThrottle) {
                LookupSessionStore.Session currentStore = ConfigHandler.resolveLookupSession(identity);
                staleSession = previousSession != null && (currentStore == null || currentStore.session() != previousSession
                        || ConfigHandler.lookupSessionStore().generation() != sessionGeneration);
            }
            if (staleSession) {
                sendLookupBusy();
                return;
            }
            int scopedWorldId = request.scope.explicitWorldId;
            String pendingWorldName = request.scope.pendingWorldName;
            String scopedWorldName = null;
            if (pendingWorldName != null) {
                if (connection == null) {
                    sendLookupBusy();
                    return;
                }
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
                    return;
                }
                if (scopedWorldId <= 0) {
                    if (senderConnection.isConnected()) {
                        deliverError(new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, pendingWorldName)).build());
                    }
                    return;
                }
            }

            List<String> uuidList = new ArrayList<>();
            Integer entityContainerId = capturedEntityContainerId;
            Location finalLocation = request.scope.location();
            boolean exists = false;
            if (connection == null) {
                sendLookupBusy();
                return;
            }
            try (Statement statement = connection.createStatement()) {
                if (summaryLookup) {
                    QueryGuard.applyTimeout(statement, SUMMARY_QUERY_TIMEOUT_SECONDS);
                }
                else {
                    QueryGuard.applyDefaultTimeout(statement);
                }
                String baduser = "";
                for (String check : rollbackUsers) {
                    if ((!check.equals("#global") && !check.equals("#container")) || actions.contains(LookupActions.USERNAME)) {
                        exists = UserStatement.findId(connection, check) >= 0;
                        if (!exists) {
                            baduser = check;
                            break;
                        }
                        else if (actions.contains(LookupActions.USERNAME)) {
                            String uuid = UserStatement.getUuid(connection, check);
                            if (uuid != null) {
                                uuidList.add(uuid);
                            }
                        }
                    }
                    else {
                        exists = true;
                    }
                }
                if (exists) {
                    for (String check : excludedUsers) {
                        if (!check.equals("#global") && !check.equals("#hopper")) {
                            exists = UserStatement.findId(connection, check) >= 0;
                            if (!exists) {
                                baduser = check;
                                break;
                            }
                        }
                        else if (check.equals("#global")) {
                            baduser = "#global";
                            exists = false;
                        }
                    }
                }

                if (exists) {
                    List<String> userList = new ArrayList<>();
                    if (!actions.contains(LookupActions.USERNAME)) {
                        userList = rollbackUsers;
                    }

                    int unixtimestamp = (int) (System.currentTimeMillis() / 1000L);
                    boolean restrict_world = false;
                    if (radius != null) {
                        restrict_world = true;
                    }
                    if (finalLocation == null) {
                        restrict_world = false;
                    }
                    if (scopedWorldId > 0) {
                        restrict_world = true;
                        String worldName = scopedWorldName != null ? scopedWorldName : WorldUtils.getWorldName(scopedWorldId);
                        finalLocation = new Location(Bukkit.getServer().getWorld(worldName), request.scope.x, request.scope.y, request.scope.z);
                    }
                    else if (finalLocation != null) {
                        World world = Bukkit.getServer().getWorld(WorldUtils.getWorldName(request.scope.worldId));
                        if (actions.contains(LookupActions.INSPECT_CONTAINER)) {
                            finalLocation.setWorld(world);
                        }
                        else {
                            finalLocation = new Location(world, request.scope.x, request.scope.y, request.scope.z);
                        }
                    }

                    EntityLookupContext entityContext = EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet());
                    boolean includeEntitySpawns = !summaryLookup && entityActionFilter.includesAnySpawn(actions, true);
                    boolean includeEntityContainers = entityContainerId != null || actions.contains(LookupActions.CONTAINER) || LookupActions.isInventoryLookup(actions) || actions.isEmpty();
                    boolean includeEntityInteractions = !summaryLookup && (actions.isEmpty() || actions.contains(LookupActions.INTERACTION));
                    if ((includeEntitySpawns || includeEntityContainers || includeEntityInteractions) && radius != null && finalLocation != null && finalLocation.getWorld() != null) {
                        boolean untimedEntityScope = includeEntityContainers || includeEntityInteractions;
                        int entityWorldId = WorldUtils.getWorldId(finalLocation.getWorld().getName());
                        String entityScopeKey = buildEntityContextScopeKey(entityWorldId, radius, untimedEntityScope, timeStart, timeEnd);
                        final Location entityLocation = finalLocation;
                        entityContext = resolveCachedEntityLookupContext(
                                identity,
                                sessionGeneration,
                                previousSession != null,
                                entityScopeKey,
                                () -> untimedEntityScope
                                        ? EntitySpawnStatement.loadLookupContext(connection, entityLocation, radius)
                                        : EntitySpawnStatement.loadLookupContext(connection, entityLocation, radius, timeStart, timeEnd));
                    }

                    Long[] rowData = new Long[] { 0L, 0L, 0L, 0L, 0L };
                    long rowMax = (long) page * displayResults;
                    long pageStart = rowMax - displayResults;
                    long rows = 0L;
                    long recordRows = 0L;
                    long oldestResultTime = 0L;
                    boolean checkRows = true;
                    List<LookupSummaryRow> summaryRows = null;
                    int branch = LookupRaw.resolveLookupBranch(actions, entityContainerId, true);
                    LookupCursor activeCursor = null;
                    int activeCursorOffset = 0;
                    long skipProbeAtOrAbove = 0L;
                    if (outputMode == LookupOutputMode.DETAIL && page > 1 && previousSession != null) {
                        List<Lookup.CountMilestone> cachedMilestones = resolveHistoryMilestones(
                                identity, sessionGeneration, previousSession, displayResults, branch);
                        skipProbeAtOrAbove = Lookup.resolveSkipProbeAbove(cachedMilestones, pageStart + displayResults + 1L);
                        CursorAnchor candidateAnchor = resolveNearestPriorCursor(
                                identity, sessionGeneration, previousSession, page, displayResults, branch);
                        CursorAnchor selectedAnchor = selectCursorAnchor(candidateAnchor, pageStart, skipProbeAtOrAbove);
                        if (selectedAnchor != null) {
                            activeCursor = selectedAnchor.cursor();
                            activeCursorOffset = selectedAnchor.residualOffset();
                        }
                    }
                    LookupCursor cursor = activeCursor;
                    List<Lookup.CountMilestone> capturedMilestones = null;

                    if (cursor != null && cursor.getTotalRows() >= 0L) {
                        rowData = previousSession.rowCounts();
                        oldestResultTime = previousSession.oldestResultTime();
                        rows = cursor.getTotalRows();
                        rowData[4] = rows;
                        if (pageStart < rows) {
                            checkRows = false;
                        }
                    }
                    else if (previousSession != null && page > 1 && previousSession.request.outputMode == outputMode) {
                        rowData = previousSession.rowCounts();
                        oldestResultTime = previousSession.oldestResultTime();
                        rows = rowData[4];
                        if (outputMode == LookupOutputMode.SUMMARY) {
                            recordRows = rowData[0];
                        }

                        if (outputMode == LookupOutputMode.SUMMARY ? canSkipSummaryCountCheck(pageStart, rows, recordRows) : pageStart < rows) {
                            checkRows = false;
                        }
                    }

                    LookupPage lookupPage = null;
                    boolean totalRowsLowerBound = false;
                    boolean isPostgres = ConfigHandler.databaseType != null && ConfigHandler.databaseType.isPostgreSQL();
                    if (outputMode == LookupOutputMode.DETAIL) {
                        Long[] previousCounts = (previousSession != null && previousSession.request.outputMode == outputMode)
                                ? previousSession.rowCounts()
                                : null;
                        long cachedTotal = previousCounts != null ? previousCounts[4] : 0L;
                        boolean cachedLowerBound = isPostgres && previousCounts != null && previousCounts[3] == 1L;
                        LookupRaw.EntitySpawnCache sharedEntitySpawnCache = isPostgres
                                ? LookupRaw.newEntitySpawnCache(timeStart, timeEnd)
                                : null;
                        lookupPage = Lookup.detailPage(statement, player, uuidList, userList, blockList, excludedBlocks,
                                excludedUsers, actions, entityActionFilter, messageFilters, entityContext, finalLocation, radius, rowData,
                                timeStart, timeEnd, (int) pageStart, displayResults, restrict_world, entityContainerId, rollbackState,
                                activeCursor, activeCursorOffset, scopedWorldId, page, sharedEntitySpawnCache, skipProbeAtOrAbove);
                        long pageFloor = lookupPage.getTotalRows();
                        long pageEndRows = pageStart + lookupPage.getRows().size();
                        boolean emptyOutOfRange = lookupPage.getRows().isEmpty() && pageStart > 0L;
                        long effectiveCachedTotal = (emptyOutOfRange && cachedTotal > pageStart) ? 0L : cachedTotal;
                        boolean effectiveCachedLowerBound = effectiveCachedTotal > 0L && cachedLowerBound;
                        cursor = lookupPage.getNextCursor();
                        final LookupCursor pageTailCursor = cursor;
                        final List<String> countUsers = userList;
                        final EntityLookupContext countEntityContext = entityContext;
                        final Location countLocation = finalLocation;
                        final Long[] countRowData = rowData;
                        final boolean countRestrictWorld = restrict_world;
                        final int countScopedWorldId = scopedWorldId;
                        final List<Lookup.CountMilestone> pageMilestones = isPostgres ? new ArrayList<>(6) : null;
                        DetailTotalResolution resolution = resolveDetailTotalCount(
                                isPostgres,
                                cursor != null,
                                emptyOutOfRange,
                                pageFloor,
                                pageEndRows,
                                effectiveCachedTotal,
                                effectiveCachedLowerBound,
                                () -> Lookup.countLookupRowsForPagination(statement, player, uuidList, countUsers, blockList, excludedBlocks,
                                        excludedUsers, actions, entityActionFilter, messageFilters, countEntityContext, countLocation, radius,
                                        countRowData, timeStart, timeEnd, countRestrictWorld, true, entityContainerId, rollbackState, countScopedWorldId,
                                        sharedEntitySpawnCache, pageMilestones),
                                pageTailCursor != null
                                        ? remainingCap -> Lookup.countLookupRowsAfterCursor(statement, player, uuidList, countUsers, blockList,
                                                excludedBlocks, excludedUsers, actions, entityActionFilter, messageFilters, countEntityContext,
                                                countLocation, radius, timeStart, timeEnd, countRestrictWorld, true, entityContainerId,
                                                rollbackState, countScopedWorldId, pageTailCursor, remainingCap, sharedEntitySpawnCache)
                                        : null);
                        if (pageMilestones != null && !pageMilestones.isEmpty()) {
                            capturedMilestones = pageMilestones;
                        }
                        rows = resolution.rows();
                        totalRowsLowerBound = resolution.lowerBound();
                        if (isPostgres) {
                            rowData[4] = rows;
                            rowData[3] = totalRowsLowerBound ? 1L : 0L;
                        }
                        else {
                            rowData[4] = totalRowsLowerBound ? Math.max(rows, (long) LookupRaw.COUNT_CAP + 1L) : rows;
                        }
                        if (cursor != null) {
                            cursor = new LookupCursor(cursor.getPage(), cursor.getPageSize(), cursor.getTime(), cursor.getSource(),
                                    cursor.getRowId(), cursor.isOrderByTime(), rowData[4], cursor.getLookupBranch());
                        }
                    }
                    else if (outputMode == LookupOutputMode.SUMMARY) {
                        String summaryScopeKey = buildSummaryScopeKey(scopedWorldId, restrict_world, radius, timeStart, timeEnd,
                                rollbackState, entityContainerId, actions, entityActionFilter, userList, excludedUsers, blockList, excludedBlocks);
                        SummaryCacheSlice cachedSummary = resolveCachedSummarySlice(
                                identity, sessionGeneration, previousSession != null, summaryScopeKey, (int) pageStart, displayResults);
                        if (cachedSummary != null) {
                            rows = cachedSummary.totalGroups();
                            recordRows = cachedSummary.totalRecordRows();
                            summaryRows = cachedSummary.pageRows();
                            rowData[0] = recordRows;
                            rowData[1] = 0L;
                            rowData[2] = 0L;
                            rowData[3] = 0L;
                            rowData[4] = rows;
                        }
                        else if (checkRows || (pageStart + displayResults <= MAX_CACHED_SUMMARY_GROUPS && (isPostgres || Lookup.supportsSummaryWindowFunctions(statement)))) {
                            rows = 0L;
                            long previousSummaryRecordRows = (previousSession != null && previousSession.request.outputMode == LookupOutputMode.SUMMARY)
                                    ? previousSession.rowCounts()[0]
                                    : 0L;
                            boolean supportsWindow = isPostgres || Lookup.supportsSummaryWindowFunctions(statement);
                            if (supportsWindow && pageStart + displayResults <= MAX_CACHED_SUMMARY_GROUPS) {
                                long[] summaryRecordRows = new long[1];
                                LookupSummaryPage summaryPage = Lookup.performSummaryLookupPage(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, entityContext, finalLocation, radius, timeStart, timeEnd, 0, MAX_CACHED_SUMMARY_GROUPS, restrict_world, entityContainerId, rollbackState, scopedWorldId, true, summaryRecordRows);
                                rows = summaryPage.getTotalRows();
                                recordRows = summaryRecordRows[0];
                                putCachedSummaryResult(identity, sessionGeneration, summaryScopeKey, summaryPage.getRows(), rows, recordRows);
                                summaryRows = sliceSummaryRows(summaryPage.getRows(), (int) pageStart, displayResults);
                            }
                            else if (isPostgres || (pageStart == 0 && supportsWindow)) {
                                long[] summaryRecordRows = new long[1];
                                LookupSummaryPage summaryPage = Lookup.performSummaryLookupPage(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, entityContext, finalLocation, radius, timeStart, timeEnd, (int) pageStart, displayResults, restrict_world, entityContainerId, rollbackState, scopedWorldId, true, summaryRecordRows);
                                rows = summaryPage.getTotalRows();
                                summaryRows = summaryPage.getRows();
                                recordRows = summaryRecordRows[0];
                                if (rows == 0L && pageStart > 0L) {
                                    rows = Lookup.countSummaryRows(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, entityContext, finalLocation, radius, timeStart, timeEnd, restrict_world, entityContainerId, rollbackState, scopedWorldId, true);
                                    recordRows = resolveSummaryRecordRows(rows, recordRows, previousSummaryRecordRows);
                                }
                            }
                            else {
                                long[] oldestTimeOut = new long[1];
                                try (LookupRaw.CountTimeCapture ignored = LookupRaw.captureCountOldestTime(oldestTimeOut)) {
                                    recordRows = Lookup.countLookupRows(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, messageFilters, entityContext, finalLocation, radius, rowData, timeStart, timeEnd, restrict_world, true, entityContainerId, rollbackState, scopedWorldId, true);
                                }
                                oldestResultTime = oldestTimeOut[0];
                                if (recordRows > 0) {
                                    rows = Lookup.countSummaryRows(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, entityContext, finalLocation, radius, timeStart, timeEnd, restrict_world, entityContainerId, rollbackState, scopedWorldId, true);
                                }
                            }
                            rowData[0] = recordRows;
                            rowData[1] = 0L;
                            rowData[2] = 0L;
                            rowData[3] = 0L;
                            rowData[4] = rows;
                        }
                    }
                    else if (checkRows) {
                        long[] oldestTimeOut = new long[1];
                        try (LookupRaw.CountTimeCapture ignored = LookupRaw.captureCountOldestTime(oldestTimeOut)) {
                            rows = Lookup.countLookupRows(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, messageFilters, entityContext, finalLocation, radius, rowData, timeStart, timeEnd, restrict_world, true, entityContainerId, rollbackState, scopedWorldId, true);
                        }
                        oldestResultTime = oldestTimeOut[0];
                        rowData[4] = rows;
                    }
                    if (lookupPage == null) cursor = null;
                    if (!senderConnection.isConnected()) {
                        return;
                    }
                    if (outputMode == LookupOutputMode.COUNT) {
                        LookupSessionStore.Session savedEntry = saveSession(scopedWorldId, rowData, cursor, entityContainerId, capturedMilestones, oldestResultTime);
                        claim.close();
                        boolean countLowerBound = rows > LookupRaw.COUNT_CAP;
                        outputRowCount(countLowerBound ? LookupRaw.COUNT_CAP : rows, countLowerBound, savedEntry);
                    }
                    else if (outputMode == LookupOutputMode.SUMMARY && (pageStart < rows || (pageStart == 0 && recordRows > 0))) {
                        if (summaryRows == null) {
                            summaryRows = rows > 0
                                    ? Lookup.performSummaryLookup(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, entityContext, finalLocation, radius, timeStart, timeEnd, (int) pageStart, displayResults, restrict_world, entityContainerId, rollbackState, scopedWorldId, true)
                                    : Collections.emptyList();
                        }
                        if (!senderConnection.isConnected()) {
                            return;
                        }
                        LookupSessionStore.Session savedEntry = saveSession(scopedWorldId, rowData, cursor, entityContainerId, capturedMilestones, oldestResultTime);
                        SUMMARY_LOOKUP_ACTIVE.set(false);
                        claim.close();
                        outputSummary(connection, summaryRows, rows, recordRows, savedEntry);
                    }
                    else if (pageStart < rows && (lookupPage == null || !lookupPage.getRows().isEmpty())) {
                        List<String[]> lookupList = lookupPage == null
                                ? Lookup.performPartialLookup(statement, player, uuidList, userList, blockList, excludedBlocks, excludedUsers, actions, entityActionFilter, messageFilters, entityContext, finalLocation, radius, rowData, timeStart, timeEnd, (int) pageStart, displayResults, restrict_world, true, entityContainerId, rollbackState, scopedWorldId, true)
                                : lookupPage.getRows();
                        if (oldestResultTime <= 0L && cursor == null) {
                            oldestResultTime = oldestTimeFromCompletePage(pageStart, rows, totalRowsLowerBound, lookupList);
                        }
                        Map<Integer, EntitySpawnRecord> entitySpawnRecords = Collections.emptyMap();
                        Map<UUID, Location> loadedEntityLocations = Collections.emptyMap();
                        Set<Integer> entitySpawnRowIds = new HashSet<>();
                        for (String[] data : lookupList) {
                            int trackingRowId = trackingRowId(data);
                            if (trackingRowId != 0) {
                                entitySpawnRowIds.add(trackingRowId);
                            }
                        }
                        if (!entitySpawnRowIds.isEmpty()) {
                            entitySpawnRecords = EntitySpawnStatement.loadLocationRecords(connection, entitySpawnRowIds);
                            Set<UUID> entitySpawnUuids = new HashSet<>();
                            for (EntitySpawnRecord record : entitySpawnRecords.values()) {
                                entitySpawnUuids.add(record.getUuid());
                            }
                            try {
                                loadedEntityLocations = EntitySpawnTracking.findLoadedLocations(entitySpawnUuids);
                            }
                            catch (Exception e) {
                                ErrorReporter.report(e);
                            }
                        }
                        Map<String[], EntityDisplayLocation> entityDisplayLocations = new IdentityHashMap<>();
                        for (String[] data : lookupList) {
                            EntityDisplayLocation displayLocation = resolveEntityDisplayLocation(data, entitySpawnRecords, loadedEntityLocations);
                            if (displayLocation != null) {
                                entityDisplayLocations.put(data, displayLocation);
                            }
                        }

                        if (!senderConnection.isConnected()) {
                            return;
                        }
                        LookupSessionStore.Session savedEntry = saveSession(scopedWorldId, rowData, cursor, entityContainerId, capturedMilestones, oldestResultTime);
                        claim.close();
                        String totalText = totalRowsLowerBound
                                ? Phrase.build(Phrase.LOOKUP_TOTAL_LOWER_BOUND, formatCountLowerBound(rows))
                                : Phrase.build(Phrase.LOOKUP_TOTAL_EXACT, formatCount(rows));
                        String totalBadge = Color.GREY + " (" + totalText + ")";
                        String headerChatLine = Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.LOOKUP_HEADER, "HyperProtect" + Color.WHITE + " | " + Color.DARK_AQUA) + totalBadge + Color.WHITE + " -----";
                        List<LookupResultUi.ChatLine> chatLines = dialogMode ? new ArrayList<>() : null;
                        List<LookupResultUi.DetailRowSpec> rowSpecs = dialogMode ? new ArrayList<>() : null;
                        boolean canGive = player.hasPermission("coreprotect.give");
                        boolean canTeleport = player.hasPermission("coreprotect.teleport");
                        if (dialogMode) {
                            chatLines.add(LookupResultUi.ChatLine.plain(headerChatLine));
                        }
                        else {
                            Chat.sendMessage(player, headerChatLine);
                        }
                        if (actions.contains(LookupActions.CHAT) || actions.contains(LookupActions.COMMAND)) {
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int time = Integer.parseInt(data[0]);
                                String dplayer = data[1];
                                String message = data[2];
                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                String chatPrefix = timeago + " " + Color.WHITE + "- " + Color.DARK_AQUA + actorDisplay + Color.WHITE + ": ";
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatPrefix, message));
                                    String uiPrefix = timeago + " " + Color.WHITE + "- " + Color.DARK_AQUA + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)) + ": " + Color.WHITE;
                                    rowSpecs.add(new LookupResultUi.DetailRowSpec(uiPrefix, message, Collections.emptyList(), null));
                                }
                                else {
                                    Chat.sendComponent(player, chatPrefix, message);
                                }
                                if (PluginChannelHandshakeListener.getInstance().isPluginChannelPlayer(player)) {
                                    int wid = Integer.parseInt(data[3]);
                                    int dataX = Integer.parseInt(data[4]);
                                    int dataY = Integer.parseInt(data[5]);
                                    int dataZ = Integer.parseInt(data[6]);
                                    PluginChannelListener.getInstance().sendMessageData(player, time, dplayer, message, false, dataX, dataY, dataZ, wid);
                                }
                            }
                        }
                        else if (actions.contains(LookupActions.SESSION)) {
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int time = Integer.parseInt(data[0]);
                                String dplayer = data[1];
                                int wid = Integer.parseInt(data[2]);
                                int dataX = Integer.parseInt(data[3]);
                                int dataY = Integer.parseInt(data[4]);
                                int dataZ = Integer.parseInt(data[5]);
                                int action = Integer.parseInt(data[6]);
                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                String leftPadding = computeLeftPadding(time, unixtimestamp);

                                String tag = (action != SessionActions.LOGOUT ? Color.GREEN + "+" : Color.RED + "-");
                                String sessionSelector = action != SessionActions.LOGOUT ? Selector.FIRST : Selector.SECOND;
                                String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                String chatRow = timeago + " " + tag + " " + Color.DARK_AQUA + Phrase.build(Phrase.LOOKUP_LOGIN, Color.DARK_AQUA + actorDisplay + Color.WHITE, sessionSelector);
                                TeleportCommand.recordLookupCoordinate(player, wid, dataX, dataY, dataZ);
                                String chatCoord = Color.WHITE + leftPadding + Color.GREY + "^ " + ChatUtils.getCoordinates(command.getName(), wid, dataX, dataY, dataZ, true, true) + "";
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                                    chatLines.add(LookupResultUi.ChatLine.component(chatCoord));
                                    String uiRow = timeago + " " + tag + " " + Color.DARK_AQUA + Phrase.build(Phrase.LOOKUP_LOGIN, Color.DARK_AQUA + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)) + Color.WHITE, sessionSelector);
                                    UiBodyLine coordSubline = buildCoordinateSubline(leftPadding, wid, dataX, dataY, dataZ, "", "", canTeleport);
                                    rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), null, coordSubline));
                                }
                                else {
                                    Chat.sendComponent(player, chatRow);
                                    Chat.sendComponent(player, chatCoord);
                                }
                                PluginChannelListener.getInstance().sendInfoData(player, time, Phrase.LOOKUP_LOGIN, sessionSelector, dplayer, -1, dataX, dataY, dataZ, wid);
                            }
                        }
                        else if (actions.contains(LookupActions.USERNAME)) {
                            Map<String, String> namesByUuid = new HashMap<>();
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int time = Integer.parseInt(data[0]);
                                String uuid = data[1];
                                if (!namesByUuid.containsKey(uuid)) {
                                    namesByUuid.put(uuid, UserStatement.getNameByUuid(connection, uuid));
                                }
                                String user = namesByUuid.get(uuid);
                                String username = data[2];
                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                String chatRow = timeago + " " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_USERNAME, Color.DARK_AQUA + user + Color.WHITE, Color.DARK_AQUA + username + Color.WHITE);
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                                    String uiRow = timeago + " " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_USERNAME, Color.DARK_AQUA + Chat.escapeComponentTags(user) + Color.WHITE, Color.DARK_AQUA + Chat.escapeComponentTags(username) + Color.WHITE);
                                    rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), null));
                                }
                                else {
                                    Chat.sendComponent(player, chatRow);
                                }
                                PluginChannelListener.getInstance().sendUsernameData(player, time, user, username);
                            }
                        }
                        else if (actions.contains(LookupActions.SIGN)) {
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int time = Integer.parseInt(data[0]);
                                String dplayer = data[1];
                                int wid = Integer.parseInt(data[2]);
                                int dataX = Integer.parseInt(data[3]);
                                int dataY = Integer.parseInt(data[4]);
                                int dataZ = Integer.parseInt(data[5]);
                                String message = data[6];
                                String parsedMessage = SignMessageLookup.stripHexFormatting(message);
                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                String leftPadding = computeLeftPadding(time, unixtimestamp);

                                String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                int signRolledBack = data.length > 7 ? Integer.parseInt(data[7]) : 0;
                                String chatPrefix = timeago + " " + Color.WHITE + "- " + SignMessageLookup.actorAndSeparator(actorDisplay, signRolledBack);
                                TeleportCommand.recordLookupCoordinate(player, wid, dataX, dataY, dataZ);
                                String chatCoord = Color.WHITE + leftPadding + Color.GREY + "^ " + ChatUtils.getCoordinates(command.getName(), wid, dataX, dataY, dataZ, true, true) + "";
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatPrefix, parsedMessage));
                                    chatLines.add(LookupResultUi.ChatLine.component(chatCoord));
                                    String uiPrefix = timeago + " " + Color.WHITE + "- " + SignMessageLookup.actorAndSeparator(Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)), signRolledBack);
                                    UiBodyLine coordSubline = buildCoordinateSubline(leftPadding, wid, dataX, dataY, dataZ, "", "", canTeleport);
                                    rowSpecs.add(new LookupResultUi.DetailRowSpec(uiPrefix, parsedMessage, Collections.emptyList(), null, coordSubline));
                                }
                                else {
                                    Chat.sendComponent(player, chatPrefix, parsedMessage);
                                    Chat.sendComponent(player, chatCoord);
                                }
                                PluginChannelListener.getInstance().sendMessageData(player, time, dplayer, message, true, dataX, dataY, dataZ, wid);
                            }
                        }
                        else if (LookupActions.isInventoryLookup(actions)) {
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int time = Integer.parseInt(data[0]);
                                String dplayer = data[1];
                                int dtype = Integer.parseInt(data[5]);
                                int ddata = Integer.parseInt(data[6]);
                                int daction = Integer.parseInt(data[7]);
                                int amount = Integer.parseInt(data[10]);
                                int wid = Integer.parseInt(data[9]);
                                int dataX = Integer.parseInt(data[2]);
                                int dataY = Integer.parseInt(data[3]);
                                int dataZ = Integer.parseInt(data[4]);
                                EntityDisplayLocation entityLocation = entityDisplayLocations.get(data);
                                if (entityLocation != null) {
                                    wid = entityLocation.worldId;
                                    dataX = entityLocation.x;
                                    dataY = entityLocation.y;
                                    dataZ = entityLocation.z;
                                }
                                String rbd = MaterialUtils.rolledBack(Integer.parseInt(data[8]), true) == 1 ? Color.STRIKETHROUGH : "";
                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                Material blockType = ItemUtils.itemFilter(MaterialUtils.getType(dtype), (Integer.parseInt(data[13]) == 0));
                                String dname = inventoryTypeName(blockType, dtype, ddata);
                                byte[] metadata = data[11] == null ? null : data[11].getBytes(StandardCharsets.ISO_8859_1);
                                String itemTooltip = ItemUtils.getEnchantments(metadata, dtype, amount);
                                RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(metadata, dtype, amount);
                                Integer slot = (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) ? Integer.valueOf(containerItem.slot()) : null;
                                String faceData = containerItem != null ? containerItem.faceData() : null;
                                String dataText = (faceData != null && !faceData.isEmpty()) ? faceData : (ddata != 0 ? Integer.toString(ddata) : null);
                                String storedBlockName = MaterialUtils.getBlockName(dtype);
                                String tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : dname);
                                String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, tooltipType, slot, dataText, !rbd.isEmpty());
                                String itemToken = makeGivableLookupToken(player, metadata, dtype, amount, blockType, "inventory:" + wid + ":" + dataX + "," + dataY + "," + dataZ);

                                String selector = Selector.FIRST;
                                String tag = Color.WHITE + "-";
                                boolean added = ItemTransactionActions.getInventoryActionId(daction) == ItemTransactionActions.ADD;
                                selector = added ? Selector.FIRST : Selector.SECOND;
                                tag = added ? Color.GREEN + "+" : Color.RED + "-";

                                String coordinateInfo = entityLocation == null ? "" : entityLocation.getOriginTooltip();
                                String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : dname;
                                String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip, true);
                                String chatRow = timeago + " " + tag + " " + Phrase.build(Phrase.LOOKUP_CONTAINER, Color.DARK_AQUA + rbd + actorDisplay + Color.WHITE + rbd, "x" + amount, Color.DARK_AQUA + rbd + targetComponent + coordinateInfo + ChatUtils.filterComponent(canGive, GiveCommand.createGiveTokenComponent(Color.GREY + "(↓)", command.getName(), itemToken)) + Color.WHITE, selector);
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                                    String uiRow = timeago + " " + tag + " " + Phrase.build(Phrase.LOOKUP_CONTAINER, Color.DARK_AQUA + rbd + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)) + Color.WHITE + rbd, "x" + amount, Color.DARK_AQUA + rbd + targetComponent + coordinateInfo + Color.WHITE, selector);
                                    LookupResultUi.GiveItemSpec giveSpec = (canGive && itemToken != null) ? new LookupResultUi.GiveItemSpec(itemToken, LocalizedNames.formatMaterialPlain(targetIdentifier)) : null;
                                    rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), giveSpec));
                                }
                                else {
                                    Chat.sendComponent(player, chatRow);
                                }
                                PluginChannelListener.getInstance().sendData(player, time, Phrase.LOOKUP_CONTAINER, selector, dplayer, dname, amount, dataX, dataY, dataZ, wid, rbd, true, tag.contains("+"));
                            }
                        }
                        else {
                            for (String[] data : lookupList) {
                                if (!senderConnection.isConnected()) {
                                    return;
                                }
                                int drb = Integer.parseInt(data[8]);
                                String rbd = "";
                                if (MaterialUtils.rolledBack(drb, actions.contains(LookupActions.ITEM)) == 1) {
                                    rbd = Color.STRIKETHROUGH;
                                }

                                int time = Integer.parseInt(data[0]);
                                String dplayer = data[1];
                                int dataX = Integer.parseInt(data[2]);
                                int dataY = Integer.parseInt(data[3]);
                                int dataZ = Integer.parseInt(data[4]);
                                int dtype = Integer.parseInt(data[5]);
                                int ddata = Integer.parseInt(data[6]);
                                int daction = Integer.parseInt(data[7]);
                                boolean entityInteraction = data[13] != null && Integer.parseInt(data[13]) == InventorySources.ENTITY_INTERACTION;
                                boolean placedEntitySpawn = daction == LookupActions.ENTITY_SPAWN && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(dtype));
                                boolean placedEntityKill = daction == LookupActions.ENTITY_KILL && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(dtype));
                                int wid = Integer.parseInt(data[9]);
                                int amount = Integer.parseInt(data[10]);
                                EntityDisplayLocation entityLocation = entityDisplayLocations.get(data);
                                if (entityLocation != null) {
                                    wid = entityLocation.worldId;
                                    dataX = entityLocation.x;
                                    dataY = entityLocation.y;
                                    dataZ = entityLocation.z;
                                }
                                String tag = Color.WHITE + "-";

                                String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
                                String leftPadding = computeLeftPadding(time, unixtimestamp);

                                String dname = "";
                                boolean isPlayer = false;
                                if (entityInteraction) {
                                    dname = EntityInteractionLookup.entityName(dtype);
                                }
                                else if ((daction == LookupActions.ENTITY_KILL || daction == LookupActions.ENTITY_SPAWN) && !actions.contains(LookupActions.ITEM) && amount == -1) {
                                    if (daction == LookupActions.ENTITY_KILL && dtype == 0) {
                                        dname = UserStatement.getName(connection, ddata);
                                        isPlayer = true;
                                    }
                                    else {
                                        dname = EntityUtils.getEntityType(dtype).name();
                                    }
                                }
                                else {
                                    dname = MaterialUtils.getBlockDisplayName(dtype, ddata);
                                }
                                if (!isPlayer && dname.indexOf(':') < 0) {
                                    dname = dname.toLowerCase(Locale.ROOT);
                                }
                                dname = stripMinecraftNamespace(dname);

                                Phrase phrase = Phrase.LOOKUP_BLOCK;
                                String selector = Selector.FIRST;
                                String action = "a:block";
                                if (actions.contains(LookupActions.CONTAINER) || actions.contains(LookupActions.INSPECT_CONTAINER) || actions.contains(LookupActions.ITEM) || amount > -1) {
                                    byte[] metadata = data[11] == null ? null : data[11].getBytes(StandardCharsets.ISO_8859_1);
                                    String itemTooltip = ItemUtils.getEnchantments(metadata, dtype, amount);
                                    RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(metadata, dtype, amount);
                                    Integer slot = (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) ? Integer.valueOf(containerItem.slot()) : null;
                                    String faceData = containerItem != null ? containerItem.faceData() : null;
                                    String dataText = (faceData != null && !faceData.isEmpty()) ? faceData : (ddata != 0 ? Integer.toString(ddata) : null);
                                    String storedBlockName = MaterialUtils.getBlockName(dtype);
                                    String tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : dname);
                                    String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, tooltipType, slot, dataText, !rbd.isEmpty());
                                    String itemToken = makeGivableLookupToken(player, metadata, dtype, amount, ItemUtils.itemFilter(MaterialUtils.getType(dtype), true), "lookup:" + wid + ":" + dataX + "," + dataY + "," + dataZ);

                                    if (daction == ItemTransactionActions.DROP || daction == ItemTransactionActions.PICKUP) {
                                        phrase = Phrase.LOOKUP_ITEM; // {picked up|dropped}
                                        selector = (daction != ItemTransactionActions.DROP ? Selector.FIRST : Selector.SECOND);
                                        tag = (daction != ItemTransactionActions.DROP ? Color.GREEN + "+" : Color.RED + "-");
                                        action = "a:item";
                                    }
                                    else if (daction == ItemTransactionActions.REMOVE_ENDER || daction == ItemTransactionActions.ADD_ENDER) {
                                        phrase = Phrase.LOOKUP_STORAGE; // {deposited|withdrew}
                                        selector = (daction != ItemTransactionActions.REMOVE_ENDER ? Selector.FIRST : Selector.SECOND);
                                        tag = (daction != ItemTransactionActions.REMOVE_ENDER ? Color.RED + "-" : Color.GREEN + "+");
                                        action = "a:item";
                                    }
                                    else if (daction == ItemTransactionActions.THROW || daction == ItemTransactionActions.SHOOT) {
                                        phrase = Phrase.LOOKUP_PROJECTILE; // {threw|shot}
                                        selector = (daction != ItemTransactionActions.SHOOT ? Selector.FIRST : Selector.SECOND);
                                        tag = Color.RED + "-";
                                        action = "a:item";
                                    }
                                    else {
                                        phrase = Phrase.LOOKUP_CONTAINER; // {added|removed}
                                        boolean added = daction == ItemTransactionActions.ADD || (daction != ItemTransactionActions.REMOVE
                                                && ItemTransactionActions.getInventoryActionId(daction) == ItemTransactionActions.ADD);
                                        selector = added ? Selector.FIRST : Selector.SECOND;
                                        tag = added ? Color.GREEN + "+" : Color.RED + "-";
                                        action = "a:container";
                                    }

                                    String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                    String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : dname;
                                    String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip, true);
                                    String chatRow = timeago + " " + tag + " " + Phrase.build(phrase, Color.DARK_AQUA + rbd + actorDisplay + Color.WHITE + rbd, "x" + amount, Color.DARK_AQUA + rbd + targetComponent + ChatUtils.filterComponent(canGive, GiveCommand.createGiveTokenComponent(Color.GREY + "(↓)", command.getName(), itemToken)) + Color.WHITE, selector);
                                    if (dialogMode) {
                                        chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                                        String uiRow = timeago + " " + tag + " " + Phrase.build(phrase, Color.DARK_AQUA + rbd + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)) + Color.WHITE + rbd, "x" + amount, Color.DARK_AQUA + rbd + targetComponent + Color.WHITE, selector);
                                        LookupResultUi.GiveItemSpec giveSpec = (canGive && itemToken != null) ? new LookupResultUi.GiveItemSpec(itemToken, LocalizedNames.formatMaterialPlain(targetIdentifier)) : null;
                                        rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), giveSpec));
                                    }
                                    else {
                                        Chat.sendComponent(player, chatRow);
                                    }
                                }
                                else {
                                    if (entityInteraction) {
                                        phrase = Phrase.LOOKUP_ENTITY_INTERACTION;
                                        selector = EntityInteractionLookup.actionSelector(ddata);
                                        action = "a:click";
                                    }
                                    else if (daction == LookupActions.ENTITY_SPAWN) {
                                        phrase = placedEntitySpawn ? Phrase.LOOKUP_BLOCK : Phrase.LOOKUP_ENTITY_SPAWN;
                                        selector = Selector.FIRST;
                                        tag = Color.GREEN + "+";
                                        action = placedEntitySpawn ? "a:block" : "a:spawn";
                                    }
                                    else if (daction == LookupActions.INTERACTION || daction == LookupActions.ENTITY_KILL) {
                                        if (placedEntityKill) {
                                            phrase = Phrase.LOOKUP_BLOCK;
                                            selector = Selector.SECOND;
                                            tag = Color.RED + "-";
                                            action = "a:block";
                                        }
                                        else {
                                            phrase = Phrase.LOOKUP_INTERACTION; // {clicked|killed}
                                            selector = (daction != LookupActions.ENTITY_KILL ? Selector.FIRST : Selector.SECOND);
                                            tag = (daction != LookupActions.ENTITY_KILL ? Color.WHITE + "-" : Color.RED + "-");
                                            action = (daction == LookupActions.INTERACTION ? "a:click" : "a:kill");
                                        }
                                    }
                                    else {
                                        phrase = Phrase.LOOKUP_BLOCK; // {placed|broke}
                                        selector = (daction != LookupActions.BLOCK_BREAK ? Selector.FIRST : Selector.SECOND);
                                        tag = (daction != LookupActions.BLOCK_BREAK ? Color.GREEN + "+" : Color.RED + "-");
                                    }

                                    String tooltipType;
                                    if (isPlayer) {
                                        tooltipType = "minecraft:player";
                                    }
                                    else if (entityInteraction || ((daction == LookupActions.ENTITY_KILL || daction == LookupActions.ENTITY_SPAWN) && !actions.contains(LookupActions.ITEM) && amount == -1)) {
                                        tooltipType = EntityInteractionLookup.entityTooltipType(dtype);
                                    }
                                    else {
                                        String storedBlockName = MaterialUtils.getBlockName(dtype);
                                        tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : dname);
                                    }
                                    String blockData = (data.length > 12 && data[12] != null && !data[12].isEmpty()) ? data[12] : null;
                                    boolean nonEntityBlock = !entityInteraction && daction != LookupActions.ENTITY_KILL && daction != LookupActions.ENTITY_SPAWN;
                                    String dataText = blockData != null ? blockData : (nonEntityBlock && ddata > 0 ? Integer.toString(ddata) : null);
                                    String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, !rbd.isEmpty());
                                    String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
                                    String targetDisplay;
                                    if (isPlayer) {
                                        targetDisplay = ChatUtils.createTooltip(Color.DARK_AQUA + rbd + dname, tooltip);
                                    }
                                    else {
                                        String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : dname;
                                        boolean entityTarget = entityInteraction || ((daction == LookupActions.ENTITY_KILL || daction == LookupActions.ENTITY_SPAWN) && !actions.contains(LookupActions.ITEM) && amount == -1);
                                        targetDisplay = Color.DARK_AQUA + rbd + (entityTarget
                                                ? LocalizedNames.formatEntityComponent(targetIdentifier, tooltip)
                                                : LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip));
                                    }
                                    String chatRow = timeago + " " + tag + " " + Phrase.build(phrase, Color.DARK_AQUA + rbd + actorDisplay + Color.WHITE + rbd, targetDisplay + Color.WHITE, selector);
                                    if (dialogMode) {
                                        chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                                        String uiRow = timeago + " " + tag + " " + Phrase.build(phrase, Color.DARK_AQUA + rbd + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(dplayer)) + Color.WHITE + rbd, targetDisplay + Color.WHITE, selector);
                                        rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), null));
                                    }
                                    else {
                                        Chat.sendComponent(player, chatRow);
                                    }
                                }

                                boolean added = tag.contains("+");
                                int packetAmount = amount >= 0 ? amount : (added ? 1 : -1);
                                PluginChannelListener.getInstance().sendData(player, time, phrase, selector, dplayer, dname, packetAmount, dataX, dataY, dataZ, wid, rbd, action.equals("a:container"), added);
                                action = (actions.size() == 0 ? " (" + action + ")" : "");
                                TeleportCommand.recordLookupCoordinate(player, wid, dataX, dataY, dataZ);
                                String coordinates = ChatUtils.getCoordinates(command.getName(), wid, dataX, dataY, dataZ, true, true);
                                String coordinateInfo = entityLocation == null ? "" : entityLocation.getOriginTooltip();
                                String chatCoord = Color.WHITE + leftPadding + Color.GREY + "^ " + coordinates + Color.GREY + Color.ITALIC + action + coordinateInfo;
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.component(chatCoord));
                                    int lastIndex = rowSpecs.size() - 1;
                                    if (lastIndex >= 0) {
                                        UiBodyLine coordSubline = buildCoordinateSubline(leftPadding, wid, dataX, dataY, dataZ, action, coordinateInfo, canTeleport);
                                        rowSpecs.set(lastIndex, rowSpecs.get(lastIndex).withSubline(coordSubline));
                                    }
                                }
                                else {
                                    Chat.sendComponent(player, chatCoord);
                                }
                            }
                        }
                        int total_pages = (int) Math.ceil(rows / (displayResults + 0.0));
                        if (rows > displayResults && senderConnection.isConnected()) {
                            if (actions.contains(LookupActions.CHAT) || actions.contains(LookupActions.COMMAND) || actions.contains(LookupActions.USERNAME) || LookupActions.isInventoryLookup(actions)) {
                                if (dialogMode) {
                                    chatLines.add(LookupResultUi.ChatLine.plain("-----"));
                                }
                                else {
                                    Chat.sendMessage(player, "-----");
                                }
                            }
                            String pageNav = ChatUtils.getPageNavigation(command.getName(), page, total_pages, totalRowsLowerBound);
                            if (dialogMode) {
                                chatLines.add(LookupResultUi.ChatLine.component(pageNav));
                            }
                            else {
                                Chat.sendComponent(player, pageNav);
                            }
                        }
                        if (dialogMode && senderConnection.isConnected()) {
                            Player targetPlayer = (Player) player;
                            StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
                            Lookup.CountResult matchingRows = new Lookup.CountResult(rows, totalRowsLowerBound);
                            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                                    LookupResultUi.showStandardResults(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, requestSeq, null, matchingRows, page, displayResults, Math.max(1, total_pages), rowSpecs, chatLines, sourceDraft),
                                    null);
                        }
                    }
                    else if (rows > 0 || (outputMode == LookupOutputMode.SUMMARY && recordRows > 0)) {
                        if (!senderConnection.isConnected()) {
                            return;
                        }
                        LookupSessionStore.Session savedEntry = saveSession(scopedWorldId, rowData, cursor, entityContainerId, capturedMilestones, oldestResultTime);
                        claim.close();
                        if (dialogMode) {
                            Player targetPlayer = (Player) player;
                            StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
                            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                                    LookupResultUi.showNoResults(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, true, sourceDraft),
                                    null);
                        }
                        else {
                            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
                        }
                    }
                    else {
                        if (!senderConnection.isConnected()) {
                            return;
                        }
                        LookupSessionStore.Session savedEntry = saveSession(scopedWorldId, rowData, cursor, entityContainerId, capturedMilestones, oldestResultTime);
                        claim.close();
                        if (dialogMode) {
                            Player targetPlayer = (Player) player;
                            StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
                            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                                    LookupResultUi.showNoResults(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, false, sourceDraft),
                                    null);
                        }
                        else {
                            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS));
                        }
                    }
                }
                else {
                    if (senderConnection.isConnected()) {
                        claim.close();
                        deliverError(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_NOT_FOUND, baduser));
                    }
                }
            }
        }
        catch (Lookup.QueryFailure failure) {
            if (failure.getCause() != null) {
                Database.reportDatabaseFailure(failure.getCause());
            }
            sendLookupBusy();
        }
        catch (Exception failure) {
            if (failure instanceof SQLException) {
                Database.reportDatabaseFailure(failure);
            }
            else {
                ErrorReporter.report(failure);
            }
            sendLookupBusy();
        }
        finally {
            if (summaryLookup) {
                SUMMARY_LOOKUP_ACTIVE.set(false);
            }
        }
    }

    private void sendLookupBusy() {
        if (senderConnection.isConnected()) {
            deliverError(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
        }
    }

    private void sendLookupThrottled() {
        if (senderConnection.isConnected()) {
            deliverError(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
        }
    }

    static String inventoryTypeName(Material filteredType, int typeId, int data) {
        return filteredType == null ? MaterialUtils.getBlockName(typeId)
                : StringUtils.nameFilter(filteredType.name().toLowerCase(Locale.ROOT), data);
    }

    static String makeGivableLookupToken(CommandSender viewer, byte[] metadata, int dtype, int amount, Material fallbackMaterial, String sourceInfo) {
        if (viewer == null || !viewer.hasPermission("coreprotect.give")) return null;
        ItemStack item = ItemUtils.getItemStack(metadata, dtype, amount);
        if (item == null && fallbackMaterial != null && !BlockUtils.isAir(fallbackMaterial) && fallbackMaterial.isItem() && amount > 0) {
            item = new ItemStack(fallbackMaterial, amount);
        }
        return GiveCommand.registerGivableItem(viewer, item, sourceInfo);
    }

    private void deliverError(String message) {
        if (dialogMode) {
            Player targetPlayer = (Player) player;
            UiFilterDraft fallbackDraft = sourceDraft != null ? sourceDraft : LookupBuilderUi.draftFromRequest(request);
            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () -> {
                if (sourceDraft != null) {
                    LookupBuilderUi.open(targetPlayer, commandLabel, sourceDraft, message);
                }
                else {
                    LookupResultUi.showErrorCard(targetPlayer, commandLabel, message, fallbackDraft);
                }
            }, null);
        }
        else {
            Chat.sendMessage(player, message);
        }
    }

    private UiBodyLine buildCoordinateSubline(String leftPadding, int wid, int dataX, int dataY, int dataZ, String actionSuffix, String coordinateInfo, boolean canTeleport) {
        String safePad = leftPadding == null ? "  " : leftPadding;
        String worldName = WorldUtils.getWorldName(wid);
        String coordsDisplay = "(x" + dataX + "/y" + dataY + "/z" + dataZ + "/" + worldName + ")";
        String safeAction = actionSuffix == null ? "" : actionSuffix;
        String safeCoordInfo = coordinateInfo == null ? "" : coordinateInfo;
        String trailing = safeAction + safeCoordInfo;
        if (!canTeleport) {
            return UiBodyLine.of(Color.WHITE + safePad + Color.GREY + "^ " + Color.ITALIC + coordsDisplay + trailing);
        }
        DecimalFormat decimalFormat = COORDINATE_DECIMAL_FORMAT.get();
        double tx = dataX + 0.50;
        double tz = dataZ + 0.50;
        String teleportCmd = "/" + commandLabel + " teleport wid:" + wid + " " + decimalFormat.format(tx) + " " + dataY + " " + decimalFormat.format(tz);
        UiInlineAction coordAction = UiInlineAction.of(
                Color.GREY + Color.ITALIC + coordsDisplay,
                Color.GREY + StringUtils.hoverCommandFilter(teleportCmd),
                UiAction.callback((clicker, ignored) -> TeleportCommand.teleportFromUi(clicker, commandLabel, wid, tx, dataY, tz)));
        String suffixMarkup = trailing.isEmpty() ? null : Color.GREY + Color.ITALIC + trailing;
        return UiBodyLine.of(Color.WHITE + safePad + Color.GREY + "^ ", null, Collections.singletonList(coordAction), suffixMarkup);
    }

    static Integer makeGivableLookupItem(byte[] metadata, int dtype, int amount, Material fallbackMaterial) {
        ItemStack item = ItemUtils.getItemStack(metadata, dtype, amount);
        if (item == null && fallbackMaterial != null && !BlockUtils.isAir(fallbackMaterial) && fallbackMaterial.isItem() && amount > 0) {
            item = new ItemStack(fallbackMaterial, amount);
        }
        return ItemUtils.makeGivableItem(item);
    }

    private LookupSessionStore.Session saveSession(int scopedWorldId, Long[] rowData, LookupCursor cursor, Integer entityContainerId,
            List<Lookup.CountMilestone> countMilestones, long oldestResultTime) {
        if (!senderConnection.isConnected()) {
            return null;
        }
        String name = ConfigHandler.sessionIdentity(player);
        long updatedAt = ConfigHandler.nextSessionTimestamp();
        StandardLookupRequest sessionRequest = request.forSession(scopedWorldId);
        LookupCommand.rememberExplicitCoordinates(sessionRequest, request);
        LookupSession session = new LookupSession(sessionRequest, rowData, cursor, updatedAt, entityContainerId, oldestResultTime);
        LookupThrottle.publish(name, () -> {
            if (previousSession == null) {
                if (!ConfigHandler.lookupSessionStore().putIfCurrent(sessionGeneration, name, session, entityContainerId, updatedAt)) {
                    return;
                }
            }
            else if (expectedStoreEntry != null) {
                if (!ConfigHandler.lookupSessionStore().replaceIfCurrent(sessionGeneration, name, expectedStoreEntry, session, entityContainerId, updatedAt)) {
                    return;
                }
            }
            else if (ConfigHandler.lookupSessions.get(name) != previousSession
                    || !ConfigHandler.lookupSessionStore().putIfCurrent(sessionGeneration, name, session, entityContainerId, updatedAt)) {
                return;
            }
            ConfigHandler.lookupSessions.put(name, session);
            ConfigHandler.lookupType.put(name, LookupSession.STANDARD_LOOKUP);
            recordHistoryCursor(name, sessionGeneration, previousSession, session, cursor,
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
        return ConfigHandler.lookupSessionStore().get(name);
    }

    public record CursorAnchor(LookupCursor cursor, int residualOffset) {
    }

    public static LookupCursor resolveHistoryCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch) {
        if (identity == null || previousSession == null || targetPage <= 1) {
            return null;
        }
        synchronized (CURSOR_HISTORY) {
            PageCursorHistory history = CURSOR_HISTORY.get(identity);
            if (history == null || !history.matches(generation, previousSession, pageSize, branch)) {
                return null;
            }
            return history.cursorForTargetPage(targetPage);
        }
    }

    public static CursorAnchor resolveNearestPriorCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch) {
        if (previousSession == null || targetPage <= 1 || pageSize <= 0) {
            return null;
        }
        LookupCursor best = null;
        LookupCursor previousCursor = previousSession.cursor;
        if (isEligiblePriorCursor(previousCursor, targetPage, pageSize, branch)) {
            if (previousCursor.getNextPage() == targetPage) {
                return new CursorAnchor(previousCursor, 0);
            }
            best = previousCursor;
        }
        if (identity != null && !identity.isEmpty()) {
            synchronized (CURSOR_HISTORY) {
                PageCursorHistory history = CURSOR_HISTORY.get(identity);
                if (history != null && history.matches(generation, previousSession, pageSize, branch)) {
                    LookupCursor exact = history.cursorForTargetPage(targetPage);
                    if (exact != null) {
                        return new CursorAnchor(exact, 0);
                    }
                    LookupCursor nearest = history.nearestPriorCursor(targetPage);
                    if (nearest != null && (best == null || nearest.getPage() > best.getPage())) {
                        best = nearest;
                    }
                }
            }
        }
        if (best == null) {
            return null;
        }
        long skipRows = ((long) targetPage - 1L - best.getPage()) * (long) pageSize;
        if (skipRows < 0L || skipRows > Integer.MAX_VALUE) {
            return null;
        }
        return new CursorAnchor(best, (int) skipRows);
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
        if (identity == null || identity.isEmpty() || previousSession == null) {
            return Collections.emptyList();
        }
        long now = System.currentTimeMillis();
        synchronized (CURSOR_HISTORY) {
            PageCursorHistory history = CURSOR_HISTORY.get(identity);
            if (history == null || history.expiresAtMillis <= now
                    || !history.matches(generation, previousSession, pageSize, branch)) {
                return Collections.emptyList();
            }
            return history.countMilestones;
        }
    }

    private static boolean isEligiblePriorCursor(LookupCursor cursor, int targetPage, int pageSize, int branch) {
        return cursor != null
                && cursor.getPage() >= 1
                && cursor.getPage() < targetPage
                && cursor.getPageSize() == pageSize
                && cursor.getLookupBranch() == branch;
    }

    public static void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch) {
        recordHistoryCursor(identity, generation, previousSession, newSession, nextCursor, pageSize, branch, null);
    }

    public static void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch,
            List<Lookup.CountMilestone> countMilestones) {
        if (identity == null || newSession == null) {
            return;
        }
        synchronized (CURSOR_HISTORY) {
            PageCursorHistory history = CURSOR_HISTORY.get(identity);
            if (previousSession == null || history == null || !history.matches(generation, previousSession, pageSize, branch)) {
                history = new PageCursorHistory(generation, pageSize, branch);
                CURSOR_HISTORY.put(identity, history);
            }
            history.advance(newSession, nextCursor, countMilestones);
        }
    }

    public static void clearCursorHistoryForTesting() {
        synchronized (CURSOR_HISTORY) {
            CURSOR_HISTORY.clear();
        }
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
        if (allowCacheHit && identity != null && !identity.isEmpty() && scopeKey != null) {
            long now = System.currentTimeMillis();
            synchronized (ENTITY_CONTEXT_CACHE) {
                CachedEntityLookupContext cached = ENTITY_CONTEXT_CACHE.get(identity);
                if (cached != null) {
                    if (cached.expiresAtMillis <= now) {
                        ENTITY_CONTEXT_CACHE.remove(identity);
                    }
                    else if (cached.generation == generation && scopeKey.equals(cached.scopeKey)) {
                        return cached.context;
                    }
                }
            }
        }
        EntityLookupContext loaded = loader.load();
        if (identity != null && !identity.isEmpty() && scopeKey != null && loaded != null) {
            long expiresAt = System.currentTimeMillis() + ENTITY_CONTEXT_CACHE_TTL_MILLIS;
            synchronized (ENTITY_CONTEXT_CACHE) {
                ENTITY_CONTEXT_CACHE.put(identity, new CachedEntityLookupContext(generation, scopeKey, loaded, expiresAt));
            }
        }
        return loaded;
    }

    public static void clearEntityContextCacheForTesting() {
        synchronized (ENTITY_CONTEXT_CACHE) {
            ENTITY_CONTEXT_CACHE.clear();
        }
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
        if (!allowCacheHit || identity == null || identity.isEmpty() || scopeKey == null || pageStart < 0 || pageSize <= 0) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (SUMMARY_CACHE) {
            CachedSummaryResult cached = SUMMARY_CACHE.get(identity);
            if (cached == null) {
                return null;
            }
            if (cached.expiresAtMillis <= now) {
                SUMMARY_CACHE.remove(identity);
                return null;
            }
            if (cached.generation != generation || !scopeKey.equals(cached.scopeKey)) {
                return null;
            }
            if (pageStart >= cached.totalGroups
                    || cached.groups.size() >= cached.totalGroups
                    || (long) pageStart + pageSize <= cached.groups.size()) {
                return new SummaryCacheSlice(sliceSummaryRows(cached.groups, pageStart, pageSize),
                        cached.totalGroups, cached.totalRecordRows);
            }
            return null;
        }
    }

    public static void putCachedSummaryResult(String identity, long generation, String scopeKey,
            List<LookupSummaryRow> groups, long totalGroups, long totalRecordRows) {
        if (identity == null || identity.isEmpty() || scopeKey == null || groups == null) {
            return;
        }
        int cappedSize = Math.min(groups.size(), MAX_CACHED_SUMMARY_GROUPS);
        List<LookupSummaryRow> copy = Collections.unmodifiableList(new ArrayList<>(groups.subList(0, cappedSize)));
        long expiresAt = System.currentTimeMillis() + SUMMARY_CACHE_TTL_MILLIS;
        synchronized (SUMMARY_CACHE) {
            SUMMARY_CACHE.put(identity, new CachedSummaryResult(generation, scopeKey, copy, totalGroups, totalRecordRows, expiresAt));
        }
    }

    public static void clearSummaryCacheForTesting() {
        synchronized (SUMMARY_CACHE) {
            SUMMARY_CACHE.clear();
        }
    }

    private static List<LookupSummaryRow> sliceSummaryRows(List<LookupSummaryRow> rows, int pageStart, int pageSize) {
        if (rows == null || rows.isEmpty() || pageStart < 0 || pageStart >= rows.size() || pageSize <= 0) {
            return Collections.emptyList();
        }
        int end = (int) Math.min((long) rows.size(), (long) pageStart + pageSize);
        return new ArrayList<>(rows.subList(pageStart, end));
    }

    private static final class CachedSummaryResult {
        private final long generation;
        private final String scopeKey;
        private final List<LookupSummaryRow> groups;
        private final long totalGroups;
        private final long totalRecordRows;
        private final long expiresAtMillis;

        private CachedSummaryResult(long generation, String scopeKey, List<LookupSummaryRow> groups,
                long totalGroups, long totalRecordRows, long expiresAtMillis) {
            this.generation = generation;
            this.scopeKey = scopeKey;
            this.groups = groups;
            this.totalGroups = totalGroups;
            this.totalRecordRows = totalRecordRows;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private static final class CachedEntityLookupContext {
        private final long generation;
        private final String scopeKey;
        private final EntityLookupContext context;
        private final long expiresAtMillis;

        private CachedEntityLookupContext(long generation, String scopeKey, EntityLookupContext context, long expiresAtMillis) {
            this.generation = generation;
            this.scopeKey = scopeKey;
            this.context = context;
            this.expiresAtMillis = expiresAtMillis;
        }
    }

    private static final class PageCursorHistory {
        private final long generation;
        private final int pageSize;
        private final int branch;
        private LookupSession currentSession;
        private long expiresAtMillis;
        private List<Lookup.CountMilestone> countMilestones = Collections.emptyList();
        private final Map<Integer, LookupCursor> cursorsByTargetPage = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, LookupCursor> eldest) {
                return size() > MAX_CACHED_CURSORS_PER_SESSION;
            }
        };

        private PageCursorHistory(long generation, int pageSize, int branch) {
            this.generation = generation;
            this.pageSize = pageSize;
            this.branch = branch;
            this.expiresAtMillis = System.currentTimeMillis() + ENTITY_CONTEXT_CACHE_TTL_MILLIS;
        }

        private boolean matches(long expectedGeneration, LookupSession expectedSession, int expectedPageSize, int expectedBranch) {
            return this.generation == expectedGeneration
                    && this.currentSession == expectedSession
                    && this.pageSize == expectedPageSize
                    && this.branch == expectedBranch;
        }

        private void advance(LookupSession newSession, LookupCursor nextCursor, List<Lookup.CountMilestone> newMilestones) {
            this.currentSession = newSession;
            this.expiresAtMillis = System.currentTimeMillis() + ENTITY_CONTEXT_CACHE_TTL_MILLIS;
            if (nextCursor != null && nextCursor.getPageSize() == pageSize && nextCursor.getLookupBranch() == branch) {
                cursorsByTargetPage.put(Integer.valueOf(nextCursor.getNextPage()), nextCursor);
            }
            if (newMilestones != null && !newMilestones.isEmpty()) {
                this.countMilestones = Collections.unmodifiableList(new ArrayList<>(newMilestones));
            }
        }

        private LookupCursor cursorForTargetPage(int targetPage) {
            LookupCursor cursor = cursorsByTargetPage.get(Integer.valueOf(targetPage));
            if (cursor != null && cursor.getNextPage() == targetPage
                    && cursor.getPageSize() == pageSize
                    && cursor.getLookupBranch() == branch) {
                return cursor;
            }
            return null;
        }

        private LookupCursor nearestPriorCursor(int targetPage) {
            LookupCursor best = null;
            for (LookupCursor cursor : cursorsByTargetPage.values()) {
                if (isEligiblePriorCursor(cursor, targetPage, pageSize, branch)
                        && (best == null || cursor.getPage() > best.getPage())) {
                    best = cursor;
                }
            }
            return best;
        }
    }

    public record DetailTotalResolution(long rows, boolean lowerBound) {
    }

    public static boolean canSkipSummaryCountCheck(long pageStart, long cachedRows, long cachedRecordRows) {
        return pageStart < cachedRows && cachedRecordRows > 0L;
    }

    public static long resolveSummaryRecordRows(long summaryRows, long pageRecordRows, long previousRecordRows) {
        if (pageRecordRows > 0L) {
            return pageRecordRows;
        }
        return summaryRows > 0L ? Math.max(0L, previousRecordRows) : 0L;
    }

    public static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, long pageFloor,
            long cachedTotal, boolean cachedLowerBound, java.util.function.LongSupplier countLookupRowsSupplier) {
        return resolveDetailTotal(isPostgres, hasMore, false, pageFloor, cachedTotal, cachedLowerBound, countLookupRowsSupplier);
    }

    public static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, java.util.function.LongSupplier countLookupRowsSupplier) {
        return resolveDetailTotalCount(isPostgres, hasMore, emptyOutOfRange, pageFloor, cachedTotal, cachedLowerBound, () -> {
            long counted = countLookupRowsSupplier.getAsLong();
            if (counted < 0L) {
                return new Lookup.CountResult(0L, true);
            }
            if (counted > LookupRaw.COUNT_CAP) {
                return new Lookup.CountResult(LookupRaw.COUNT_CAP, true);
            }
            return new Lookup.CountResult(counted, false);
        });
    }

    public static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, java.util.function.Supplier<Lookup.CountResult> countSupplier) {
        return resolveDetailTotalCount(isPostgres, hasMore, emptyOutOfRange, pageFloor, Math.max(0L, pageFloor - 1L),
                cachedTotal, cachedLowerBound, countSupplier, null);
    }

    public static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long pageEndRows, long cachedTotal, boolean cachedLowerBound,
            java.util.function.Supplier<Lookup.CountResult> countSupplier,
            java.util.function.IntFunction<Lookup.CountResult> frontierCountSupplier) {
        if (emptyOutOfRange) {
            if (cachedTotal > 0L) {
                if (isPostgres) {
                    return new DetailTotalResolution(cachedTotal, cachedLowerBound);
                }
                boolean lowerBound = cachedTotal > LookupRaw.COUNT_CAP;
                return new DetailTotalResolution(lowerBound ? LookupRaw.COUNT_CAP : cachedTotal, lowerBound);
            }
            Lookup.CountResult counted = countSupplier.get();
            if (counted == null) {
                return new DetailTotalResolution(0L, false);
            }
            if (counted.lowerBound() || counted.rows() > LookupRaw.COUNT_CAP) {
                long clamped = Math.min(Math.max(0L, counted.rows()), LookupRaw.COUNT_CAP);
                return new DetailTotalResolution(clamped, clamped > 0L);
            }
            return new DetailTotalResolution(Math.max(0L, counted.rows()), false);
        }
        if (!hasMore) {
            return new DetailTotalResolution(pageFloor, false);
        }
        if (isPostgres) {
            if (cachedTotal > 0L && !cachedLowerBound && cachedTotal >= pageFloor) {
                return new DetailTotalResolution(cachedTotal, false);
            }
            if (cachedTotal > 0L && cachedLowerBound) {
                if (frontierCountSupplier != null
                        && cachedTotal >= LookupRaw.COUNT_CAP
                        && pageEndRows >= cachedTotal
                        && pageEndRows < LookupRaw.MAX_OFFSET_ROWS) {
                    int remainingCap = (int) Math.min(LookupRaw.COUNT_CAP, LookupRaw.MAX_OFFSET_ROWS - pageEndRows);
                    Lookup.CountResult older = frontierCountSupplier.apply(remainingCap);
                    if (older == null) {
                        return new DetailTotalResolution(Math.max(pageFloor, cachedTotal), true);
                    }
                    if (older.lowerBound() || older.rows() > remainingCap) {
                        long advance = Math.min(Math.max(0L, older.rows()), remainingCap);
                        return new DetailTotalResolution(Math.max(pageFloor, Math.max(cachedTotal, pageEndRows + advance)), true);
                    }
                    long exactTotal = pageEndRows + Math.max(0L, older.rows());
                    return new DetailTotalResolution(exactTotal, false);
                }
                return new DetailTotalResolution(Math.max(pageFloor, cachedTotal), true);
            }
        }
        else if (cachedTotal > 0L && cachedTotal >= pageFloor) {
            boolean lowerBound = cachedTotal > LookupRaw.COUNT_CAP;
            return new DetailTotalResolution(lowerBound ? Math.max(LookupRaw.COUNT_CAP, pageFloor) : cachedTotal, lowerBound);
        }
        Lookup.CountResult counted = countSupplier.get();
        if (counted == null) {
            return new DetailTotalResolution(pageFloor, true);
        }
        if (counted.rows() > LookupRaw.COUNT_CAP) {
            return new DetailTotalResolution(Math.max(LookupRaw.COUNT_CAP, pageFloor), true);
        }
        if (counted.lowerBound()) {
            return new DetailTotalResolution(Math.max(pageFloor, counted.rows()), true);
        }
        if (counted.rows() >= pageFloor) {
            return new DetailTotalResolution(counted.rows(), false);
        }
        return new DetailTotalResolution(pageFloor, true);
    }

    // A page-local minimum is a safe rollback hint only if the page contains the entire result set.
    static long oldestTimeFromCompletePage(long offset, long totalRows, boolean lowerBound, List<String[]> page) {
        if (offset != 0L || lowerBound || page == null || page.isEmpty() || page.size() != totalRows) {
            return 0L;
        }
        long oldest = Long.MAX_VALUE;
        for (String[] row : page) {
            if (row == null || row.length == 0) {
                return 0L;
            }
            try {
                long time = Long.parseLong(row[0]);
                if (time <= 0L) {
                    return 0L;
                }
                oldest = Math.min(oldest, time);
            }
            catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return oldest;
    }

    public static String formatCount(long rows) {
        return NumberFormat.getInstance().format(Math.max(0L, rows));
    }

    public static String formatCountLowerBound(long rows) {
        return NumberFormat.getInstance().format(Math.max(0L, rows)) + "+";
    }

    private void outputRowCount(long rows, LookupSessionStore.Session savedEntry) {
        outputRowCount(rows, false, savedEntry);
    }

    private void outputRowCount(long rows, boolean lowerBound, LookupSessionStore.Session savedEntry) {
        if (dialogMode) {
            Player targetPlayer = (Player) player;
            StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                    LookupResultUi.showCount(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, requestSeq, new Lookup.CountResult(rows, lowerBound), sourceDraft),
                    null);
            return;
        }
        String formattedRows = lowerBound ? formatCountLowerBound(rows) : formatCount(rows);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_ROWS_FOUND, formattedRows, rows == 1 && !lowerBound ? Selector.FIRST : Selector.SECOND));
    }

    private void outputSummary(Connection connection, List<LookupSummaryRow> summaryRows, long totalRows, long recordRows, LookupSessionStore.Session savedEntry) {
        if (summaryRows.isEmpty()) {
            if (request.page == 1 && recordRows > 0) {
                outputRowCount(recordRows, savedEntry);
            }
            else if (dialogMode) {
                Player targetPlayer = (Player) player;
                StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
                LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                        LookupResultUi.showNoResults(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, true, sourceDraft),
                        null);
            }
            else {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
            }
            return;
        }

        NumberFormat numberFormat = NumberFormat.getInstance();
        String rowsFound = Phrase.build(Phrase.LOOKUP_ROWS_FOUND, formatCount(recordRows), recordRows == 1 ? Selector.FIRST : Selector.SECOND);
        String headerChat = Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect" + Color.WHITE + " | " + Color.DARK_AQUA + rowsFound + Color.WHITE + " -----";
        List<LookupResultUi.ChatLine> chatLines = dialogMode ? new ArrayList<>() : null;
        List<LookupResultUi.DetailRowSpec> rowSpecs = dialogMode ? new ArrayList<>() : null;
        if (dialogMode) {
            chatLines.add(LookupResultUi.ChatLine.plain(headerChat));
        }
        else {
            Chat.sendMessage(player, headerChat);
        }
        for (LookupSummaryRow row : summaryRows) {
            if (!senderConnection.isConnected()) {
                return;
            }
            String userName = UserStatement.getName(connection, row.getUserId());
            if (userName == null || userName.isEmpty()) {
                userName = Phrase.build(Phrase.LOOKUP_UNKNOWN_USER);
            }

            String materialName = MaterialUtils.getBlockDisplayName(row.getMaterialId(), 0);
            if (materialName == null || materialName.isEmpty()) {
                materialName = MaterialUtils.getBlockNameShort(row.getMaterialId());
            }
            if (materialName == null || materialName.isEmpty()) {
                materialName = "#" + row.getMaterialId();
            }
            materialName = stripMinecraftNamespace(materialName);

            long removedAmount = row.getRemovedAmount();
            long placedAmount = row.getPlacedAmount();
            long netAmount = row.getAmount();
            String formattedNetAmount = (netAmount >= 0 ? "+" : "") + numberFormat.format(netAmount);
            String actorDisplay = LocalizedNames.formatActorComponent(userName, command.getName());
            String materialDisplay = LocalizedNames.formatMaterialComponent(materialName, null);
            String chatRow = Color.DARK_AQUA + actorDisplay + Color.WHITE + ": " + Color.RED + "-" + numberFormat.format(removedAmount)
                    + Color.GREY + " / " + Color.GREEN + "+" + numberFormat.format(placedAmount) + Color.WHITE + " = " + formattedNetAmount
                    + Color.WHITE + " " + Color.DARK_AQUA + materialDisplay + Color.WHITE;
            if (dialogMode) {
                chatLines.add(LookupResultUi.ChatLine.component(chatRow));
                String uiRow = Color.DARK_AQUA + Chat.escapeComponentTags(LocalizedNames.formatActorPlain(userName)) + Color.WHITE + ": " + Color.RED + "-" + numberFormat.format(removedAmount)
                        + Color.GREY + " / " + Color.GREEN + "+" + numberFormat.format(placedAmount) + Color.WHITE + " = " + formattedNetAmount
                        + Color.WHITE + " " + Color.DARK_AQUA + materialDisplay + Color.WHITE;
                rowSpecs.add(new LookupResultUi.DetailRowSpec(uiRow, null, Collections.emptyList(), null));
            }
            else {
                Chat.sendComponent(player, chatRow);
            }
        }

        int totalPages = totalRows > request.pageSize ? (int) Math.ceil(totalRows / (request.pageSize + 0.0)) : 1;
        if (totalRows > request.pageSize && senderConnection.isConnected()) {
            String pageNav = ChatUtils.getPageNavigation(command.getName(), request.page, totalPages);
            if (dialogMode) {
                chatLines.add(LookupResultUi.ChatLine.component(pageNav));
            }
            else {
                Chat.sendComponent(player, pageNav);
            }
        }
        if (dialogMode && senderConnection.isConnected()) {
            Player targetPlayer = (Player) player;
            StandardLookupRequest sessionReq = savedEntry != null ? savedEntry.request() : request;
            LookupResultUi.deliverToEntityThread(targetPlayer, requestSeq, uiFlag, () ->
                    LookupResultUi.showStandardResults(targetPlayer, commandLabel, sessionReq, savedEntry, sessionGeneration, requestSeq, null, new Lookup.CountResult(recordRows, false), request.page, request.pageSize, Math.max(1, totalPages), rowSpecs, chatLines, sourceDraft),
                    null);
        }
    }

    static String stripMinecraftNamespace(String name) {
        return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
    }

    private static String computeLeftPadding(int time, int now) {
        String formatted = ChatUtils.getTimeSince(time, now, false);
        int digits = 0;
        for (int i = 0; i < formatted.length(); i++) {
            char character = formatted.charAt(i);
            if (character >= '0' && character <= '9') {
                digits++;
            }
        }
        int width = 50 + digits * 6;
        return width % 4 == 0 ? " ".repeat(width / 4) : Color.BOLD + " ".repeat(10) + Color.WHITE + " ".repeat((width - 50) / 4);
    }

    private static int trackingRowId(String[] data) {
        if (data.length > 14 && data[13] != null && data[14] != null) {
            int source = Integer.parseInt(data[13]);
            if (source == InventorySources.ENTITY_CONTAINER || source == InventorySources.ENTITY_INTERACTION) {
                return Integer.parseInt(data[14]);
            }
        }
        if (data.length > 7 && data[6] != null && data[7] != null && Integer.parseInt(data[7]) == LookupActions.ENTITY_SPAWN) {
            return Integer.parseInt(data[6]);
        }
        return 0;
    }

    private static EntityDisplayLocation resolveEntityDisplayLocation(String[] data, Map<Integer, EntitySpawnRecord> records, Map<UUID, Location> loadedLocations) {
        int trackingRowId = trackingRowId(data);
        if (trackingRowId == 0 || data.length <= 14) {
            return null;
        }

        EntitySpawnRecord record = records.get(trackingRowId);
        if (record == null) {
            return null;
        }

        int currentWorldId = record.getWorldId();
        int currentX = (int) Math.floor(record.getX());
        int currentY = (int) Math.floor(record.getY());
        int currentZ = (int) Math.floor(record.getZ());
        Location loadedLocation = loadedLocations.get(record.getUuid());
        if (loadedLocation != null && loadedLocation.getWorld() != null) {
            currentWorldId = WorldUtils.getWorldId(loadedLocation.getWorld().getName());
            currentX = loadedLocation.getBlockX();
            currentY = loadedLocation.getBlockY();
            currentZ = loadedLocation.getBlockZ();
        }

        boolean interactionOrigin = data[13] != null && Integer.parseInt(data[13]) == InventorySources.ENTITY_INTERACTION;
        return new EntityDisplayLocation(currentWorldId, currentX, currentY, currentZ, Integer.parseInt(data[9]), Integer.parseInt(data[2]), Integer.parseInt(data[3]), Integer.parseInt(data[4]), interactionOrigin);
    }

    private static final class EntityDisplayLocation {
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;
        private final int originWorldId;
        private final int originX;
        private final int originY;
        private final int originZ;
        private final boolean interactionOrigin;

        private EntityDisplayLocation(int worldId, int x, int y, int z, int originWorldId, int originX, int originY, int originZ, boolean interactionOrigin) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
            this.originWorldId = originWorldId;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.interactionOrigin = interactionOrigin;
        }

        private String getOriginTooltip() {
            if (worldId == originWorldId && x == originX && y == originY && z == originZ) {
                return "";
            }
            Phrase originPhrase = interactionOrigin ? Phrase.LOOKUP_ENTITY_INTERACTION_ORIGIN : Phrase.LOOKUP_ENTITY_ORIGIN;
            return ChatUtils.getCoordinateTooltip(originWorldId, originX, originY, originZ, Phrase.build(originPhrase), true);
        }
    }
}
