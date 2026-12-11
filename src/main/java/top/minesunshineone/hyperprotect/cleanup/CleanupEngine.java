package top.minesunshineone.hyperprotect.cleanup;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.TreeMap;
import net.coreprotect.database.TablePrefix;

import com.google.gson.JsonObject;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.model.action.LookupActions;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState;

/**
 * Executes one scheduled-cleanup rule against MySQL, PostgreSQL or TimescaleDB.
 *
 * <p>Safety rules:
 * <ul>
 *   <li>Only the nine event tables are accepted and every identifier is validated. Actor names are bound; the only
 *       inlined values are integers (user and world ids, time bounds).</li>
 *   <li>{@code non-player} and {@code only} re-check the exact user id/name pairs resolved before the run, so a new,
 *       renamed or missing actor never matches. {@code all} with exclusions checks each row's {@code user} name in SQL, so a protected
 *       actor registered during the run stays protected; rows whose user id has no {@code user} row are kept.</li>
 *   <li>A world or actor filter that resolves to nothing deletes nothing.</li>
 *   <li>Rows referenced by a live entity ({@code entity_spawn.removed = 0}) are never deleted. Kill payloads in
 *       {@code entity} are never deleted: another retained kill row may still point at them.</li>
 *   <li>Whole chunks/partitions are dropped only for {@code chat}, {@code command} and {@code session} under an
 *       unscoped {@code all} rule on PostgreSQL; nothing else references those rows. Every other table is deleted
 *       in batches that remove the matching {@code rollback_state} rows in the same transaction.</li>
 *   <li>A PostgreSQL batch picks a bounded {@code (time, rowid)} keyset in a MATERIALIZED CTE (never {@code ctid});
 *       the outer DELETE repeats the literal time window so chunks and partitions are pruned.</li>
 *   <li>TimescaleDB row deletes run per chunk over that chunk's exact range. Compressed chunks are neither read nor
 *       modified by row deletes with {@code skip-compressed-chunks}; each such batch sets
 *       {@code timescaledb.enable_dml_decompression = off} locally, so a chunk compressed after the check fails the
 *       batch instead of being decompressed.</li>
 *   <li>Every batch commits on its own; the caller's {@link Control} may stop the run between batches.</li>
 * </ul>
 */
public final class CleanupEngine {

    /** Event tables a rule may target, in processing order. */
    public static final List<String> EVENT_TABLES = List.of(
            "block", "container", "item", "entity_container", "entity_interaction", "sign", "chat", "command", "session");
    /** Event tables whose rollback state lives in {@code rollback_state} on PostgreSQL. */
    static final List<String> ROLLBACK_STATE_TABLES = List.of(
            "block", "container", "item", "entity_container", "sign", "entity_interaction");
    /** Dry runs stop counting a table after this many rows to keep the read cheap. */
    public static final long DRY_RUN_COUNT_CAP = 1_000_000L;
    /** Per-batch PostgreSQL lock timeout so cleanup yields to compression or live writes instead of deadlocking. */
    static final String PG_LOCK_TIMEOUT = "3s";

    /** Caller hooks for cancellation, pauses and progress reporting. */
    public interface Control {
        /** Throws to stop the run between statements; committed batches stay committed. */
        void check() throws InterruptedException;

        /** Revalidates write permission before an irreversible drop or the commit of a nonempty delete. */
        default void verifyWrite() throws InterruptedException {
        }

        default void skippedCompressed(long count) {}

        default void skippedBusy(long count) {}

        /** Reports rows deleted by a batch that has just been committed. */
        void committed(long rows);

        /** Waits between batches; implementations may cut the wait short or throw to stop. */
        default void pause(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }

        Control NONE = new Control() {
            @Override
            public void check() {
            }

            @Override
            public void committed(long rows) {
            }
        };
    }

    /** Per-table outcome. In a dry run {@code rows} counts matches and {@code slicesDropped} counts would-be drops. */
    public record TableResult(String table, long rows, boolean capped, long batches, long slicesDropped,
            long compressedChunksSkipped, long busyChunksSkipped) {
    }

