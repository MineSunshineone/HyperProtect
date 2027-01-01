package net.coreprotect.database.lookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import net.coreprotect.database.Database;
import net.coreprotect.database.statement.UserStatement;

public class PlayerLookup {

    /** Return the first invalid exclusion; a later valid actor must not override it. */
    public static String findInvalidExcludedUser(Connection connection, List<String> excludedUsers) throws SQLException {
        for (String user : excludedUsers) {
            if ("#global".equals(user) || (!"#hopper".equals(user) && UserStatement.findId(connection, user) < 0)) {
                return user;
            }
        }
        return null;
    }

    public static boolean playerExists(Connection connection, String user) {
        try {
            return UserStatement.findId(connection, user) > -1;
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return false;
    }

}
