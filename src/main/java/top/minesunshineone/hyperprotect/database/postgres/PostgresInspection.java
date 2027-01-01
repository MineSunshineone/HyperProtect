package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.language.Phrase;
import top.minesunshineone.hyperprotect.database.DatabasePlan;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Kind;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Mode;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Options;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Step;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCapabilities;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.capability.JdbcSavepoints;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Read-only inventory and explicit, individually atomic maintenance of plugin-owned indexes. */
public final class PostgresInspection {
    private static final Pattern LEGACY_LOWER_TRGM_GIN = Pattern.compile(
            " USING gin \\(lower\\((?:message|\\(message\\)::text)\\) (?:(?:\"[^\"]+\"|[a-z0-9_]+)\\.)?gin_trgm_ops\\)$",
            Pattern.CASE_INSENSITIVE);

    private PostgresInspection() {}

    record Index(long oid, String definition, boolean valid, boolean standardShape, boolean noPredicate, boolean primary) {
        boolean replaceable() {
            return valid && standardShape && noPredicate;
        }

        boolean invalidRebuildable() {
            return !valid && standardShape;
        }
    }

    private record Table(long oid, Map<String, Index> indexes) {}

    private static Map<String, Table> catalog(Connection c, String prefix) throws SQLException {
        var tables = new HashMap<String, Table>();
        try (var q = c.prepareStatement("""
                SELECT t.relname,t.oid,i.relname,i.oid,pg_get_indexdef(i.oid),
                       x.indisvalid,
                       NOT (x.indisunique OR x.indisprimary OR x.indisexclusion OR x.indisreplident
                       OR x.indisclustered OR i.relispartition) AND i.reloptions IS NULL
                       AND i.reltablespace=0 AND obj_description(i.oid,'pg_class') IS NULL,
                       x.indpred IS NULL,
                       x.indisvalid AND x.indisprimary
                FROM pg_catalog.pg_class t JOIN pg_catalog.pg_namespace n ON n.oid=t.relnamespace
                LEFT JOIN pg_catalog.pg_index x ON x.indrelid=t.oid
                LEFT JOIN pg_catalog.pg_class i ON i.oid=x.indexrelid
                WHERE n.nspname=current_schema() AND t.relkind IN ('p','r') AND starts_with(t.relname::text,?)
                AND NOT t.relispartition
                """)) {
            q.setString(1, prefix);
            try (var r = q.executeQuery()) {
                while (r.next()) {
                    long oid = r.getLong(2);
                    Table t = tables.computeIfAbsent(r.getString(1), k -> new Table(oid, new HashMap<>()));
                    if (r.getString(3) != null) {
                        t.indexes.put(r.getString(3), new Index(
                                r.getLong(4), r.getString(5), r.getBoolean(6),
                                r.getBoolean(7), r.getBoolean(8), r.getBoolean(9)));
                    }
                }
            }
        }
        return tables;
    }

    private static Map<String, String> expected(String prefix, String opClass) {
        var ddl = new ArrayList<>(PostgresSchema.buildStandardIndexStatements(prefix));
        if (opClass != null) ddl.addAll(PostgresDdl.buildOptionalTrgmIndexStatements(prefix, opClass));
        Map<String, String> result = new LinkedHashMap<>();
        for (String sql : ddl) result.put(PostgresSchema.parseCreateIndexTarget(sql).indexName(), sql);
        return result;
    }

    // Do not rebuild arbitrary user definitions merely because the name matches.
    static boolean legacy(Index index, String sql) {
        if (!index.replaceable()) return false;
        String actual = index.definition.replace("\"time\"", "time");
        String columns = sql.substring(sql.indexOf('('));
        if (columns.endsWith(" INCLUDE (x, y, z)")) {
            columns = columns.substring(0, columns.indexOf(" INCLUDE"));
            if (actual.endsWith(" USING btree " + columns)) return true;
        }
        if (columns.endsWith("time DESC, rowid DESC)")) {
            return actual.endsWith(" USING btree " + columns.replace(", rowid DESC)", ")"));
        }
        return sql.contains(" USING gin ") && LEGACY_LOWER_TRGM_GIN.matcher(actual).find();
    }

    static boolean needsRebuild(Index index, String sql) {
        return legacy(index, sql) || index.invalidRebuildable();
    }

    private static boolean canTrim(Table table, Index idx) {
        return idx != null && idx.replaceable() && idx.definition.endsWith(" USING btree (\"time\" DESC)")
                && table.indexes.values().stream().anyMatch(i -> i.primary
                        && i.definition.endsWith(" USING btree (\"time\", rowid)"));
    }

