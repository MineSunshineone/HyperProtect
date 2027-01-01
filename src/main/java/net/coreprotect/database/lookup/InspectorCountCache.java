package net.coreprotect.database.lookup;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.lookup.InspectorLookup.CountResolution;
import net.coreprotect.database.lookup.InspectorLookup.CursorSliceCountExecutor;
import net.coreprotect.database.lookup.InspectorLookup.PageCursor;
import net.coreprotect.database.lookup.InspectorLookup.PreparedPage;

/** Short-lived inspector counts. Entries belong to a single runtime and exact inspector target. */
public final class InspectorCountCache {
    private record CachedCount(String targetKey, CountResolution resolution, long expiresAtMillis) {}

    private final Map<String, CachedCount> entries = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, CachedCount> eldest) {
            return size() > InspectorLookup.MAX_COUNT_CACHE_ENTRIES;
        }
    };

    public void forget(String identity) {
        if (identity == null || identity.isEmpty()) {
            return;
        }
        synchronized (entries) {
            entries.remove(identity);
        }
    }

    public void clear() {
        synchronized (entries) {
            entries.clear();
        }
    }

    CountResolution get(String identity, String targetKey) {
        if (identity == null || identity.isEmpty() || targetKey == null || targetKey.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (entries) {
            CachedCount entry = entries.get(identity);
            if (entry == null) {
                return null;
            }
            if (entry.expiresAtMillis <= now) {
                entries.remove(identity);
                return null;
            }
            if (!targetKey.equals(entry.targetKey)) {
                return null;
            }
            return entry.resolution;
        }
    }

    void put(String identity, String targetKey, CountResolution resolution) {
        if (identity == null || identity.isEmpty() || targetKey == null || targetKey.isEmpty() || resolution == null) {
            return;
        }
        long expiresAt = System.currentTimeMillis() + InspectorLookup.COUNT_CACHE_TTL_MILLIS;
        synchronized (entries) {
            entries.put(identity, new CachedCount(targetKey, resolution, expiresAt));
        }
    }

    CountResolution resolve(PreparedPage pageQuery, int rowsRead, boolean hasMore,
            String cacheIdentity, String targetKey, long anchorSeconds, long existingMinTime,
            boolean allowSteppedSlicing, long deadlineMillis, PageCursor lastRowCursor,
            CursorSliceCountExecutor executor) throws SQLException {
        if (!hasMore && (rowsRead > 0 || pageQuery.page == 1)) {
            return resolveExactTerminalCount(pageQuery, rowsRead, cacheIdentity, targetKey);
        }
        if (!hasMore) {
            // Out-of-range empty page (page > 1, rowsRead == 0): distinguish NO_RESULTS_PAGE vs NO_DATA_LOCATION.
            return resolveOutOfRangeEmptyPageCount(pageQuery, cacheIdentity, targetKey, anchorSeconds,
                    existingMinTime, allowSteppedSlicing, deadlineMillis, executor);
        }

        long pageEndRows = pageQuery.offset + rowsRead;
        long pageFloor = pageEndRows + 1L;
        CountResolution cachedFollowUp = tryResolveCachedFollowUpCount(pageQuery, cacheIdentity, targetKey,
                existingMinTime, allowSteppedSlicing, deadlineMillis, lastRowCursor, executor, pageEndRows, pageFloor);
        if (cachedFollowUp != null) {
            return cachedFollowUp;
        }
        return executeFreshSteppedCount(pageQuery, cacheIdentity, targetKey, anchorSeconds, existingMinTime,
                allowSteppedSlicing, deadlineMillis, executor, pageFloor);
    }

    private static List<Lookup.TimeSlice> buildCountTimeSlices(boolean stepped, long existingMinTime, long anchorSeconds) {
        return stepped
                ? Lookup.steppedCountSlices(existingMinTime, 0L, anchorSeconds, false)
                : List.of(new Lookup.TimeSlice(existingMinTime, 0L));
    }

    private CountResolution resolveExactTerminalCount(PreparedPage pageQuery, int rowsRead,
            String cacheIdentity, String targetKey) {
        long exact = pageQuery.offset + rowsRead;
        CountResolution resolution = new CountResolution(exact, false);
        if (exact > 0L) {
            put(cacheIdentity, targetKey, resolution);
        }
        else {
            forget(cacheIdentity);
        }
        return resolution;
    }

    private CountResolution resolveOutOfRangeEmptyPageCount(PreparedPage pageQuery, String cacheIdentity,
            String targetKey, long anchorSeconds, long existingMinTime, boolean allowSteppedSlicing,
            long deadlineMillis, CursorSliceCountExecutor executor) throws SQLException {
        CountResolution cached = get(cacheIdentity, targetKey);
        if (cached != null && cached.count() > 0L && cached.count() <= pageQuery.offset) {
            return cached;
        }
        List<Lookup.TimeSlice> slices = buildCountTimeSlices(pageQuery.postgres && allowSteppedSlicing, existingMinTime, anchorSeconds);
        long existenceDeadline = pageQuery.postgres ? deadlineMillis : 0L;
        return checkExistenceInSlices(slices, existenceDeadline,
                (slice, remainingCap, timeoutSeconds) -> executor.countSlice(slice, null, remainingCap, timeoutSeconds),
                pageQuery.postgres);
    }

    private CountResolution tryResolveCachedFollowUpCount(PreparedPage pageQuery, String cacheIdentity,
            String targetKey, long existingMinTime, boolean allowSteppedSlicing, long deadlineMillis,
            PageCursor lastRowCursor, CursorSliceCountExecutor executor, long pageEndRows, long pageFloor) throws SQLException {
        if (pageQuery.page <= 1) {
            return null;
        }
        CountResolution cached = get(cacheIdentity, targetKey);
        if (cached == null) {
            return null;
        }
        if (!cached.lowerBound()) {
            return cached.count() >= pageFloor ? cached : null;
        }
        if (canExpandLowerBoundCount(pageQuery, lastRowCursor, cached, pageEndRows)) {
            return expandLowerBoundCount(cacheIdentity, targetKey, existingMinTime, allowSteppedSlicing,
                    deadlineMillis, lastRowCursor, executor, cached, pageEndRows, pageFloor);
        }
        return new CountResolution(Math.max(pageFloor, cached.count()), true);
    }

    private static boolean canExpandLowerBoundCount(PreparedPage pageQuery, PageCursor lastRowCursor,
            CountResolution cached, long pageEndRows) {
        return pageQuery.postgres
                && lastRowCursor != null
                && cached.count() >= LookupRaw.COUNT_CAP
                && pageEndRows >= cached.count()
                && pageEndRows < LookupRaw.MAX_OFFSET_ROWS;
    }

    private CountResolution expandLowerBoundCount(String cacheIdentity, String targetKey, long existingMinTime,
            boolean allowSteppedSlicing, long deadlineMillis, PageCursor lastRowCursor,
            CursorSliceCountExecutor executor, CountResolution cached, long pageEndRows, long pageFloor) throws SQLException {
        int remainingCap = (int) Math.min(LookupRaw.COUNT_CAP, LookupRaw.MAX_OFFSET_ROWS - pageEndRows);
        List<Lookup.TimeSlice> continuationSlices = buildCountTimeSlices(allowSteppedSlicing, existingMinTime, lastRowCursor.time());
        Lookup.CountResult older = Lookup.executeSteppedCount(continuationSlices, remainingCap, deadlineMillis,
                (slice, sliceRemainingCap, timeoutSeconds) -> {
                    PageCursor sliceCursor = slice.endTime() == 0L ? lastRowCursor : null;
                    return executor.countSlice(slice, sliceCursor, sliceRemainingCap, timeoutSeconds);
                }, true);
        CountResolution expanded;
        if (older.lowerBound() || older.rows() > remainingCap) {
            long advance = Math.min(Math.max(0L, older.rows()), remainingCap);
            expanded = new CountResolution(Math.max(pageFloor, Math.max(cached.count(), pageEndRows + advance)), true);
        }
        else {
            expanded = new CountResolution(pageEndRows + Math.max(0L, older.rows()), false);
        }
        put(cacheIdentity, targetKey, expanded);
        return expanded;
    }

    private CountResolution executeFreshSteppedCount(PreparedPage pageQuery, String cacheIdentity,
            String targetKey, long anchorSeconds, long existingMinTime, boolean allowSteppedSlicing,
            long deadlineMillis, CursorSliceCountExecutor executor, long pageFloor) throws SQLException {
        List<Lookup.TimeSlice> slices = buildCountTimeSlices(pageQuery.postgres && allowSteppedSlicing, existingMinTime, anchorSeconds);
        long effectiveDeadline = pageQuery.postgres ? deadlineMillis : 0L;
        Lookup.CountResult counted = Lookup.executeSteppedCount(slices, LookupRaw.COUNT_CAP, effectiveDeadline,
                (slice, remainingCap, timeoutSeconds) -> executor.countSlice(slice, null, remainingCap, timeoutSeconds),
                pageQuery.postgres);

        CountResolution resolution;
        if (counted.lowerBound() || counted.rows() > LookupRaw.COUNT_CAP) {
            resolution = new CountResolution(Math.max(pageFloor, Math.min(counted.rows(), LookupRaw.COUNT_CAP)), true);
        }
        else if (counted.rows() >= pageFloor) {
            resolution = new CountResolution(counted.rows(), false);
        }
        else {
            resolution = new CountResolution(pageFloor, true);
        }
        put(cacheIdentity, targetKey, resolution);
        return resolution;
    }

    private static CountResolution checkExistenceInSlices(List<Lookup.TimeSlice> slices, long deadlineMillis,
            Lookup.SliceCountExecutor executor, boolean bestEffort) throws SQLException {
        long deadlineNanos = deadlineMillis > 0L ? (System.nanoTime() + deadlineMillis * 1_000_000L) : 0L;
        int maxTimeoutSeconds = deadlineMillis > 0L
                ? (int) Math.max(1L, (deadlineMillis + 999L) / 1_000L)
                : -1;
        for (int i = 0; i < slices.size(); i++) {
            int timeoutSeconds = resolveExistenceSliceTimeout(deadlineNanos, maxTimeoutSeconds, i);
            if (timeoutSeconds == 0 || hasAnyRowInSlice(slices.get(i), timeoutSeconds, executor, bestEffort)) {
                return new CountResolution(1L, true);
            }
        }
        return new CountResolution(0L, false);
    }

    private static int resolveExistenceSliceTimeout(long deadlineNanos, int maxTimeoutSeconds, int sliceIndex) {
        if (deadlineNanos <= 0L) {
            return -1;
        }
        long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 0L || (sliceIndex > 0 && remainingMs < 50L)) {
            return 0;
        }
        return (int) Math.max(1L, Math.min(maxTimeoutSeconds, (remainingMs + 999L) / 1_000L));
    }

    private static boolean hasAnyRowInSlice(Lookup.TimeSlice slice, int timeoutSeconds,
            Lookup.SliceCountExecutor executor, boolean bestEffort) throws SQLException {
        try {
            return executor.countSlice(slice, 1, timeoutSeconds) > 0L;
        }
        catch (QueryGuard.QueryBusyException busy) {
            if (bestEffort) {
                return true;
            }
            throw busy;
        }
        catch (SQLException sqlEx) {
            if (bestEffort) {
                if (!QueryGuard.isTimeoutException(sqlEx)) {
                    net.coreprotect.database.Database.reportDatabaseFailure(sqlEx);
                }
                return true;
            }
            throw sqlEx;
        }
    }
}
