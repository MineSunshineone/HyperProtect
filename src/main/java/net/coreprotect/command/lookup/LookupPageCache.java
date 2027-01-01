package net.coreprotect.command.lookup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import net.coreprotect.command.lookup.StandardLookupThread.CursorAnchor;
import net.coreprotect.command.lookup.StandardLookupThread.EntityContextLoader;
import net.coreprotect.command.lookup.StandardLookupThread.SummaryCacheSlice;
import net.coreprotect.database.Lookup;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSummaryRow;

/** Bounded pagination state for one plugin runtime. No database I/O runs under a cache lock. */
public final class LookupPageCache {
    static final int MAX_CURSOR_HISTORY_SESSIONS = 512;
    static final int MAX_CACHED_CURSORS_PER_SESSION = 64;
    static final int MAX_ENTITY_CONTEXT_CACHE_SESSIONS = 512;
    static final long ENTITY_CONTEXT_CACHE_TTL_MILLIS = 5L * 60L * 1000L;
    static final int MAX_SUMMARY_CACHE_SESSIONS = 64;
    static final long SUMMARY_CACHE_TTL_MILLIS = 5L * 60L * 1000L;
    static final int MAX_CACHED_SUMMARY_GROUPS = 500;

    private final AtomicBoolean summaryActive = new AtomicBoolean();
    // Only an admitted lookup can publish pages. Forget/clear and a newer query revoke its ticket.
    private final Map<String, Object> writers = boundedMap(MAX_CURSOR_HISTORY_SESSIONS);

    synchronized Object beginWrite(String identity) {
        Object ticket = new Object();
        writers.put(identity, ticket);
        return ticket;
    }

    synchronized void endWrite(String identity, Object ticket) {
        writers.remove(identity, ticket);
    }

    synchronized boolean current(String identity, Object ticket) {
        return ticket != null && writers.get(identity) == ticket;
    }

    private final Map<String, PageCursorHistory> cursorHistory = boundedMap(MAX_CURSOR_HISTORY_SESSIONS);
    private final Map<String, CachedEntityLookupContext> entityContexts = boundedMap(MAX_ENTITY_CONTEXT_CACHE_SESSIONS);
    private final Map<String, CachedSummaryResult> summaries = boundedMap(MAX_SUMMARY_CACHE_SESSIONS);