    /** Outcome of one rule. {@code skippedReason} is non-null when the actor or world filter matched nothing. */
    public record Result(String rule, boolean dryRun, long cutoff, String mode, int actorsMatched,
            List<String> excludeActors, int actorsExcluded, int worldsMatched, List<String> missingWorlds,
            boolean timescale, long rows, long rollbackStateRows, long slicesDropped, long compressedChunksSkipped,
            long busyChunksSkipped, List<TableResult> tables, String skippedReason) {

        public String describe() {
            StringBuilder out = new StringBuilder("规则 ").append(rule).append(dryRun ? "（演练）" : "").append("：");
            if (skippedReason != null) {
                out.append("已跳过，").append(skippedReason);
            }
            else {
                boolean capped = tables.stream().anyMatch(TableResult::capped);
                out.append(dryRun ? "匹配 " : "删除 ").append(rows).append(capped ? "+" : "").append(" 行");
                StringJoiner perTable = new StringJoiner(", ", "（", "）");
                for (TableResult table : tables) {
                    perTable.add(table.table() + "=" + table.rows() + (table.capped() ? "+" : ""));
                }
                out.append(perTable);
            }
            out.append("；cutoff=").append(cutoff);
            switch (mode) {
                case "all" -> {
                    out.append("；actor 不限（例外除外）");
                    if (dryRun) out.append("；匹配已知 actor ").append(actorsMatched).append(" 个");
                }
                case "non-player" -> out.append("；匹配非真人 actor ").append(actorsMatched).append(" 个");
                default -> out.append("；匹配 actor ").append(actorsMatched).append(" 个");
            }
            out.append("；例外 ");
            if (excludeActors.isEmpty()) {
                out.append("无");
            }
            else {
                out.append(String.join(", ", excludeActors)).append("（现有 ").append(actorsExcluded).append(" 个 actor）");
            }
            if (worldsMatched > 0 || !missingWorlds.isEmpty()) {
                out.append("；世界 ").append(worldsMatched).append(" 个");
                if (!missingWorlds.isEmpty()) {
                    out.append("（未找到：").append(String.join(", ", missingWorlds)).append("）");
                }
            }
            if (slicesDropped > 0) {
                out.append(dryRun ? "；将整块删除 " : "；整块删除 ").append(slicesDropped).append(" 个块/分区")
                        .append(dryRun ? "（其中的行不计入行数）" : "");
            }
            if (timescale) {
                out.append("；跳过已压缩块 ").append(compressedChunksSkipped).append(" 个");
                if (compressedChunksSkipped > 0) {
                    out.append("（建议把 timescaledb-hot-window 设为略大于保留期）");
                }
            }
            if (busyChunksSkipped > 0) {
                out.append("；遇锁跳过 ").append(busyChunksSkipped).append(" 个块");
            }
            if (rollbackStateRows > 0) {
                out.append("；rollback_state 清理 ").append(rollbackStateRows).append(" 行");
            }
            return out.toString();
        }
    }

    /** A half-open time range {@code [from, to)}; {@code Long.MIN_VALUE} means unbounded below. */
    public record TimeWindow(long from, long to) {
    }

    private record Chunk(long from, long to, boolean compressed) {
    }

    private CleanupEngine() {
    }

    /**
     * Runs one rule and returns a human-readable summary.
     *
     * @param cutoff epoch seconds; rows with {@code time < cutoff} are eligible
     */
    public static String run(Connection c, String prefix, DatabaseType type, CleanupSettings settings, CleanupRule rule,
            long cutoff, boolean dryRun, Control control) throws Exception {
        return execute(c, prefix, type, settings, rule, cutoff, dryRun, control).describe();
    }

