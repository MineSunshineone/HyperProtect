package net.coreprotect.command.lookup;

import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import net.coreprotect.command.lookup.StandardLookupThread.DetailTotalResolution;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;

/** Chooses whether to reuse, extend, or recount a page total without issuing SQL itself. */
final class LookupCountPolicy {
    private LookupCountPolicy() {}

    static boolean canSkipSummaryCountCheck(long pageStart, long cachedRows, long cachedRecordRows) {
        return pageStart < cachedRows && cachedRecordRows > 0L;
    }

    static long resolveSummaryRecordRows(long summaryRows, long pageRecordRows, long previousRecordRows) {
        if (pageRecordRows > 0L) {
            return pageRecordRows;
        }
        return summaryRows > 0L ? Math.max(0L, previousRecordRows) : 0L;
    }

    static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, long pageFloor,
            long cachedTotal, boolean cachedLowerBound, LongSupplier countLookupRowsSupplier) {
        return resolveDetailTotal(isPostgres, hasMore, false, pageFloor, cachedTotal, cachedLowerBound, countLookupRowsSupplier);
    }

    static DetailTotalResolution resolveDetailTotal(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, LongSupplier countLookupRowsSupplier) {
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

    static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long cachedTotal, boolean cachedLowerBound, Supplier<Lookup.CountResult> countSupplier) {
        return resolveDetailTotalCount(isPostgres, hasMore, emptyOutOfRange, pageFloor, Math.max(0L, pageFloor - 1L),
                cachedTotal, cachedLowerBound, countSupplier, null);
    }

    static DetailTotalResolution resolveDetailTotalCount(boolean isPostgres, boolean hasMore, boolean emptyOutOfRange,
            long pageFloor, long pageEndRows, long cachedTotal, boolean cachedLowerBound,
            Supplier<Lookup.CountResult> countSupplier,
            IntFunction<Lookup.CountResult> frontierCountSupplier) {
        if (emptyOutOfRange) {
            return resolveEmptyOutOfRangeTotal(isPostgres, cachedTotal, cachedLowerBound, countSupplier);
        }
        if (!hasMore) {
            return new DetailTotalResolution(pageFloor, false);
        }
        DetailTotalResolution cachedResolution = resolveCachedDetailTotal(
                isPostgres, pageFloor, pageEndRows, cachedTotal, cachedLowerBound, frontierCountSupplier);
        if (cachedResolution != null) {
            return cachedResolution;
        }
        return resolveFreshDetailTotal(pageFloor, countSupplier.get());
    }

    private static DetailTotalResolution resolveEmptyOutOfRangeTotal(boolean isPostgres, long cachedTotal,
            boolean cachedLowerBound, Supplier<Lookup.CountResult> countSupplier) {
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

    private static DetailTotalResolution resolveCachedDetailTotal(boolean isPostgres, long pageFloor, long pageEndRows,
            long cachedTotal, boolean cachedLowerBound,
            IntFunction<Lookup.CountResult> frontierCountSupplier) {
        if (cachedTotal <= 0L) {
            return null;
        }
        if (isPostgres) {
            if (!cachedLowerBound) {
                return cachedTotal >= pageFloor ? new DetailTotalResolution(cachedTotal, false) : null;
            }
            return resolvePostgresLowerBoundTotal(pageFloor, pageEndRows, cachedTotal, frontierCountSupplier);
        }
        if (cachedTotal >= pageFloor) {
            boolean lowerBound = cachedTotal > LookupRaw.COUNT_CAP;
            return new DetailTotalResolution(
                    lowerBound ? Math.max(LookupRaw.COUNT_CAP, pageFloor) : cachedTotal, lowerBound);
        }
        return null;
    }

    private static DetailTotalResolution resolvePostgresLowerBoundTotal(long pageFloor, long pageEndRows,
            long cachedTotal, IntFunction<Lookup.CountResult> frontierCountSupplier) {
        boolean canAdvanceFrontier = frontierCountSupplier != null
                && cachedTotal >= LookupRaw.COUNT_CAP
                && pageEndRows >= cachedTotal
                && pageEndRows < LookupRaw.MAX_OFFSET_ROWS;
        if (!canAdvanceFrontier) {
            return new DetailTotalResolution(Math.max(pageFloor, cachedTotal), true);
        }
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

    private static DetailTotalResolution resolveFreshDetailTotal(long pageFloor, Lookup.CountResult counted) {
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
}
