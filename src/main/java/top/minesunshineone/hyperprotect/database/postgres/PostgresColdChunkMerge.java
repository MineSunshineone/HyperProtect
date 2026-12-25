package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import net.coreprotect.config.ColdChunkMergePolicy;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** One bounded merge on a dedicated connection. Never changes the ingestion interval, compression or retention policy. */
public final class PostgresColdChunkMerge {
    private PostgresColdChunkMerge() {}

    private record Group(long start, long end, List<Long> ids, String lockTargets) {}

    // For a one-dimensional hypertable, the slices do not overlap. Exact endpoints + sum of widths
    // therefore prove a complete contiguous bucket. Qualify the extension function even for non-public installs.
    private static final String FIND = """
            WITH slices AS (
                SELECT c.range_start_integer AS lo, c.range_end_integer AS hi, c.is_compressed,
                       c.range_start_integer / ?::bigint AS bucket,
                       format('%%I.%%I', c.chunk_schema, c.chunk_name) AS rel,
                       s.after_compression_total_bytes AS bytes
                FROM timescaledb_information.chunks c
                LEFT JOIN %s(?::regclass) s USING (chunk_schema,chunk_name)
                WHERE c.hypertable_schema=? AND c.hypertable_name=?
                  AND c.range_start_integer >= ? AND c.range_end_integer <= ?
            ) SELECT min(lo), max(hi), array_agg(rel::regclass::oid::bigint ORDER BY lo), string_agg(rel, ',' ORDER BY lo)
              FROM slices GROUP BY bucket
              HAVING count(*) BETWEEN 2 AND 64 AND bool_and(is_compressed AND bytes IS NOT NULL AND bytes > 0)
                 AND min(lo) %% ? = 0 AND max(hi)-min(lo) = ? AND sum(hi-lo) = ? AND sum(bytes) <= ?
              ORDER BY min(lo) LIMIT 1
            """;

    public static String mergeOne(Connection c, String schema, String prefix, ColdChunkMergePolicy policy,
            long now, long retentionSeconds) throws SQLException {
        if (!c.getAutoCommit()) throw new SQLException("Cold merge needs a dedicated autocommit connection");
        String table = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT) + "block";
        String relation = quote(schema) + "." + quote(table);
        long span = policy.spanDays() * 86400L;
        long cutoff = now - policy.afterDays() * 86400L;
        // Don't rewrite groups about to expire, or straddling the retention boundary.
        long floor = retentionSeconds > 0 ? Math.max(0L, now - retentionSeconds + span) : 0L;
        if (cutoff - floor < span) return "no eligible age range";
        c.setAutoCommit(false);
        try (Statement ddl = c.createStatement()) {
            ddl.execute("SET LOCAL lock_timeout='2s'");
            ddl.execute("SET LOCAL statement_timeout='60s'");
            TimescaleVersionProfile tsProfile;
            try (ResultSet rs = ddl.executeQuery("SELECT n.nspname,e.extversion,current_schema() FROM pg_extension e "
                    + "JOIN pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='timescaledb'")) {
                if (!rs.next() || !schema.equals(rs.getString(3))) return "not the configured TimescaleDB schema";
                var version = PostgresSchema.TimescaleVersion.parse(rs.getString(2));
                tsProfile = TimescaleVersionProfile.forVersion(version, rs.getString(1));
                if (!tsProfile.supportsColdChunkMerge()) return "requires TimescaleDB >= 2.26";
            }
            try (PreparedStatement geometry = c.prepareStatement("SELECT 1 FROM timescaledb_information.dimensions "
                    + "WHERE hypertable_schema=? AND hypertable_name=? GROUP BY hypertable_schema,hypertable_name "
                    + "HAVING count(*)=1 AND bool_and(column_name='time' AND column_type='bigint'::regtype)")) {
                geometry.setString(1,schema); geometry.setString(2,table);
                try (ResultSet rs = geometry.executeQuery()) { if (!rs.next()) return "not a single BIGINT time dimension"; }
            }
            try (PreparedStatement find = c.prepareStatement(FIND.formatted(tsProfile.chunkStatsFunction()))) {
                find.setLong(1,span); find.setString(2,relation); find.setString(3,schema); find.setString(4,table);
                find.setLong(5,floor); find.setLong(6,cutoff); find.setLong(7,span); find.setLong(8,span);
                find.setLong(9,span); find.setLong(10,policy.maxMiB()*1048576L);
                Group group = candidate(find);
                if (group == null) return "no complete eligible group";
                // ONLY: do not lock every chunk on a busy hypertable. Never queue behind a busy candidate.
                ddl.execute("LOCK TABLE ONLY " + relation + " IN SHARE UPDATE EXCLUSIVE MODE NOWAIT");
                ddl.execute("LOCK TABLE " + group.lockTargets() + " IN ACCESS EXCLUSIVE MODE NOWAIT");
                if (!group.equals(candidate(find))) return "candidates changed";
                Array ids = c.createArrayOf("int8", group.ids().toArray(Long[]::new));
                try (PreparedStatement merge = c.prepareStatement(tsProfile.mergeChunksPreparedSql())) {
                    merge.setArray(1,ids);
                    merge.execute();
                }
                finally { ids.free(); }
                try (PreparedStatement check = c.prepareStatement("SELECT 1 FROM timescaledb_information.chunks "
                        + "WHERE hypertable_schema=? AND hypertable_name=? AND is_compressed AND range_start_integer=? AND range_end_integer=?")) {
                    check.setString(1,schema); check.setString(2,table); check.setLong(3,group.start()); check.setLong(4,group.end());
                    try (ResultSet rs = check.executeQuery()) { if (!rs.next()) throw new SQLException("Merged compressed range not found; rolling back"); }
                }
                c.commit();
                return "merged " + group.ids().size() + " compressed chunks of " + relation + " [" + group.start() + "," + group.end() + ")";
            }
        }
        finally {
            c.rollback(); // releases locks on skips/errors; harmless after a successful commit
            c.setAutoCommit(true);
        }
    }

    private static Group candidate(PreparedStatement find) throws SQLException {
        try (ResultSet rs = find.executeQuery()) {
            if (!rs.next()) return null;
            Array ids = rs.getArray(3);
            try { return new Group(rs.getLong(1),rs.getLong(2),Arrays.asList((Long[])ids.getArray()),rs.getString(4)); }
            finally { ids.free(); }
        }
    }

    private static String quote(String identifier) { return "\"" + identifier.replace("\"", "\"\"") + "\""; }
}