    /** Same as {@link #run} but returns structured statistics. */
    public static Result execute(Connection c, String prefix, DatabaseType type, CleanupSettings settings, CleanupRule rule,
            long cutoff, boolean dryRun, Control control) throws SQLException, InterruptedException {
        Objects.requireNonNull(c, "connection");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(rule, "rule");
        Run run = new Run(c, validatePrefix(prefix), type, settings, rule, normalizeMode(rule.actorMode()), cutoff, dryRun,
                control == null ? Control.NONE : control);
        List<String> tables = validateTables(rule.tables());
        boolean originalAutoCommit = c.getAutoCommit();
        if (!originalAutoCommit) throw new SQLException("Cleanup requires a dedicated auto-commit connection");
        Throwable failure = null;
        try {
            return run.execute(tables);
        }
        catch (Throwable t) {
            failure = t;
            throw t;
        }
        finally {
            try {
                // Discard the uncommitted batch of a failed or cancelled run; committed batches stay.
                if (!c.getAutoCommit()) {
                    c.rollback();
                }
                if (c.getAutoCommit() != originalAutoCommit) {
                    c.setAutoCommit(originalAutoCommit);
                }
            }
            catch (SQLException restoreFailure) {
                if (failure == null) {
                    throw restoreFailure;
                }
                failure.addSuppressed(restoreFailure);
            }
        }
    }

    /**
     * Case-insensitive actor match: exact name, or prefix match when the pattern ends with {@code *}.
     */
    public static boolean actorMatches(String actor, String pattern) {
        if (actor == null || pattern == null || pattern.isEmpty()) {
            return false;
        }
        String a = actor.toLowerCase(Locale.ROOT);
        String p = pattern.toLowerCase(Locale.ROOT);
        if (p.endsWith("*")) {
            return a.startsWith(p.substring(0, p.length() - 1));
        }
        return a.equals(p);
    }

    static boolean matchesAny(String actor, List<String> patterns) {
        for (String pattern : patterns) {
            if (actorMatches(actor, pattern)) {
                return true;
            }
        }
        return false;
    }

    /** Returns the parts of {@code (-inf, cutoff)} not covered by any range {@code [from, to)} in {@code covered}. */
    public static List<TimeWindow> windowsOutside(List<TimeWindow> covered, long cutoff) {
        List<TimeWindow> sorted = new ArrayList<>(covered);
        sorted.sort(Comparator.comparingLong(TimeWindow::from));
        List<TimeWindow> windows = new ArrayList<>();
        long cursor = Long.MIN_VALUE;
        for (TimeWindow range : sorted) {
            if (range.from() >= cutoff) {
                break;
            }
            if (range.to() <= cursor) {
                continue;
            }
            if (range.from() > cursor) {
                windows.add(new TimeWindow(cursor, range.from()));
            }
            cursor = Math.max(cursor, range.to());
            if (cursor >= cutoff) {
                return windows;
            }
        }
        windows.add(new TimeWindow(cursor, cutoff));
        return windows;
    }

    static String validatePrefix(String prefix) {
        return TablePrefix.of(prefix).raw();
    }

    static List<String> validateTables(List<String> tables) {
        if (tables == null || tables.isEmpty()) {
            throw new IllegalArgumentException("Cleanup rule has no tables");
        }
        for (String table : tables) {
            if (!EVENT_TABLES.contains(table)) {
                throw new IllegalArgumentException("Unknown cleanup table: " + table);
            }
        }
        return EVENT_TABLES.stream().filter(tables::contains).toList();
    }

    static String normalizeMode(String mode) {
        String m = mode == null ? "" : mode.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (m) {
            case "all", "only", "non-player" -> m;
            default -> throw new IllegalArgumentException("Unknown actor-mode: " + mode);
        };
    }

    /** One rule execution; keeps the shared state out of long parameter lists. */
    private static final class Run {
        private final Connection c;
        private final String p;
        private final DatabaseType type;
        private final CleanupSettings settings;
        private final CleanupRule rule;
        private final String mode;
        private final long cutoff;
        private final boolean dryRun;
        private final Control control;
        private final String userColumn;
        private final int batchSize;
        /** Bound values of the actor filter; they are the first parameters of every filtered statement. */
        private final List<String> actorParams = new ArrayList<>();

