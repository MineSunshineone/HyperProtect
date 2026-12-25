package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Logger;

import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.DatabaseVendor;
import top.minesunshineone.hyperprotect.database.capability.PostgresVersionProfile;

/** Opt-in native PostgreSQL maintenance. Never used by startup or automatic retention. */
final class PostgresRepack {
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    private static final long MIB = 1L << 20;
    private static final List<String> HEAPS = List.of("rollback_state", "entity_spawn");
    private static final String CANDIDATE = """
            SELECT c.oid, format('%I.%I', n.nspname,c.relname), pg_total_relation_size(c.oid)
            FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
            JOIN pg_catalog.pg_am a ON a.oid=c.relam
            WHERE n.nspname=current_schema() AND c.relname=? AND c.relkind='r' AND NOT c.relispartition
              AND c.relpersistence='p' AND a.amname='heap' AND NOT pg_is_in_recovery()
              AND has_table_privilege(c.oid,'MAINTAIN') AND EXISTS (
                  SELECT FROM pg_catalog.pg_index WHERE indrelid=c.oid AND indisprimary AND indisvalid)
              AND NOT EXISTS (SELECT FROM pg_catalog.pg_index WHERE indrelid=c.oid AND NOT indisvalid)
              AND current_setting('max_repack_replication_slots',true)::int > 0
              AND current_setting('wal_level') IN ('replica','logical')
            """;

    private PostgresRepack() {}

    /** Accept one candidate only. The cap limits the input, not available disk or total WAL. */
    static boolean tryOne(Connection c, String prefix, int maxMiB, PostgresPurgeExecutor.CancellationCheck cancel)
            throws SQLException, InterruptedException {
        if (c.isReadOnly()) return false;
        Candidate target = candidate(c, prefix, maxMiB, cancel);
        if (target == null) return false;
        execute(c, target);
        return true;
    }

    record Candidate(String table, String qualified, long oid, long bytes) {}

    static void execute(Connection c, Candidate target) throws SQLException {
        repack(c, target.qualified());
        LOGGER.info("Repacked " + target.qualified() + " concurrently (input " + target.bytes() / MIB + " MiB).");
    }

    static Candidate candidate(Connection c, String prefix, int maxMiB, PostgresPurgeExecutor.CancellationCheck cancel)
            throws SQLException, InterruptedException {
        if (maxMiB < 32 || maxMiB > 4096 || !c.getAutoCommit()) return null;
        var version = DatabaseCatalogProbe.probeServerVersion(c, DatabaseVendor.POSTGRESQL);
        if (!PostgresVersionProfile.forVersion(version, false).supportsNativeRepack()) return null;
        String ns = DatabaseCatalogProbe.probeExtensionSchema(c, "pgstattuple");
        if (ns == null) {
            LOGGER.warning("Optional REPACK skipped: pgstattuple is not installed or its schema is unreadable.");
            return null;
        }
        String measure = "SELECT approx_free_percent FROM " + DatabaseCapabilities.extensionPrefix(ns)
                + "pgstattuple_approx(?::oid::regclass)";
        String safe = PostgresSchema.validatePrefix(prefix);
        try (var candidate = c.prepareStatement(CANDIDATE); var stats = c.prepareStatement(measure)) {
            candidate.setQueryTimeout(3);
            stats.setQueryTimeout(5);
            for (String suffix : HEAPS) {
                if (cancel != null) cancel.check();
                String table = safe + suffix;
                candidate.setString(1, table);
                long oid;
                String qualified;
                long bytes;
                try (var r = candidate.executeQuery()) {
                    if (!r.next()) continue;
                    bytes = r.getLong(3);
                    if (bytes < 32 * MIB || bytes > maxMiB * MIB) continue;
                    oid = r.getLong(1);
                    stats.setLong(1, oid);
                    qualified = r.getString(2);
                }
                if (!PostgresMaintenance.relationIdle(c, table, true)) continue;
                try (var r = stats.executeQuery()) {
                    if (!r.next()) continue;
                    double free = r.getDouble(1);
                    if (r.wasNull() || !Double.isFinite(free) || free < 45.0) continue;
                }
                if (cancel != null) cancel.check();
                if (!PostgresMaintenance.relationIdle(c, table, true)) continue;
                return new Candidate(table, qualified, oid, bytes);
            }
        }
        return null;
    }

    private static void repack(Connection c, String qualified) throws SQLException {
        // CONCURRENTLY cannot run in a transaction, and its final file swap still needs an
        // exclusive lock. Preserve a stricter session timeout, including on cancellation.
        try (var st = c.createStatement()) {
            st.setQueryTimeout(60);
            int previous;
            try (var r = st.executeQuery("SELECT setting::int FROM pg_catalog.pg_settings WHERE name='lock_timeout'")) {
                if (!r.next()) throw new SQLException("Cannot verify lock_timeout");
                previous = r.getInt(1);
            }
            boolean change = previous == 0 || previous > 1000;
            if (change) st.execute("SET lock_timeout='1s'");
            try {
                st.execute("REPACK (CONCURRENTLY, ANALYZE) " + qualified);
            }
            finally {
                if (change) st.execute("SET lock_timeout=" + previous);
            }
        }
    }
}
