package top.minesunshineone.hyperprotect.database.capability;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Shared transaction-safe {@link Savepoint} helpers for optional probes and DDL statements.
 *
 * <p>When the connection is inside an explicit transaction ({@code autoCommit == false}),
 * wraps the operation in a savepoint so a failed probe or unsupported optional DDL rolls
 * back cleanly without aborting the caller's transaction.
 */
public final class JdbcSavepoints {

    private static final AtomicLong SAVEPOINT_SEQ = new AtomicLong(0L);

    @FunctionalInterface
    public interface SqlAction {
        void execute() throws SQLException;
    }

    @FunctionalInterface
    public interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    private JdbcSavepoints() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Executes an optional SQL action guarded by a savepoint when {@code autoCommit == false}.
     *
     * @return {@code true} if the action succeeded, {@code false} if a {@link SQLException} occurred
     */
    public static boolean runOptional(Connection connection, String savepointPrefix, SqlAction action) {
        return runOptional(connection, savepointPrefix, action, null, null);
    }

    /**
     * Executes an optional SQL action guarded by a savepoint when {@code autoCommit == false},
     * optionally logging a warning on failure.
     */
    public static boolean runOptional(
            Connection connection,
            String savepointPrefix,
            SqlAction action,
            Logger logger,
            String warningPrefix) {
        Objects.requireNonNull(action, "action");
        try {
            return runInSavepoint(connection, savepointPrefix, () -> {
                action.execute();
                return true;
            });
        }
        catch (SQLException failure) {
            if (logger != null && warningPrefix != null && !warningPrefix.isEmpty()) {
                logger.warning(warningPrefix + failure.getMessage());
            }
            return false;
        }
    }

    /**
     * Executes an optional SQL query guarded by a savepoint when {@code autoCommit == false},
     * returning {@code fallback} if a {@link SQLException} occurs.
     */
    public static <T> T queryOptional(
            Connection connection,
            String savepointPrefix,
            SqlSupplier<T> supplier,
            T fallback) {
        try {
            return runInSavepoint(connection, savepointPrefix, supplier);
        }
        catch (SQLException ignored) {
            return fallback;
        }
    }

    /**
     * Executes a SQL supplier guarded by a savepoint when {@code autoCommit == false},
     * propagating any {@link SQLException}, {@link RuntimeException}, or {@link Error}
     * after rolling back and releasing the savepoint.
     */
    public static <T> T runInSavepoint(
            Connection connection,
            String savepointPrefix,
            SqlSupplier<T> supplier) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(supplier, "supplier");
        // Never execute unguarded SQL when a transaction exists but SAVEPOINT failed.
        Savepoint savepoint = connection.getAutoCommit() ? null : createSavepoint(connection, savepointPrefix);
        try {
            T value = supplier.get();
            if (savepoint != null) connection.releaseSavepoint(savepoint);
            return value;
        }
        catch (SQLException | RuntimeException | Error failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    /**
     * Rolls back any uncommitted transaction state and restores {@code autoCommit = true},
     * ensuring cleanup exceptions on broken connections never mask {@code primaryFailure}.
     */
    public static void rollbackAndRestoreAutoCommit(Connection connection, Throwable primaryFailure)
            throws SQLException {
        if (connection == null) return;
        SQLException cleanupFailure = null;
        try {
            connection.rollback();
        }
        catch (SQLException e) {
            if (primaryFailure != null) primaryFailure.addSuppressed(e);
            else cleanupFailure = e;
        }
        try {
            connection.setAutoCommit(true);
        }
        catch (SQLException e) {
            if (primaryFailure != null) primaryFailure.addSuppressed(e);
            else if (cleanupFailure != null) cleanupFailure.addSuppressed(e);
            else cleanupFailure = e;
        }
        if (cleanupFailure != null) throw cleanupFailure;
    }

    private static Savepoint createSavepoint(Connection connection, String prefix) throws SQLException {
        Savepoint named;
        try {
            named = connection.setSavepoint(sanitizePrefix(prefix) + "_" + SAVEPOINT_SEQ.incrementAndGet());
        }
        catch (java.sql.SQLFeatureNotSupportedException unsupported) {
            named = null;
        }
        Savepoint result = named != null ? named : connection.setSavepoint();
        if (result == null) throw new SQLException("JDBC driver did not create a savepoint");
        return result;
    }

    private static String sanitizePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return "hp_sp";
        }
        StringBuilder sb = new StringBuilder(Math.min(32, prefix.length()));
        for (int i = 0; i < prefix.length() && sb.length() < 32; i++) {
            char c = prefix.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_') {
                sb.append(c);
            }
        }
        if (sb.isEmpty() || Character.isDigit(sb.charAt(0))) {
            return "hp_sp";
        }
        return sb.toString();
    }
}