    private record TimescaleInspectionContext(String targetSuffix, Set<String> compressed, boolean allowCompressed) {
        static final TimescaleInspectionContext NONE = new TimescaleInspectionContext("", Set.of(), false);

        boolean isDeferred(String table) {
            return compressed.contains(table) && !allowCompressed;
        }
    }

    public static DatabasePlan inspect(Connection c, Options o) throws SQLException, InterruptedException {
        String p = o.prefix();
        var caps = DatabaseCatalogProbe.probePostgres(c, o.type(), o.type());
        var notes = new ArrayList<String>();
        var steps = new ArrayList<Step>();
        String target = "PostgreSQL " + caps.serverVersion() + " / " + c.getCatalog() + "." + c.getSchema() + " / " + p;
        var tables = catalog(c, p);
        if (!tables.containsKey(p + "block")) {
            throw new SQLException("Missing block table in current schema");
        }
        addExtensionNotes(c, o, caps, notes);
        TimescaleInspectionContext ts = o.type().isTimescaleDB()
                ? inspectTimescaleContext(c, o, caps, notes)
                : TimescaleInspectionContext.NONE;
        if (!ts.targetSuffix().isEmpty()) {
            target += ts.targetSuffix();
        }
        describeHeaps(c, p, notes);
        addInvalidIndexNotes(tables, notes);
        if (o.mode() == Mode.REPACK) {
            inspectRepackPlan(c, o, caps, notes, steps);
            return new DatabasePlan(target, notes, steps);
        }
        var deferred = new ArrayList<String>();
        if (o.mode() == Mode.REPAIR) {
            planRepairSteps(p, caps.pgTrgmOperatorClass(), tables, ts, steps, deferred);
        }
        planTrimSteps(o, tables, ts, notes, steps, deferred);
        if (!deferred.isEmpty()) {
            notes.add(Phrase.build(Phrase.DB_DEFERRED, String.join(", ", deferred)));
        }
        return new DatabasePlan(target, notes, steps);
    }

    private static void addExtensionNotes(Connection c, Options o, DatabaseCapabilities caps, List<String> notes) {
        if (caps.supportsNativeRepack() && o.mode() != Mode.REPACK
                && DatabaseCatalogProbe.probeExtensionSchema(c, "pgstattuple") == null) {
            notes.add(Phrase.build(Phrase.DB_EXTENSION, "pgstattuple (REPACK)"));
        }
        if (!caps.pgTrgmAvailable()) {
            notes.add(Phrase.build(Phrase.DB_EXTENSION, "pg_trgm"));
        }
    }

    private static TimescaleInspectionContext inspectTimescaleContext(
            Connection c, Options o, DatabaseCapabilities caps, List<String> notes) throws SQLException {
        var profile = caps.timescaleProfile();
        if (!profile.isAvailable()) {
            throw new SQLException("TimescaleDB not detected");
        }
        profile.checkServerCompatibility(caps.serverVersion());
        String suffix = " / TimescaleDB " + profile.version();
        String warning = caps.postgresProfile().timescaleCompatibilityWarning();
        if (warning != null) {
            notes.add(warning);
        }
        Set<String> compressed = PostgresSchema.readCompressedHypertables(c);
        var locks = PostgresMaintenance.checkTimescaleLockCapacity(c);
        boolean allowCompressed = o.compressedDdl() && profile.supportsCompressedIndexDdl()
                && locks != null && !locks.insufficient();
        describeLayout(c, o.prefix(), profile, notes);
        return new TimescaleInspectionContext(suffix, compressed, allowCompressed);
    }

    private static void addInvalidIndexNotes(Map<String, Table> tables, List<String> notes) {
        var invalid = tables.values().stream()
                .flatMap(t -> t.indexes.entrySet().stream())
                .filter(e -> !e.getValue().valid)
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        if (!invalid.isEmpty()) {
            notes.add(Phrase.build(Phrase.DB_ACTION, "INVALID", String.join(", ", invalid)));
        }
    }

