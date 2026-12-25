package net.coreprotect.database.statement;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import net.coreprotect.database.DatabaseSqlDialect;
import net.coreprotect.database.DatabaseType;

public final class StatementBatches {

    static final int SELECT_BATCH_SIZE = 500;

    private StatementBatches() {
        throw new IllegalStateException("Database class");
    }

    /**
     * Builds a batch lookup predicate: PostgreSQL uses a single stable {@code = ANY(?::<pgType>[])}
     * array bind (avoiding PreparedStatement cache churn per batch length); MySQL / MariaDB uses
     * {@code IN (?,?,...)}.
     */
    public static String buildBatchInSql(String queryPrefix, int count, String pgArrayCast, DatabaseType type) {
        return DatabaseSqlDialect.appendListPredicate(queryPrefix, count, pgArrayCast, type);
    }

    static void selectInInts(Connection connection, String query, Collection<Integer> values, DatabaseType type, RowReader read) throws SQLException {
        if (values == null || values.isEmpty()) {
            return;
        }
        if (type != null && type.isPostgreSQL()) {
            selectPgArray(connection, query, values, "int4", "int", Integer[]::new, read);
            return;
        }
        selectIn(connection, query, values, PreparedStatement::setInt, read);
    }

    static void selectInLongs(Connection connection, String query, Collection<Long> values, DatabaseType type, RowReader read) throws SQLException {
        if (values == null || values.isEmpty()) {
            return;
        }
        if (type != null && type.isPostgreSQL()) {
            selectPgArray(connection, query, values, "int8", "bigint", Long[]::new, read);
            return;
        }
        selectIn(connection, query, values, PreparedStatement::setLong, read);
    }

    static void selectInUuids(Connection connection, String query, Collection<UUID> values, DatabaseType type, RowReader read) throws SQLException {
        if (values == null || values.isEmpty()) {
            return;
        }
        if (type != null && type.isPostgreSQL()) {
            selectPgArray(connection, query, values, "uuid", "uuid", UUID[]::new, read);
            return;
        }
        selectIn(connection, query, values, (statement, index, uuid) -> {
            if (uuid == null) {
                statement.setNull(index, Types.VARCHAR);
            }
            else {
                statement.setString(index, uuid.toString());
            }
        }, read);
    }

    private static <T> void selectPgArray(Connection connection, String query, Collection<T> values,
            String jdbcTypeName, String pgArrayCast, java.util.function.IntFunction<T[]> arrayFactory, RowReader read) throws SQLException {
        List<T> items = new ArrayList<>(values);
        String sql = buildBatchInSql(query, 1, pgArrayCast, DatabaseType.POSTGRESQL);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int offset = 0; offset < items.size(); offset += SELECT_BATCH_SIZE) {
                int end = Math.min(items.size(), offset + SELECT_BATCH_SIZE);
                T[] slice = items.subList(offset, end).toArray(arrayFactory.apply(end - offset));
                Array jdbcArray = connection.createArrayOf(jdbcTypeName, slice);
                try {
                    statement.setArray(1, jdbcArray);
                    readRows(statement, read);
                }
                finally {
                    try {
                        jdbcArray.free();
                    }
                    catch (SQLException ignored) {
                        // Driver may not support free() or already freed.
                    }
                }
            }
        }
    }

    static <T> void selectIn(Connection connection, String query, Collection<T> values, ParameterBinder<T> bind, RowReader read) throws SQLException {
        if (values == null || values.isEmpty()) {
            return;
        }
        List<T> items = new ArrayList<>(values);
        for (int offset = 0; offset < items.size(); offset += SELECT_BATCH_SIZE) {
            int count = Math.min(SELECT_BATCH_SIZE, items.size() - offset);
            String sql = buildBatchInSql(query, count, null, DatabaseType.MYSQL);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                for (int index = 0; index < count; index++) {
                    bind.set(statement, index + 1, items.get(offset + index));
                }
                readRows(statement, read);
            }
        }
    }

    static void readRows(PreparedStatement statement, RowReader read) throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                read.accept(rows);
            }
        }
    }

    @FunctionalInterface
    interface ParameterBinder<T> {
        void set(PreparedStatement statement, int index, T value) throws SQLException;
    }

    @FunctionalInterface
    interface RowReader {
        void accept(ResultSet row) throws SQLException;
    }
}
