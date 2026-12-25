package top.minesunshineone.hyperprotect.database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.language.Phrase;
import top.minesunshineone.hyperprotect.database.capability.DatabaseCatalogProbe;
import top.minesunshineone.hyperprotect.database.mysql.MysqlSchema;
import top.minesunshineone.hyperprotect.database.postgres.PostgresInspection;

/** A preview contains no connection, credentials, user-supplied SQL or live metrics in its identity. */
public record DatabasePlan(String target, List<String> observations, List<Step> steps) {
    public enum Mode { REPAIR, TRIM, REPACK }
    public enum Kind { CREATE, REBUILD, TRIM, REPACK }
    public record Step(Kind kind, String table, String name, long tableOid, long indexOid) {}
    public record Options(DatabaseType type, String prefix, Mode mode, boolean compressedDdl, int repackMiB) {
        public Options { TablePrefix.of(prefix); }
    }

    public DatabasePlan {
        observations = List.copyOf(observations);
        steps = List.copyOf(steps);
    }

    public boolean sameWork(DatabasePlan other) {
        return target.equals(other.target) && steps.equals(other.steps);
    }

    public static DatabasePlan inspect(Connection c, Options options) throws SQLException, InterruptedException {
        if (options.type().isPostgreSQL()) return PostgresInspection.inspect(c, options);
        var caps = DatabaseCatalogProbe.probe(c, options.type());
        String prefix = options.prefix();
        String table = prefix + "entity_spawn";
        var notes = new ArrayList<String>();
        var steps = new ArrayList<Step>();
        try (var q = c.prepareStatement("SELECT ENGINE,TABLE_COLLATION FROM information_schema.tables "
                + "WHERE table_schema=DATABASE() AND table_name=?")) {
            q.setString(1, table);
            q.setQueryTimeout(5);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw new SQLException("Missing entity_spawn table");
                notes.add(table + ": " + rs.getString(1) + " / " + rs.getString(2));
            }
        }
        if (options.mode() != Mode.REPAIR) notes.add(Phrase.build(Phrase.DB_NOT_APPLICABLE));
        else if (!MysqlSchema.hasSpawnBlockIndex(c, prefix)) {
            steps.add(new Step(Kind.CREATE, table, "entity_spawn_block_rowid_index", 0, 0));
        }
        return new DatabasePlan(caps.vendor().displayName() + " " + caps.serverVersion() + " / " + c.getCatalog() + " / " + prefix, notes, steps);
    }

    public static void apply(Connection c, Options options, Step step) throws SQLException, InterruptedException {
        if (options.type().isPostgreSQL()) PostgresInspection.apply(c, options, step);
        else {
            MysqlSchema.ensureSpawnBlockIndex(c, options.prefix(), true);
            if (!MysqlSchema.hasSpawnBlockIndex(c, options.prefix())) throw new SQLException("Index not verified");
        }
    }
}
