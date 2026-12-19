package net.coreprotect.database.statement;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.serialize.EntityDataCodec;
import net.coreprotect.utility.serialize.EntityDataCodec.Kind;

public class EntityStatement {

    private EntityStatement() {
        throw new IllegalStateException("Database class");
    }

    public static int insert(ConsumerWriteBatch batch, int time, List<Object> data) {
        try {
            byte[] serializedData = serializeData(data, Kind.ENTITY);
            if (serializedData == null) {
                return 0;
            }
            return batch.addEntity(time, serializedData);
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }

        return 0;
    }

    public static byte[] serializeData(List<Object> data) {
        return serializeData(data, Kind.ENTITY_SPAWN);
    }

    public static byte[] serializeData(List<Object> data, Kind kind) {
        return serializeData(data, kind, ConfigHandler.databaseType);
    }

    public static byte[] serializeData(List<Object> data, Kind kind, DatabaseType databaseType) {
        if (data == null) {
            return null;
        }

        try {
            return EntityDataCodec.encode(kind, data);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return null;
        }
    }

    public static List<Object> loadDataById(Connection connection, String table, int rowId) {
        List<Object> result = new ArrayList<>();
        if (connection == null || table == null || table.isEmpty()) {
            return result;
        }
        String sql = "SELECT data FROM " + table + " WHERE rowid = ? LIMIT 1";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, rowId);
            try (ResultSet resultSet = ps.executeQuery()) {
                if (resultSet.next()) {
                    result = readData(resultSet, "data", Kind.ENTITY);
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return result;
    }

    public static List<Object> getData(Statement statement, String query) {
        List<Object> result = new ArrayList<>();

        try (ResultSet resultSet = statement.executeQuery(query)) {
            while (resultSet.next()) {
                result = readData(resultSet, "data", Kind.ENTITY);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    public static Map<Integer, List<Object>> loadData(Connection connection, Collection<Integer> rowIds) throws SQLException {
        Map<Integer, List<Object>> result = new HashMap<>();
        String query = "SELECT rowid AS id,data FROM " + ConfigHandler.prefix + "entity WHERE rowid";
        StatementBatches.selectInInts(connection, query, rowIds, ConfigHandler.databaseType, row -> {
            List<Object> data = readData(row, "data", Kind.ENTITY);
            if (!data.isEmpty()) {
                result.put(row.getInt("id"), data);
            }
        });
        return result;
    }

    /**
     * Fast primary-key lookup of an entity snapshot's event timestamp so callers can prune
     * TimescaleDB hypertable chunks instead of scanning {@code hp_block} without time bounds.
     */
    public static Long findTime(Connection connection, long rowId) throws SQLException {
        String query = "SELECT time FROM " + ConfigHandler.prefix + "entity WHERE rowid = ? LIMIT 1";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setLong(1, rowId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    long value = resultSet.getLong("time");
                    return resultSet.wasNull() ? null : Long.valueOf(value);
                }
            }
        }
        return null;
    }

    public static List<Object> deserializeData(byte[] data) {
        return deserializeData(data, Kind.ENTITY_SPAWN);
    }

    public static List<Object> deserializeData(byte[] data, Kind kind) {
        List<Object> result = new ArrayList<>();
        if (data == null || !EntityDataCodec.isEncoded(data)) {
            return result;
        }

        try {
            return EntityDataCodec.decode(kind, data);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return result;
        }
    }

    public static List<Object> readData(ResultSet resultSet, String column, Kind kind) throws SQLException {
        return deserializeData(DatabaseUtils.getBytes(resultSet, column), kind);
    }
}