    private static void inspectRepackPlan(
            Connection c, Options o, DatabaseCapabilities caps, List<String> notes, List<Step> steps)
            throws SQLException, InterruptedException {
        if (o.type().isTimescaleDB() || !caps.supportsNativeRepack()) {
            notes.add(Phrase.build(Phrase.DB_NOT_APPLICABLE));
        }
        else if (o.repackMiB() == 0) {
            notes.add(Phrase.build(Phrase.DB_OPTION, "postgres-repack-max-mib"));
        }
        else if (DatabaseCatalogProbe.probeExtensionSchema(c, "pgstattuple") == null) {
            notes.add(Phrase.build(Phrase.DB_EXTENSION, "pgstattuple"));
        }
        else {
            var candidate = PostgresRepack.candidate(c, o.prefix(), o.repackMiB(), null);
            if (candidate != null) {
                steps.add(new Step(Kind.REPACK, candidate.table(), candidate.table(), candidate.oid(), 0));
            }
        }
    }

    private static void planRepairSteps(
            String prefix, String opClass, Map<String, Table> tables,
            TimescaleInspectionContext ts, List<Step> steps, List<String> deferred) throws SQLException {
        for (var entry : expected(prefix, opClass).entrySet()) {
            String name = entry.getKey();
            String table = PostgresSchema.parseCreateIndexTarget(entry.getValue()).tableName();
            var t = tables.get(table);
            if (t == null) {
                throw new SQLException("Missing plugin table: " + table);
            }
            Index idx = t.indexes.get(name);
            if (idx != null && !needsRebuild(idx, entry.getValue())) {
                continue;
            }
            if (ts.isDeferred(table)) {
                deferred.add(name);
            }
            else {
                Kind kind = idx == null ? Kind.CREATE : Kind.REBUILD;
                long oldOid = idx == null ? 0 : idx.oid;
                steps.add(new Step(kind, table, name, t.oid, oldOid));
            }
        }
    }

    private static void planTrimSteps(
            Options o, Map<String, Table> tables, TimescaleInspectionContext ts,
            List<String> notes, List<Step> steps, List<String> deferred) {
        if (!o.type().isTimescaleDB()) {
            if (o.mode() == Mode.TRIM) {
                notes.add(Phrase.build(Phrase.DB_NOT_APPLICABLE));
            }
            return;
        }
        var redundant = new ArrayList<String>();
        for (String suffix : PostgresSchema.ALL_EVENT_TABLES) {
            String table = o.prefix() + suffix;
            String name = table + "_time_idx";
            Table t = tables.get(table);
            if (t == null || !canTrim(t, t.indexes.get(name))) {
                continue;
            }
            if (o.mode() != Mode.TRIM) {
                redundant.add(name);
            }
            else if (ts.isDeferred(table)) {
                deferred.add(name);
            }
            else {
                steps.add(new Step(Kind.TRIM, table, name, t.oid, t.indexes.get(name).oid));
            }
        }
        if (!redundant.isEmpty()) {
            notes.add(Phrase.build(Phrase.DB_REDUNDANT, String.join(", ", redundant)));
        }
    }

    private static void describeLayout(Connection c, String p, TimescaleVersionProfile profile, List<String> notes) throws SQLException {
        String view = profile.supportsColumnstoreSyntax() ? "hypertable_columnstore_settings" : "hypertable_compression_settings";
        try (var q = c.prepareStatement("SELECT d.integer_interval,h.segmentby::text,h.orderby::text FROM timescaledb_information.dimensions d "
                + "LEFT JOIN timescaledb_information." + view + " h ON h.hypertable=to_regclass(format('%I.%I',d.hypertable_schema,d.hypertable_name)) "
                + "WHERE d.hypertable_schema=current_schema() AND d.hypertable_name=? AND d.column_name='time'")) {
            q.setString(1, p+"block");
            try (var r = q.executeQuery()) {
                if (!r.next()) throw new SQLException("Cannot verify block hypertable");
                notes.add("block: " + r.getLong(1)/3600 + "h | segmentby=" + r.getString(2) + " | orderby=" + r.getString(3));
            }
        }
    }