        private int actorsMatched;
        private int actorsExcluded;
        private int worldsMatched;
        private final List<String> missingWorlds = new ArrayList<>();
        private long rollbackStateRows;

        Run(Connection c, String p, DatabaseType type, CleanupSettings settings, CleanupRule rule, String mode, long cutoff,
                boolean dryRun, Control control) {
            this.c = c;
            this.p = p;
            this.type = type;
            this.settings = settings;
            this.rule = rule;
            this.mode = mode;
            this.cutoff = cutoff;
            this.dryRun = dryRun;
            this.control = control;
            this.userColumn = type.getUserColumn();
            this.batchSize = Math.max(1, settings.batchSize());
        }

        Result execute(List<String> tables) throws SQLException, InterruptedException {
            control.check();
            String actorFilter = actorFilter();
            String worldFilter = worldFilter();
            String skippedReason = actorFilter == null ? "没有匹配的 actor"
                    : worldFilter == null ? "没有匹配的世界：" + String.join(", ", rule.worlds()) : null;
            boolean scoped = !mode.equals("all") || !rule.excludeActors().isEmpty() || !rule.worlds().isEmpty();
            boolean skipCompressed = settings.skipCompressedChunks();

            List<TableResult> results = new ArrayList<>();
            for (String table : tables) {
                control.check();
                boolean dropSlices = skippedReason == null && !scoped && type.isPostgreSQL()
                        && PostgresPurgeExecutor.SIDECAR_FREE_TABLES.contains(table);
                long slices = 0L;
                if (dropSlices && !dryRun) {
                    c.setAutoCommit(true); // DETACH PARTITION CONCURRENTLY cannot run inside a transaction.
                    PostgresPurgeExecutor.CancellationCheck beforeDrop = () -> {
                        control.verifyWrite();
                        control.check();
                    };
                    beforeDrop.check(); // Timescale drops all expired chunks in its first statement.
                    slices = PostgresPurgeExecutor.dropExpiredSlices(c, type, p, table, cutoff, beforeDrop);
                }
                List<TimeWindow> windows = List.of(new TimeWindow(Long.MIN_VALUE, cutoff));
                long compressed = 0L;
                if (type.isTimescaleDB()) {
                    // Work chunk by chunk on exact ranges so no statement reaches a skipped chunk.
                    windows = new ArrayList<>();
                    for (Chunk chunk : chunks(table)) {
                        if (dropSlices && dryRun && chunk.to() <= cutoff) {
                            slices++;
                        }
                        else if (chunk.compressed() && skipCompressed) {
                            compressed++;
                        }
                        else {
                            windows.add(new TimeWindow(chunk.from(), Math.min(chunk.to(), cutoff)));
                        }
                    }
                }
                else if (dropSlices && dryRun) {
                    List<TimeWindow> expired = new ArrayList<>();
                    for (PostgresPurgeExecutor.PartitionRange part
                            : PostgresPurgeExecutor.findExpiredNativePartitions(c, p + table, cutoff)) {
                        expired.add(new TimeWindow(part.fromInclusive(), part.toExclusive()));
                    }
                    slices = expired.size();
                    windows = windowsOutside(expired, cutoff);
                }
                control.skippedCompressed(compressed);
                long[] counts = { 0L, 0L, 0L, 0L };
                if (skippedReason == null) {
                    String condition = rowCondition(table, actorFilter, worldFilter);
                    counts = dryRun ? countRows(table, condition, windows)
                            : deleteRows(table, condition, windows, type.isTimescaleDB() && skipCompressed);
                }
                results.add(new TableResult(table, counts[0], dryRun && counts[1] > 0, dryRun ? 0L : counts[1], slices,
                        compressed + counts[2], counts[3]));
            }

            long rows = 0L;
            long slices = 0L;
            long compressed = 0L;
            long busy = 0L;
            for (TableResult r : results) {
                rows += r.rows();
                slices += r.slicesDropped();
                compressed += r.compressedChunksSkipped();
                busy += r.busyChunksSkipped();
            }
            return new Result(rule.name(), dryRun, cutoff, mode, actorsMatched, rule.excludeActors(), actorsExcluded,
                    worldsMatched, List.copyOf(missingWorlds), type.isTimescaleDB(), rows, rollbackStateRows, slices,
                    compressed, busy, List.copyOf(results), skippedReason);
        }

