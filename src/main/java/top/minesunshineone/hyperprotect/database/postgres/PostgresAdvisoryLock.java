package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PostgreSQL session-level distributed advisory lock using {@code pg_try_advisory_lock(hashtext(?))}.
 *
 * <p>Replaces the legacy 4-second {@code UPDATE co_database_lock} heartbeat polling loop on PostgreSQL/TimescaleDB:
 * zero write amplification, zero lock-table contention, and instant kernel-level release by PostgreSQL if the
 * Minecraft server process crashes or disconnects.
 */
public final class PostgresAdvisoryLock implements AutoCloseable {

    public static final long DEFAULT_STARTUP_WAIT_MILLIS = 16_000L;
    public static final long DEFAULT_RETRY_MILLIS = 500L;

    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection open() throws SQLException;
    }

    private final Connection connection;
    private final String lockKey;
    private final AtomicBoolean held = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private PostgresAdvisoryLock(Connection connection, String lockKey) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.lockKey = Objects.requireNonNull(lockKey, "lockKey");
        this.held.set(true);
    }

    public static String buildLockKey(String schema, String prefix) {
        String safeSchema = (schema == null || schema.isBlank()) ? "public" : schema.trim();
        String safePrefix = (prefix == null) ? "" : prefix.trim();
        return safeSchema + "." + safePrefix;
    }

    /**
     * Attempts to acquire the session-level advisory lock on a dedicated PostgreSQL connection.
     *
     * @throws SQLException if the lock is currently held by another instance after {@code waitMillis} or connection fails
     */
    public static PostgresAdvisoryLock acquire(
            ConnectionSupplier connectionSupplier,
            String schema,
            String prefix,
            boolean wait,
            long waitMillis,
            long retryMillis) throws SQLException {
        Objects.requireNonNull(connectionSupplier, "connectionSupplier");
        Connection conn = connectionSupplier.open();
        if (conn == null) {
            throw new SQLException("Unable to open PostgreSQL connection for advisory lock");
        }

        boolean acquired = false;
        try {
            String effectiveSchema = (schema == null || schema.isBlank()) ? resolveCurrentSchema(conn) : schema;
            String key = buildLockKey(effectiveSchema, prefix);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMillis));
            for (;;) {
                if (tryLock(conn, key)) {
                    acquired = true;
                    return new PostgresAdvisoryLock(conn, key);
                }
                long remainingNanos = deadline - System.nanoTime();
                if (!wait || remainingNanos <= 0L) {
                    throw new SQLException("PostgreSQL advisory lock '" + key + "' is held by another HyperProtect instance.");
                }
                long sleepNanos = Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(Math.max(50L, retryMillis)));
                try {
                    TimeUnit.NANOSECONDS.sleep(sleepNanos);
                }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Interrupted while waiting for PostgreSQL advisory lock '" + key + "'", interrupted);
                }
            }
        }
        finally {
            if (!acquired) {
                closeQuietly(conn);
            }
        }
    }

    private static String resolveCurrentSchema(Connection conn) {
        try (java.sql.Statement st = conn.createStatement()) {
            if (st != null) {
                try (ResultSet rs = st.executeQuery("SELECT COALESCE(current_schema(), 'public')")) {
                    if (rs != null && rs.next()) {
                        String current = rs.getString(1);
                        if (current != null && !current.isBlank()) {
                            return current.trim();
                        }
                    }
                }
            }
        }
        catch (SQLException ignored) {
        }
        return "public";
    }

    private static boolean tryLock(Connection conn, String key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs != null && rs.next() && rs.getBoolean(1);
            }
        }
    }

    public String lockKey() {
        return lockKey;
    }

    public boolean isHeld() {
        if (!held.get() || closed.get()) {
            return false;
        }
        try {
            return !connection.isClosed();
        }
        catch (SQLException exception) {
            return false;
        }
    }

    /**
     * Verifies the underlying session connection is still alive; marks the lock lost if disconnected.
     */
    public boolean verifyAlive(int timeoutSeconds) {
        if (!held.get() || closed.get()) {
            return false;
        }
        try {
            boolean valid = !connection.isClosed() && connection.isValid(Math.max(1, timeoutSeconds));
            if (!valid) {
                held.set(false);
            }
            return valid;
        }
        catch (SQLException exception) {
            held.set(false);
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        boolean wasHeld = held.getAndSet(false);
        if (wasHeld) {
            try (PreparedStatement ps = connection.prepareStatement("SELECT pg_advisory_unlock(hashtext(?))")) {
                ps.setString(1, lockKey);
                ps.executeQuery().close();
            }
            catch (SQLException ignored) {
                // Closing the session connection guarantees PostgreSQL releases the lock anyway.
            }
        }
        closeQuietly(connection);
    }

    private static void closeQuietly(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.close();
        }
        catch (SQLException ignored) {
        }
    }
}