    private static <V> Map<String, V> boundedMap(int limit) {
        return new LinkedHashMap<>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > limit;
            }
        };
    }

    boolean tryBeginSummary() {
        return summaryActive.compareAndSet(false, true);
    }

    void endSummary() {
        summaryActive.set(false);
    }

    public synchronized void forget(String identity) {
        writers.remove(identity);
        synchronized (cursorHistory) {
            cursorHistory.remove(identity);
        }
        synchronized (entityContexts) {
            entityContexts.remove(identity);
        }
        synchronized (summaries) {
            summaries.remove(identity);
        }
    }

    public synchronized void clear() {
        writers.clear();
        clearCursorHistory();
        clearEntityContexts();
        clearSummaries();
        // An in-flight summary releases its own slot after JDBC close, even across a reload.
    }

    LookupCursor resolveHistoryCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch) {
        if (identity == null || previousSession == null || targetPage <= 1) {
            return null;
        }
        synchronized (cursorHistory) {
            PageCursorHistory history = cursorHistory.get(identity);
            if (history == null || !history.matches(generation, previousSession, pageSize, branch)) {
                return null;
            }
            return history.cursorForTargetPage(targetPage);
        }
    }

    CursorAnchor resolveNearestPriorCursor(String identity, long generation, LookupSession previousSession,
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
        best = findBestHistoryCursor(identity, generation, previousSession, targetPage, pageSize, branch, best);
        return toCursorAnchor(best, targetPage, pageSize);
    }

    private LookupCursor findBestHistoryCursor(String identity, long generation, LookupSession previousSession,
            int targetPage, int pageSize, int branch, LookupCursor fallback) {
        if (identity == null || identity.isEmpty()) {
            return fallback;
        }
        synchronized (cursorHistory) {
            PageCursorHistory history = cursorHistory.get(identity);
            if (history == null || !history.matches(generation, previousSession, pageSize, branch)) {
                return fallback;
            }
            LookupCursor exact = history.cursorForTargetPage(targetPage);
            if (exact != null) {
                return exact;
            }
            return pickNewerPageCursor(fallback, history.nearestPriorCursor(targetPage));
        }
    }

    private static LookupCursor pickNewerPageCursor(LookupCursor current, LookupCursor candidate) {
        if (candidate == null) {
            return current;
        }
        if (current == null || candidate.getPage() > current.getPage()) {
            return candidate;
        }
        return current;
    }

    private static CursorAnchor toCursorAnchor(LookupCursor best, int targetPage, int pageSize) {
        if (best == null) {
            return null;
        }
        if (best.getNextPage() == targetPage) {
            return new CursorAnchor(best, 0);
        }
        long skipRows = ((long) targetPage - 1L - best.getPage()) * (long) pageSize;
        if (skipRows < 0L || skipRows > Integer.MAX_VALUE) {
            return null;
        }
        return new CursorAnchor(best, (int) skipRows);
    }

    List<Lookup.CountMilestone> resolveHistoryMilestones(String identity, long generation,
            LookupSession previousSession, int pageSize, int branch) {
        if (identity == null || identity.isEmpty() || previousSession == null) {
            return Collections.emptyList();
        }
        synchronized (cursorHistory) {
            PageCursorHistory history = cursorHistory.get(identity);
            if (history == null || !history.matches(generation, previousSession, pageSize, branch)) {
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

    void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch) {
        recordHistoryCursor(identity, generation, previousSession, newSession, nextCursor, pageSize, branch, null);
    }

    void recordHistoryCursor(String identity, long generation, LookupSession previousSession,
            LookupSession newSession, LookupCursor nextCursor, int pageSize, int branch,
            List<Lookup.CountMilestone> countMilestones) {
        if (identity == null || newSession == null) {
            return;
        }
        synchronized (cursorHistory) {
            PageCursorHistory history = cursorHistory.get(identity);
            if (previousSession == null || history == null || !history.matches(generation, previousSession, pageSize, branch)) {
                history = new PageCursorHistory(generation, pageSize, branch);
                cursorHistory.put(identity, history);
            }
            history.advance(newSession, nextCursor, countMilestones);
        }
    }

    void clearCursorHistory() {
        synchronized (cursorHistory) {
            cursorHistory.clear();
        }
    }

    EntityLookupContext resolveCachedEntityLookupContext(String identity, long generation,
            boolean allowCacheHit, String scopeKey, EntityContextLoader loader) throws Exception {
        Object ticket = beginWrite(identity);
        try {
            return resolveCachedEntityLookupContext(identity, generation, allowCacheHit, scopeKey, loader, ticket);
        }
        finally {
            endWrite(identity, ticket);
        }
    }

    EntityLookupContext resolveCachedEntityLookupContext(String identity, long generation,
            boolean allowCacheHit, String scopeKey, EntityContextLoader loader, Object ticket) throws Exception {
        if (allowCacheHit && identity != null && !identity.isEmpty() && scopeKey != null) {
            long now = System.currentTimeMillis();
            synchronized (entityContexts) {
                CachedEntityLookupContext cached = entityContexts.get(identity);
                if (cached != null) {
                    if (cached.expiresAtMillis <= now) {
                        entityContexts.remove(identity);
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
            synchronized (this) {
                if (current(identity, ticket)) {
                    synchronized (entityContexts) {
                        entityContexts.put(identity, new CachedEntityLookupContext(generation, scopeKey, loaded, expiresAt));
                    }
                }
            }
        }
        return loaded;
    }

    void clearEntityContexts() {
        synchronized (entityContexts) {
            entityContexts.clear();
        }
    }

    SummaryCacheSlice resolveCachedSummarySlice(String identity, long generation, boolean allowCacheHit,
            String scopeKey, int pageStart, int pageSize) {
        if (!allowCacheHit || identity == null || identity.isEmpty() || scopeKey == null || pageStart < 0 || pageSize <= 0) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (summaries) {
            CachedSummaryResult cached = summaries.get(identity);
            if (cached == null) {
                return null;
            }
            if (cached.expiresAtMillis <= now) {
                summaries.remove(identity);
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

    synchronized void putCachedSummaryResult(String identity, long generation, String scopeKey,
            List<LookupSummaryRow> groups, long totalGroups, long totalRecordRows, Object ticket) {
        if (current(identity, ticket)) putCachedSummaryResult(identity, generation, scopeKey, groups, totalGroups, totalRecordRows);
    }

    void putCachedSummaryResult(String identity, long generation, String scopeKey,
            List<LookupSummaryRow> groups, long totalGroups, long totalRecordRows) {
        if (identity == null || identity.isEmpty() || scopeKey == null || groups == null) {
            return;
        }
        int cappedSize = Math.min(groups.size(), MAX_CACHED_SUMMARY_GROUPS);
        List<LookupSummaryRow> copy = Collections.unmodifiableList(new ArrayList<>(groups.subList(0, cappedSize)));
        long expiresAt = System.currentTimeMillis() + SUMMARY_CACHE_TTL_MILLIS;
        synchronized (summaries) {
            summaries.put(identity, new CachedSummaryResult(generation, scopeKey, copy, totalGroups, totalRecordRows, expiresAt));
        }
    }

    void clearSummaries() {
        synchronized (summaries) {
            summaries.clear();
        }
    }

    static List<LookupSummaryRow> sliceSummaryRows(List<LookupSummaryRow> rows, int pageStart, int pageSize) {
        if (rows == null || rows.isEmpty() || pageStart < 0 || pageStart >= rows.size() || pageSize <= 0) {
            return Collections.emptyList();
        }
        int end = (int) Math.min((long) rows.size(), (long) pageStart + pageSize);
        return new ArrayList<>(rows.subList(pageStart, end));
    }

    private record CachedSummaryResult(long generation, String scopeKey, List<LookupSummaryRow> groups,
            long totalGroups, long totalRecordRows, long expiresAtMillis) {}

    private record CachedEntityLookupContext(long generation, String scopeKey, EntityLookupContext context,
            long expiresAtMillis) {}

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
            return this.expiresAtMillis > System.currentTimeMillis()
                    && this.generation == expectedGeneration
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
}