        /** Returns the actor SQL restriction on alias {@code t}, "" for none, or null when nothing may be deleted. */
        private String actorFilter() throws SQLException {
            List<String> excludes = rule.excludeActors();
            switch (mode) {
                case "all" -> {
                    actorsExcluded = excludes.isEmpty() ? 0 : lookupUsers(excludes).size();
                    if (dryRun) {
                        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + p + "user");
                                ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) actorsMatched = Math.max(0, rs.getInt(1) - actorsExcluded);
                        }
                    }
                    if (excludes.isEmpty()) return "";
                    // Re-check names per row: an excluded actor registered after this lookup stays protected.
                    return " AND EXISTS (SELECT 1 FROM " + p + "user u WHERE u.rowid = t." + userColumn
                            + " AND NOT (" + namePredicate("u." + userColumn, excludes, actorParams) + "))";
                }
                case "non-player" -> {
                    TreeMap<Integer, String> users = new TreeMap<>();
                    String sql = "SELECT rowid, " + userColumn + " FROM " + p + "user WHERE " + userColumn + " LIKE '#%'";
                    try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String name = rs.getString(2);
                            // Defense in depth: a real player name can never start with '#'.
                            if (name != null && name.startsWith("#")) {
                                users.put(rs.getInt(1), name);
                            }
                        }
                    }
                    return idFilter(users, excludes);
                }
                default -> {
                    return idFilter(lookupUsers(rule.actors()), excludes);
                }
            }
        }

        private String idFilter(TreeMap<Integer, String> users, List<String> excludes) {
            int before = users.size();
            users.values().removeIf(name -> matchesAny(name, excludes));
            actorsExcluded = before - users.size();
            actorsMatched = users.size();
            if (users.isEmpty()) {
                return null;
            }
            // Freeze the eligible id/name pairs, not just the ids. An exact live match fails closed on a
            // missing or renamed actor, including on MySQL's case/accent-insensitive default collations.
            JsonObject snapshot = new JsonObject();
            users.forEach((id, name) -> snapshot.addProperty(id.toString(), name));
            actorParams.add(snapshot.toString());
            String name = "u." + userColumn;
            String unchanged = type.isPostgreSQL() ? name + " COLLATE \"C\" = (?::jsonb ->> u.rowid::text)"
                    : "BINARY " + name + " = BINARY JSON_UNQUOTE(JSON_EXTRACT(?, CONCAT('$.\"', u.rowid, '\"')))";
            String except = excludes.isEmpty() ? "" : " AND NOT (" + namePredicate(name, excludes, actorParams) + ")";
            return " AND EXISTS (SELECT 1 FROM " + p + "user u WHERE u.rowid = t." + userColumn
                    + " AND " + unchanged + except + ")";
        }

        /** Finds user rows whose name equals a pattern or starts with a {@code prefix*} pattern, ignoring case. */
        private TreeMap<Integer, String> lookupUsers(List<String> patterns) throws SQLException {
            TreeMap<Integer, String> users = new TreeMap<>();
            if (patterns.isEmpty()) {
                return users;
            }
            List<String> params = new ArrayList<>();
            String sql = "SELECT rowid, " + userColumn + " FROM " + p + "user WHERE "
                    + namePredicate(userColumn, patterns, params);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.size(); i++) {
                    ps.setString(i + 1, params.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(2);
                        if (name != null && matchesAny(name, patterns)) {
                            users.put(rs.getInt(1), name);
                        }
                    }
                }
            }
            return users;
        }

        /** Returns the world SQL restriction, "" for every world, or null when no listed world exists. */
        private String worldFilter() throws SQLException {
            List<String> worlds = rule.worlds();
            if (worlds.isEmpty()) {
                return "";
            }
            TreeMap<Integer, String> found = new TreeMap<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id, world FROM " + p + "world");
                    ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(2);
                    if (name != null && worlds.contains(name)) {
                        found.put(rs.getInt(1), name);
                    }
                }
            }
            for (String wanted : worlds) {
                if (!found.containsValue(wanted)) {
                    missingWorlds.add(wanted);
                }
            }
            worldsMatched = found.size();
            return found.isEmpty() ? null : " AND t.wid IN (" + joinIds(found.keySet()) + ")";
        }

        /** Row predicate on alias {@code t} without the time window; each part starts with " AND ". */
        private String rowCondition(String table, String actorFilter, String worldFilter) {
            String spawn = p + "entity_spawn";
            String guard = switch (table) {
                case "block" -> " AND NOT EXISTS (SELECT 1 FROM " + spawn + " es WHERE es.removed = 0"
                        + " AND es.block_rowid = t.rowid) AND NOT (t.action = " + LookupActions.ENTITY_KILL
                        + " AND t.type <> 0 AND EXISTS (SELECT 1 FROM " + spawn
                        + " es WHERE es.removed = 0 AND es.kill_rowid = t.data))";
                case "entity_container", "entity_interaction" -> " AND NOT EXISTS (SELECT 1 FROM " + spawn
                        + " es WHERE es.removed = 0 AND es.rowid = t.entity_spawn_rowid)";
                default -> "";
            };
            return actorFilter + worldFilter + guard;
        }

        /** Chunks of the hypertable that start before the cutoff, oldest first. */
        private List<Chunk> chunks(String table) throws SQLException {
            String sql = "SELECT range_start_integer, range_end_integer, is_compressed FROM timescaledb_information.chunks"
                    + " WHERE hypertable_schema = current_schema() AND hypertable_name = ? AND range_start_integer < ?"
                    + " ORDER BY range_start_integer";
            List<Chunk> chunks = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, (p + table).toLowerCase(Locale.ROOT));
                ps.setLong(2, cutoff);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        chunks.add(new Chunk(rs.getLong(1), rs.getLong(2), rs.getBoolean(3)));
                    }
                }
            }
            return chunks;
        }

        /** Returns {matchingRows, capped ? 1 : 0}. */
        private long[] countRows(String table, String condition, List<TimeWindow> windows)
                throws SQLException, InterruptedException {
            long total = 0L;
            for (TimeWindow window : windows) {
                control.check();
                long remaining = DRY_RUN_COUNT_CAP - total;
                if (remaining <= 0) {
                    break;
                }
                String sql = "SELECT COUNT(*) FROM (SELECT 1 FROM " + p + table + " t WHERE " + timeRange("t", window)
                        + condition + " LIMIT ?) AS c";
                try (PreparedStatement ps = c.prepareStatement(sql)) {
                    ps.setLong(bindActors(ps), remaining);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            total += rs.getLong(1);
                        }
                    }
                }
            }
            return new long[] { total, total >= DRY_RUN_COUNT_CAP ? 1L : 0L, 0L, 0L };
        }

        /** Returns {deletedRows, batches, concurrentlyCompressedChunksSkipped, busyChunksSkipped}. */
        private long[] deleteRows(String table, String condition, List<TimeWindow> windows, boolean noDecompression)
                throws SQLException, InterruptedException {
            c.setAutoCommit(false);
            long[] totals = new long[4];
            for (TimeWindow window : windows) {
                if (type.isPostgreSQL()) {
                    deletePostgres(table, condition, window, noDecompression, totals);
                }
                else {
                    deleteMysql(table, condition, window, totals);
                }
            }
            return totals;
        }

        private void deletePostgres(String table, String condition, TimeWindow window, boolean noDecompression,
                long[] totals) throws SQLException, InterruptedException {
            String fullTable = p + table;
            String sql = "WITH batch AS MATERIALIZED (SELECT t.time, t.rowid FROM " + fullTable + " t WHERE "
                    + timeRange("t", window) + condition + " AND (t.time, t.rowid) > (?, ?)"
                    + " ORDER BY t.time, t.rowid LIMIT " + batchSize + ")"
                    + " DELETE FROM " + fullTable + " d USING batch b WHERE " + timeRange("d", window)
                    + " AND d.time = b.time AND d.rowid = b.rowid RETURNING d.time, d.rowid";
            String rollbackState = ROLLBACK_STATE_TABLES.contains(table)
                    ? "DELETE FROM " + p + "rollback_state s USING unnest(?::bigint[], ?::bigint[]) AS b(rowid, time)"
                            + " WHERE s.table_id = " + PostgresRollbackState.tableIdForTableName(table)
                            + " AND s.event_rowid = b.rowid AND s.event_time = b.time"
                    : null;
            long keyTime = Long.MIN_VALUE;
            long keyRow = Long.MIN_VALUE;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (;;) {
                    control.check();
                    try {
                        try (Statement guard = c.createStatement()) {
                            guard.execute("SET LOCAL lock_timeout = '" + PG_LOCK_TIMEOUT + "'");
                            if (noDecompression) {
                                // Fail the batch rather than decompress a chunk that was compressed after it was checked.
                                guard.execute("SET LOCAL timescaledb.enable_dml_decompression = off");
                            }
                        }
                        int next = bindActors(ps);
                        ps.setLong(next, keyTime);
                        ps.setLong(next + 1, keyRow);
                        List<Long> rowIds = new ArrayList<>();
                        List<Long> times = new ArrayList<>();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                long time = rs.getLong(1);
                                long rowId = rs.getLong(2);
                                rowIds.add(rowId);
                                if (rollbackState != null) {
                                    times.add(time);
                                }
                                if (time > keyTime || time == keyTime && rowId > keyRow) {
                                    keyTime = time;
                                    keyRow = rowId;
                                }
                            }
                        }
                        if (rollbackState != null && !rowIds.isEmpty()) {
                            rollbackStateRows += deleteRollbackState(rollbackState, rowIds, times);
                        }
                        if (!rowIds.isEmpty()) {
                            control.verifyWrite();
                        }
                        c.commit();
                        if (!finishBatch(totals, rowIds.size(), rowIds.size())) {
                            return;
                        }
                    }
                    catch (SQLException ex) {
                        if (isLockOrDeadlock(ex)) {
                            c.rollback();
                            totals[3]++;
                            control.skippedBusy(1);
                            return;
                        }
                        if (noDecompression && isCompressedChunkRefusal(ex)) {
                            c.rollback();
                            totals[2]++;
                            control.skippedCompressed(1);
                            return;
                        }
                        throw ex;
                    }
                }
            }
        }

        private long deleteRollbackState(String sql, List<Long> ids, List<Long> times) throws SQLException {
            Array rowIds = c.createArrayOf("bigint", ids.toArray(Long[]::new));
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                Array eventTimes = c.createArrayOf("bigint", times.toArray(Long[]::new));
                try {
                    ps.setArray(1, rowIds);
                    ps.setArray(2, eventTimes);
                    return ps.executeUpdate();
                }
                finally {
                    eventTimes.free();
                }
            }
            finally {
                rowIds.free();
            }
        }

        private void deleteMysql(String table, String condition, TimeWindow window, long[] totals)
                throws SQLException, InterruptedException {
            String fullTable = p + table;
            // Bound the primary-key walk by the rows that are old enough.
            long minRow;
            long maxRow;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT MIN(t.rowid), MAX(t.rowid) FROM " + fullTable + " AS t WHERE " + timeRange("t", window));
                    ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                minRow = rs.getLong(1);
                if (rs.wasNull()) {
                    return;
                }
                maxRow = rs.getLong(2);
            }
            c.commit();
            String filter = timeRange("t", window) + condition;
            String select = "SELECT t.rowid FROM " + fullTable + " AS t WHERE " + filter
                    + " AND t.rowid > ? AND t.rowid <= ? ORDER BY t.rowid LIMIT " + batchSize;
            long key = minRow - 1;
            try (PreparedStatement ps = c.prepareStatement(select)) {
                for (;;) {
                    control.check();
                    int next = bindActors(ps);
                    ps.setLong(next, key);
                    ps.setLong(next + 1, maxRow);
                    List<Long> rowIds = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rowIds.add(rs.getLong(1));
                        }
                    }
                    long deleted = 0L;
                    if (!rowIds.isEmpty()) {
                        key = rowIds.stream().mapToLong(Long::longValue).max().getAsLong();
                        // Re-check the predicate so a row that gained a live entity meanwhile is kept.
                        try (PreparedStatement delete = c.prepareStatement("DELETE t FROM " + fullTable + " AS t WHERE "
                                + filter + " AND t.rowid IN (" + joinIds(rowIds) + ")")) {
                            bindActors(delete);
                            deleted = delete.executeUpdate();
                        }
                    }
                    if (deleted > 0) {
                        control.verifyWrite();
                    }
                    c.commit();
                    if (!finishBatch(totals, deleted, rowIds.size())) {
                        return;
                    }
                }
            }
        }

        /** Records a committed batch; returns whether a full batch was selected and another one should run. */
        private boolean finishBatch(long[] totals, long deleted, int selected) throws InterruptedException {
            totals[0] += deleted;
            totals[1]++;
            if (deleted > 0) {
                control.committed(deleted);
            }
            if (selected < batchSize) {
                return false;
            }
            if (settings.batchPauseMs() > 0) {
                control.pause(settings.batchPauseMs());
            }
            return true;
        }

        /** Binds the actor filter values from index 1 and returns the next free index. */
        private int bindActors(PreparedStatement ps) throws SQLException {
            for (int i = 0; i < actorParams.size(); i++) {
                ps.setString(i + 1, actorParams.get(i));
            }
            return actorParams.size() + 1;
        }
    }

    /** Literal time bounds on {@code alias.time}; inlined so the planner can exclude chunks and partitions. */
    static String timeRange(String alias, TimeWindow window) {
        String upper = alias + ".time < " + window.to();
        return window.from() == Long.MIN_VALUE ? upper : alias + ".time >= " + window.from() + " AND " + upper;
    }

    /** Case-insensitive name match for exact and {@code prefix*} patterns; appends the bound values to params. */
    private static String namePredicate(String column, List<String> patterns, List<String> params) {
        StringJoiner where = new StringJoiner(" OR ");
        for (String pattern : patterns) {
            String lower = pattern.toLowerCase(Locale.ROOT);
            if (lower.endsWith("*")) {
                where.add("LOWER(" + column + ") LIKE ? ESCAPE '!'");
                params.add(escapeLike(lower.substring(0, lower.length() - 1)) + "%");
            }
            else {
                where.add("LOWER(" + column + ") = ?");
                params.add(lower);
            }
        }
        return where.toString();
    }

    private static String joinIds(Iterable<? extends Number> ids) {
        StringJoiner joiner = new StringJoiner(",");
        for (Number id : ids) {
            joiner.add(Long.toString(id.longValue()));
        }
        return joiner.toString();
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    static boolean isLockOrDeadlock(SQLException ex) {
        for (SQLException cur = ex; cur != null; cur = cur.getNextException()) {
            String state = cur.getSQLState();
            if ("55P03".equals(state) || "40P01".equals(state)) {
                return true;
            }
        }
        return false;
    }

    static boolean isCompressedChunkRefusal(SQLException ex) {
        for (SQLException cur = ex; cur != null; cur = cur.getNextException()) {
            if ("0A000".equals(cur.getSQLState())) {
                String msg = cur.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(Locale.ROOT);
                    if (lower.contains("compress") || lower.contains("columnstore")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static boolean isConnectionFailure(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof java.io.IOException) {
                return true;
            }
            if (cur instanceof SQLException sqlEx) {
                for (SQLException next = sqlEx; next != null; next = next.getNextException()) {
                    String state = next.getSQLState();
                    if (state != null && state.startsWith("08")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