    private static void describeHeaps(Connection c, String p, List<String> notes) throws SQLException {
        try (var q = c.prepareStatement("SELECT relname,pg_total_relation_size(relid)/1048576,n_dead_tup,n_live_tup "
                + "FROM pg_stat_user_tables WHERE schemaname=current_schema() AND relname IN (?,?) ORDER BY relname")) {
            q.setString(1, p + "rollback_state");
            q.setString(2, p + "entity_spawn");
            try (var r = q.executeQuery()) {
                while (r.next()) notes.add(Phrase.build(Phrase.DB_HEAP, r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
            }
        }
    }

    public static void apply(Connection c, Options o, Step step) throws SQLException, InterruptedException {
        if (step.kind() == Kind.REPACK) {
            applyRepackStep(c, o, step);
            return;
        }
        if (!PostgresMaintenance.canStartIndexDdl(c, step.table(), step.kind() != Kind.CREATE)) {
            throw new SQLException("Table busy", "55P03");
        }
        c.setAutoCommit(false);
        Throwable primaryFailure = null;
        try (var st = c.createStatement()) {
            executeLockedIndexDdl(c, st, o, step);
            c.commit();
        }
        catch (SQLException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        }
        finally {
            JdbcSavepoints.rollbackAndRestoreAutoCommit(c, primaryFailure);
        }
    }

    private static void applyRepackStep(Connection c, Options o, Step step) throws SQLException, InterruptedException {
        var candidate = PostgresRepack.candidate(c, o.prefix(), o.repackMiB(), null);
        if (o.mode() != Mode.REPACK || o.type().isTimescaleDB()
                || candidate == null || candidate.oid() != step.tableOid()) {
            throw new SQLException("REPACK candidate changed");
        }
        PostgresRepack.execute(c, candidate);
    }

    private static void executeLockedIndexDdl(Connection c, Statement st, Options o, Step step) throws SQLException {
        st.execute("SET LOCAL lock_timeout='1s'");
        st.execute("SET LOCAL statement_timeout='60s'");
        st.execute("LOCK TABLE ONLY " + TablePrefix.quoteIdentifier(step.table(), DatabaseType.POSTGRESQL)
                + " IN SHARE UPDATE EXCLUSIVE MODE NOWAIT");
        // Refresh the specific index under its parent lock. Avoid calling the complete
        // diagnostic scan (stats, layouts and extension probes) once per DDL statement.
        Table before = catalog(c, o.prefix()).get(step.table());
        if (before == null || before.oid != step.tableOid()) {
            throw new SQLException("Table changed");
        }
        String sql = expected(o.prefix(), PostgresSchema.trgmOperatorClass(c)).get(step.name());
        if (!isStepPlanStillValid(o, step, before, before.indexes.get(step.name()), sql)) {
            throw new SQLException("Index plan changed");
        }
        verifyCompressedIndexDdlAllowed(c, o, step.table());
        if (step.kind() != Kind.CREATE) {
            st.execute("DROP INDEX " + TablePrefix.quoteIdentifier(step.name(), DatabaseType.POSTGRESQL));
        }
        if (step.kind() != Kind.TRIM) {
            st.execute(sql);
        }
        verifyIndexStepApplied(c, o.prefix(), step);
    }

    private static boolean isStepPlanStillValid(Options o, Step step, Table before, Index old, String sql) {
        return switch (step.kind()) {
            case CREATE -> sql != null && old == null;
            case REBUILD -> sql != null && old != null && old.oid == step.indexOid() && needsRebuild(old, sql);
            case TRIM -> isTrimStepStillValid(o, step, before, old);
            default -> false;
        };
    }

    private static boolean isTrimStepStillValid(Options o, Step step, Table before, Index old) {
        if (o.mode() != Mode.TRIM || !o.type().isTimescaleDB()) {
            return false;
        }
        boolean knownEventTable = PostgresSchema.ALL_EVENT_TABLES.stream()
                .anyMatch(t -> step.table().equals(o.prefix() + t));
        return knownEventTable
                && step.name().equals(step.table() + "_time_idx")
                && canTrim(before, old)
                && old.oid == step.indexOid();
    }

    private static void verifyCompressedIndexDdlAllowed(Connection c, Options o, String table) throws SQLException {
        if (!o.type().isTimescaleDB() || !PostgresSchema.readCompressedHypertables(c).contains(table)) {
            return;
        }
        var capacity = PostgresMaintenance.checkTimescaleLockCapacity(c);
        if (!o.compressedDdl() || capacity == null || capacity.insufficient()
                || !DatabaseCatalogProbe.requireTimescaleProfile(c).supportsCompressedIndexDdl()) {
            throw new SQLException("Compressed index maintenance not available");
        }
    }

    private static void verifyIndexStepApplied(Connection c, String prefix, Step step) throws SQLException {
        Table after = catalog(c, prefix).get(step.table());
        Index afterIdx = after == null ? null : after.indexes.get(step.name());
        boolean verified = step.kind() == Kind.TRIM ? afterIdx == null : (afterIdx != null && afterIdx.valid);
        if (!verified) {
            throw new SQLException("Index not verified");
        }
    }
}
