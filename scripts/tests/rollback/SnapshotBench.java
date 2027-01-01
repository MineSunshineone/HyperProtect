package net.coreprotect.database;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Locale;

import net.coreprotect.database.LookupRaw.BoundSql;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.model.rollback.RollbackUpdateTargets;

/** Offline snapshot capture and SQL planning only. No database connections or world edits. */
public final class SnapshotBench {
    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final Runtime VM = Runtime.getRuntime();
    private static final double MIB = 1048576.0;
    // Keep both objects reachable across the test-only full GC. Measure them, not JIT stack liveness.
    private static volatile Object retained;

    private static long live() {
        System.gc();
        return VM.totalMemory() - VM.freeMemory();
    }

    private static RollbackRowSnapshot snapshot(int count) {
        var builder = RollbackRowSnapshot.builder();
        for (int i = 0; i < count; ++i) {
            builder.record(RollbackUpdateTargets.BLOCK, 10_000_000_000L + i, 1_700_000_000L + ((i * 8191L) % 86400L));
        }
        return builder.build();
    }

    private static List<BoundSql> plan(RollbackRowSnapshot s) {
        return SnapshotLookupSql.buildSnapshotQueries("block", 0, "rowid as id,time,rolled_back", s.blockRows(),
                true, s.minTime(), s.maxTime(), false, false, TablePrefix.DEFAULT, DatabaseType.POSTGRESQL);
    }

    private static long visit(List<BoundSql> queries) {
        long check = 0;
        for (BoundSql query : queries) {
            check += query.sql().length();
            for (Object value : query.parameters()) {
                if (value instanceof LookupRaw.ArrayParam a) {
                    for (Object v : a.elements()) check = check * 31L + (Long) v;
                } else if (value instanceof Number n) check += n.longValue();
            }
        }
        return check;
    }

    private static void measure(int rows, int run) {
        long base = live();
        long a = THREADS.getCurrentThreadAllocatedBytes();
        long t = System.nanoTime();
        var shot = snapshot(rows);
        long t2 = System.nanoTime();
        long b = THREADS.getCurrentThreadAllocatedBytes();
        var queries = plan(shot);
        long check = visit(queries);
        long t3 = System.nanoTime();
        long c = THREADS.getCurrentThreadAllocatedBytes();
        retained = new Object[]{shot, queries};
        long used = live() - base;
        retained = null;
        if (queries.size() != Math.ceilDiv(rows, 500) || shot.totalRowCount() != rows) throw new AssertionError();
        System.out.printf("%d,%d,%d,%.2f,%.2f,%.3f,%.3f,%.3f,%d%n", rows, run, queries.size(),
                (t2 - t) / 1e6, (t3 - t2) / 1e6, (b - a) / MIB, (c - b) / MIB, used / MIB, check);
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        int rows = Integer.parseInt(args[0]);
        int runs = Integer.parseInt(args[1]);
        long sink = 0;
        for (int i = 0; i < 3; ++i) sink += visit(plan(snapshot(rows)));
        System.out.println("rows,run,batches,build_ms,plan_visit_ms,build_alloc_MiB,plan_visit_alloc_MiB,live_snapshot_and_plan_MiB,checksum");
        for (int i = 0; i < runs; ++i) measure(rows, i);
        if (sink == 0) throw new AssertionError();
    }
}
