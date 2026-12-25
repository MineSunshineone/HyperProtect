package net.coreprotect.utility;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseSqlDialect;
import net.coreprotect.database.DatabaseType;

public class DatabaseUtils {

    private DatabaseUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static <K, V extends Comparable<? super V>> List<Map.Entry<K, V>> entriesSortedByValues(Map<K, V> map) {
        if (map == null || map.isEmpty()) {
            return new ArrayList<>();
        }
        List<Map.Entry<K, V>> sortedEntries = new ArrayList<>(map.entrySet());
        sortedEntries.sort(Map.Entry.comparingByValue());
        return sortedEntries;
    }

    public static byte[] getBytes(ResultSet resultSet, String column) throws SQLException {
        try {
            return resultSet.getBytes(column);
        }
        catch (SQLFeatureNotSupportedException e) {
            return resultSet.getBytes(resultSet.findColumn(column));
        }
    }

    public static String caseInsensitiveEquals(String column) {
        return caseInsensitiveEquals(column, ConfigHandler.databaseType);
    }

    public static String caseInsensitiveEquals(String column, DatabaseType dialect) {
        return DatabaseSqlDialect.caseInsensitiveEquals(dialect, column);
    }

}
