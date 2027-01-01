package net.coreprotect.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import net.coreprotect.consumer.ConsumerState;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.Throwables;

public final class RelationalDatabaseLock implements AutoCloseable {

    public static final int INACTIVE = Database.DATABASE_LOCK_INACTIVE;
    public static final int ACTIVE = Database.DATABASE_LOCK_ACTIVE;
    public static final int MIGRATION_INCOMPLETE = Database.DATABASE_LOCK_MIGRATION_INCOMPLETE;
    public static final long EXPIRY_SECONDS = 15L;
    public static final long REFRESH_SECONDS = 4L;

    private static final int MAX_RENEWAL_ATTEMPTS = 2;
    private static final long STARTUP_WAIT_NANOS = TimeUnit.SECONDS.toNanos(EXPIRY_SECONDS + 1L);
    private static final long STARTUP_RETRY_NANOS = TimeUnit.SECONDS.toNanos(1L);

    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    @FunctionalInterface
    public interface SchemaChangeWork<T> {
        T execute(Connection connection) throws SQLException;
    }

    public static final class DatabaseLockOwnershipException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        public DatabaseLockOwnershipException(String message) {
            super(message);
        }

        public DatabaseLockOwnershipException(Throwable cause) {
            super("The HyperProtect database lock lease is no longer owned", cause);
        }
    }

    public static final class DatabaseMigrationIncompleteException extends SQLException {

        private static final long serialVersionUID = 1L;

        public DatabaseMigrationIncompleteException() {
            super("The selected HyperProtect database contains an incomplete HyperProtect migration and cannot be activated.");
        }

        public DatabaseMigrationIncompleteException(String message) {
            super(message);
        }
    }

    public static final class DatabaseLockMissingRowException extends SQLException {

        private static final long serialVersionUID = 1L;

        public DatabaseLockMissingRowException(String message) {
            super(message);
        }
    }

    public static final class DatabaseLockClaimException extends SQLException {

        private static final long serialVersionUID = 1L;
        private final int currentStatus;

        public DatabaseLockClaimException(int currentStatus, String message) {
            super(message);
            this.currentStatus = currentStatus;
        }

        public int getCurrentStatus() {
            return currentStatus;
        }
    }

    public final class LeaseScope implements AutoCloseable {

        private final AtomicBoolean released = new AtomicBoolean(false);

        @Override
        public void close() {
            close(null);
        }

        public void close(Connection idleConnection) {
            if (released.compareAndSet(false, true)) {
                endInProcessWork(idleConnection);
            }
        }
    }

    private final ConsumerState consumer = ConsumerState.active();
    private final ConnectionFactory factory;
    private final String updateSql;
    private final Runnable onLockLost;
    private final LongSupplier epochSeconds;
    private final ScheduledExecutorService heartbeat;
    private final boolean pooledConnection;
    private final BooleanSupplier connectionBusyCheck;
    private final BooleanSupplier sqliteBusyDeferral;
    private final Object pooledUpdateLock = new Object();

    private Connection connection;
    private volatile boolean owned;
    private volatile boolean closed;
    private volatile long ownedTime;
    private volatile int ownedStatus = ACTIVE;
    private volatile SQLException refreshFailure;
    private volatile int activeInProcessWork;
    private volatile boolean busyDeferred;
    private boolean lockLostNotified;

    private RelationalDatabaseLock(ConnectionFactory factory, Connection connection, String updateSql, long ownedTime,
            Runnable onLockLost, LongSupplier epochSeconds, long refreshMillis,
            boolean pooledConnection, BooleanSupplier connectionBusyCheck, BooleanSupplier sqliteBusyDeferral) {
        this.factory = factory;
        this.connection = connection;
        this.updateSql = updateSql;
        this.ownedTime = ownedTime;
        consumer.recordLockUpdate((int) ownedTime);
        this.owned = true;
        this.onLockLost = onLockLost;
        this.epochSeconds = epochSeconds;
        this.pooledConnection = pooledConnection;
        this.connectionBusyCheck = connectionBusyCheck;
        this.sqliteBusyDeferral = sqliteBusyDeferral;
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "HyperProtect-Database-Lease");
            thread.setDaemon(true);
            return thread;
        });
        if (refreshMillis > 0L) {
            this.heartbeat.scheduleWithFixedDelay(this::heartbeat, refreshMillis, refreshMillis, TimeUnit.MILLISECONDS);
        }
    }

    public static RelationalDatabaseLock claim(ConnectionFactory factory, String prefix, boolean enabled,
            Long retainedTime, boolean wait, Runnable onLockLost) throws SQLException {
        return claim(factory, prefix, enabled, retainedTime, wait, onLockLost,
                false, null, null);
    }

    static RelationalDatabaseLock claim(ConnectionFactory factory, String prefix, boolean enabled,
            Long retainedTime, boolean wait, Runnable onLockLost,
            boolean pooledConnection, BooleanSupplier connectionBusyCheck, BooleanSupplier sqliteBusyDeferral) throws SQLException {
        return claim(factory, prefix, enabled, retainedTime, wait, onLockLost,
                () -> System.currentTimeMillis() / 1000L,
                STARTUP_WAIT_NANOS, STARTUP_RETRY_NANOS, REFRESH_SECONDS * 1000L,
                pooledConnection, connectionBusyCheck, sqliteBusyDeferral);
    }

    static RelationalDatabaseLock claim(ConnectionFactory factory, String prefix, boolean enabled,
            Long retainedTime, boolean wait, Runnable onLockLost, LongSupplier epochSeconds,
            long waitNanos, long retryNanos, long refreshMillis) throws SQLException {
        return claim(factory, prefix, enabled, retainedTime, wait, onLockLost, epochSeconds,
                waitNanos, retryNanos, refreshMillis, false, null, null);
    }

    static RelationalDatabaseLock claim(ConnectionFactory factory, String prefix, boolean enabled,
            Long retainedTime, boolean wait, Runnable onLockLost, LongSupplier epochSeconds,
            long waitNanos, long retryNanos, long refreshMillis,
            boolean pooledConnection, BooleanSupplier connectionBusyCheck, BooleanSupplier sqliteBusyDeferral) throws SQLException {
        Connection initialConnection = factory.open();
        if (initialConnection == null) {
            return null;
        }

        String table = (prefix == null ? "" : prefix) + "database_lock";
        String updateSql = "UPDATE " + table + " SET status=?,time=? WHERE rowid=1";

        if (!enabled) {
            return validateDisabledLockStatus(initialConnection, table);
        }

        boolean acquired = false;
        try {
            String claimSql = buildClaimSql(updateSql, retainedTime);
            long deadline = System.nanoTime() + Math.max(0L, waitNanos);
            boolean reportedWait = false;
            for (;;) {
                long now = epochSeconds.getAsLong();
                if (tryExecuteClaimUpdate(initialConnection, claimSql, now, retainedTime)) {
                    if (pooledConnection) {
                        closeQuietly(initialConnection, null);
                        acquired = true;
                    }
                    RelationalDatabaseLock lock = new RelationalDatabaseLock(
                            factory, pooledConnection ? null : initialConnection, updateSql, now, onLockLost,
                            epochSeconds, refreshMillis, pooledConnection, connectionBusyCheck, sqliteBusyDeferral);
                    acquired = true;
                    return lock;
                }

                int status = readRequiredClaimableStatus(initialConnection, table);
                reportedWait = awaitNextClaimAttempt(status, wait, deadline, retryNanos, reportedWait);
            }
        }
        finally {
            if (!acquired) {
                closeQuietly(initialConnection, null);
            }
        }
    }

    private static RelationalDatabaseLock validateDisabledLockStatus(Connection initialConnection, String table) throws SQLException {
        try {
            Integer status = readStatus(initialConnection, table);
            if (status != null && status == MIGRATION_INCOMPLETE) {
                throw new DatabaseMigrationIncompleteException();
            }
            return null;
        }
        finally {
            closeQuietly(initialConnection, null);
        }
    }

    private static String buildClaimSql(String updateSql, Long retainedTime) {
        return updateSql + " AND (status=? OR (status=? AND "
                + (retainedTime == null ? "time<?" : "(time<? OR time=?)") + "))";
    }

    private static boolean tryExecuteClaimUpdate(Connection initialConnection, String claimSql, long now, Long retainedTime)
            throws SQLException {
        try (PreparedStatement statement = initialConnection.prepareStatement(claimSql)) {
            statement.setInt(1, ACTIVE);
            statement.setLong(2, now);
            statement.setInt(3, INACTIVE);
            statement.setInt(4, ACTIVE);
            statement.setLong(5, now - EXPIRY_SECONDS);
            if (retainedTime != null) {
                statement.setLong(6, retainedTime);
            }
            return statement.executeUpdate() == 1;
        }
    }

    private static int readRequiredClaimableStatus(Connection initialConnection, String table) throws SQLException {
        Integer status = readStatus(initialConnection, table);
        if (status != null && status == MIGRATION_INCOMPLETE) {
            throw new DatabaseMigrationIncompleteException();
        }
        if (status == null) {
            throw new DatabaseLockMissingRowException(
                    "The selected HyperProtect database is missing its database lock row.");
        }
        if (status != ACTIVE && status != INACTIVE) {
            throw new SQLException("The selected HyperProtect database has an invalid database lock row.");
        }
        return status;
    }

    private static boolean awaitNextClaimAttempt(int status, boolean wait, long deadline, long retryNanos, boolean reportedWait)
            throws SQLException {
        long remaining = deadline - System.nanoTime();
        if (!wait || remaining <= 0L) {
            if (wait) {
                Chat.sendConsoleMessage(Color.RED + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_2));
                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_3));
                Chat.sendConsoleMessage(Color.GREY + "[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_4));
            }
            throw new DatabaseLockClaimException(status,
                    status == ACTIVE ? "The selected HyperProtect database is locked by another instance."
                            : "Unable to acquire the HyperProtect database lock");
        }

        if (!reportedWait) {
            Chat.sendConsoleMessage("[HyperProtect] " + Phrase.build(Phrase.DATABASE_LOCKED_1));
        }

        long sleepNanos = retryNanos > 0L ? Math.min(remaining, retryNanos) : remaining;
        try {
            TimeUnit.NANOSECONDS.sleep(sleepNanos);
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while waiting for the HyperProtect database lock", exception);
        }
        return true;
    }

    public boolean isPooledConnection() {
        return pooledConnection;
    }

    public boolean isOwned() {
        return !closed && owned && (activeInProcessWork > 0
                || busyDeferred
                || isConnectionBusyLocked()
                || (epochSeconds.getAsLong() - ownedTime) <= EXPIRY_SECONDS);
    }

    public long ownedTime() {
        return ownedTime;
    }

    boolean ensureCurrent() {
        for (int attempt = 0; attempt < MAX_RENEWAL_ATTEMPTS; attempt++) {
            if (isOwned()) {
                return true;
            }
            if (closed || !owned) {
                return false;
            }
            heartbeat();
        }

        boolean notifyLost;
        synchronized (this) {
            if (isOwned()) {
                return true;
            }
            notifyLost = markLostLocked();
        }
        notifyLockLost(notifyLost);
        return false;
    }

    public void requireCurrent() {
        if (!ensureCurrent()) {
            throw ownershipLostException(refreshFailure);
        }
    }

    public LeaseScope beginInProcessWork() {
        LeaseScope scope = tryBeginInProcessWork();
        if (scope == null) {
            throw ownershipLostException(refreshFailure);
        }
        return scope;
    }

    LeaseScope tryBeginInProcessWork() {
        do {
            synchronized (this) {
                if (isOwned()) {
                    activeInProcessWork++;
                    return new LeaseScope();
                }
            }
        } while (ensureCurrent());
        return null;
    }

    public long prepareCommitRenewal(Connection target) throws SQLException {
        if (target == null) {
            throw new IllegalArgumentException("Commit connection cannot be null");
        }
        boolean notifyLost = false;
        SQLException failureCause = null;
        synchronized (this) {
            long now = epochSeconds.getAsLong();
            if (closed || !owned) {
                notifyLost = markLostLocked();
                failureCause = refreshFailure;
            }
            else {
                int updated = executeOwnedUpdate(target, ownedStatus, now, ownedStatus, ownedTime);
                if (updated == 1) {
                    return now;
                }
                notifyLost = markLostLocked();
            }
        }
        notifyLockLost(notifyLost);
        throw ownershipLostException(failureCause);
    }

    public void completeCommitRenewal(long renewedTime) {
        synchronized (this) {
            if (!closed && owned && renewedTime >= ownedTime) {
                ownedTime = renewedTime;
                refreshFailure = null;
                busyDeferred = false;
                consumer.recordLockUpdate((int) renewedTime);
            }
        }
    }

    public void renewOnConnection(Connection target) {
        if (target == null) {
            revalidate();
            return;
        }
        boolean notifyLost = false;
        boolean failed = false;
        SQLException failureCause = null;

        synchronized (this) {
            long now = epochSeconds.getAsLong();
            if (closed || !owned) {
                notifyLost = markLostLocked();
                failed = true;
                failureCause = refreshFailure;
            }
            else {
                try {
                    int updated = executeOwnedUpdate(target, ownedStatus, now, ownedStatus, ownedTime);
                    if (updated == 1) {
                        ownedTime = now;
                        refreshFailure = null;
                        busyDeferred = false;
                        consumer.recordLockUpdate((int) now);
                    }
                    else {
                        notifyLost = markLostLocked();
                        failed = true;
                        failureCause = refreshFailure;
                    }
                }
                catch (SQLException exception) {
                    refreshFailure = exception;
                    failureCause = exception;
                    failed = true;
                    if (isExpired(epochSeconds.getAsLong())) {
                        busyDeferred = false;
                        notifyLost = markLostLocked();
                    }
                }
            }
        }

        notifyLockLost(notifyLost);
        if (failed) {
            throw ownershipLostException(failureCause);
        }
    }

    public void revalidate() {
        if (pooledConnection) {
            revalidatePooled();
            return;
        }

        boolean notifyLost = false;
        boolean failed = false;
        SQLException failureCause = null;

        synchronized (this) {
            long now = epochSeconds.getAsLong();
            if (closed || !owned) {
                notifyLost = markLostLocked();
                failed = true;
                failureCause = refreshFailure;
            }
            else {
                try {
                    int updated = executeRevalidateUpdateWithRetry(now);
                    if (updated == 1) {
                        long renewedTime = epochSeconds.getAsLong();
                        ownedTime = now;
                        refreshFailure = null;
                        busyDeferred = false;
                        consumer.recordLockUpdate((int) now);
                        if (isExpired(renewedTime)) {
                            notifyLost = markLostLocked();
                            failed = true;
                        }
                    }
                    else {
                        notifyLost = markLostLocked();
                        failed = true;
                        failureCause = refreshFailure;
                    }
                }
                catch (SQLException exception) {
                    refreshFailure = exception;
                    failureCause = exception;
                    failed = true;
                    if (isExpired(epochSeconds.getAsLong())) {
                        busyDeferred = false;
                        notifyLost = markLostLocked();
                    }
                }
            }
        }

        notifyLockLost(notifyLost);
        if (failed) {
            throw ownershipLostException(failureCause);
        }
    }

    public <T> T runSqliteSchemaChange(Connection schemaConnection, SchemaChangeWork<T> work) throws SQLException {
        Objects.requireNonNull(work, "work");
        validateSqliteSchemaConnection(schemaConnection);

        boolean notifyLost = false;
        try {
            synchronized (this) {
                long now = epochSeconds.getAsLong();
                if (closed || !owned || isExpired(now)) {
                    notifyLost = markLostLocked();
                    throw ownershipLostException(refreshFailure);
                }

                long expectedTime = ownedTime;
                int expectedStatus = ownedStatus;
                boolean restoreAutoCommit = false;
                Throwable primaryFailure = null;
                try {
                    schemaConnection.setAutoCommit(false);
                    restoreAutoCommit = true;

                    if (!canBeginSchemaChangeLocked(schemaConnection, expectedStatus, expectedTime)) {
                        notifyLost = markLostLocked();
                        throw ownershipLostException(refreshFailure);
                    }

                    T result = work.execute(schemaConnection);

                    long renewedTime = epochSeconds.getAsLong();
                    if (executeOwnedUpdate(schemaConnection, expectedStatus, renewedTime, expectedStatus, expectedTime) != 1) {
                        notifyLost = markLostLocked();
                        throw ownershipLostException(null);
                    }

                    schemaConnection.commit();
                    ownedTime = renewedTime;
                    refreshFailure = null;
                    consumer.recordLockUpdate((int) renewedTime);
                    return result;
                }
                catch (Throwable failure) {
                    primaryFailure = failure;
                    throw rollbackSchemaChange(schemaConnection, failure);
                }
                finally {
                    restoreSchemaAutoCommit(schemaConnection, restoreAutoCommit, primaryFailure);
                }
            }
        }
        finally {
            notifyLockLost(notifyLost);
        }
    }

    private static void validateSqliteSchemaConnection(Connection schemaConnection) throws SQLException {
        if (schemaConnection == null) {
            throw new IllegalArgumentException("SQLite schema connection cannot be null");
        }
        if (schemaConnection.isReadOnly()) {
            throw new IllegalArgumentException("SQLite schema connection cannot be read-only");
        }
        if (!schemaConnection.getAutoCommit()) {
            throw new IllegalStateException("SQLite schema changes must own their transaction");
        }
    }

    private boolean canBeginSchemaChangeLocked(Connection schemaConnection, int expectedStatus, long expectedTime)
            throws SQLException {
        return !isExpired(epochSeconds.getAsLong())
                && executeOwnedUpdate(schemaConnection, expectedStatus, expectedTime, expectedStatus, expectedTime) == 1
                && !isExpired(epochSeconds.getAsLong());
    }

    private static SQLException rethrowSchemaFailure(Throwable failure, String fallbackMessage) throws SQLException {
        if (failure instanceof SQLException) {
            throw (SQLException) failure;
        }
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        return new SQLException(fallbackMessage, failure);
    }

    private static SQLException rollbackSchemaChange(Connection schemaConnection, Throwable failure) throws SQLException {
        try {
            schemaConnection.rollback();
        }
        catch (Throwable rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
        throw rethrowSchemaFailure(failure, "SQLite schema change failed");
    }

    private static void restoreSchemaAutoCommit(Connection schemaConnection, boolean restoreAutoCommit, Throwable primaryFailure)
            throws SQLException {
        if (!restoreAutoCommit) {
            return;
        }
        try {
            schemaConnection.setAutoCommit(true);
        }
        catch (Throwable restoreFailure) {
            if (primaryFailure != null) {
                primaryFailure.addSuppressed(restoreFailure);
                return;
            }
            throw rethrowSchemaFailure(restoreFailure, "Unable to restore auto-commit after SQLite schema change");
        }
    }

    private int executeRevalidateUpdateWithRetry(long now) throws SQLException {
        if (connection == null) {
            openLeaseConnection();
        }
        try {
            return executeOwnedUpdate(connection, ownedStatus, now, ownedStatus, ownedTime);
        }
        catch (SQLException exception) {
            if (!isConnectionError(exception)) {
                throw exception;
            }
            Connection broken = connection;
            connection = null;
            closeQuietly(broken, exception);
            if (factory == null) {
                throw exception;
            }
            try {
                openLeaseConnection();
                return executeOwnedUpdate(connection, ownedStatus, now, ownedStatus, ownedTime);
            }
            catch (SQLException retryException) {
                retryException.addSuppressed(exception);
                if (isConnectionError(retryException)) {
                    Connection retryBroken = connection;
                    connection = null;
                    closeQuietly(retryBroken, retryException);
                }
                throw retryException;
            }
        }
    }

    private void openLeaseConnection() throws SQLException {
        if (factory == null) {
            throw new SQLException("Unable to reopen the HyperProtect database lock connection");
        }
        connection = factory.open();
        if (connection == null) {
            throw new SQLException("Unable to reopen the HyperProtect database lock connection");
        }
    }

    private void endInProcessWork(Connection idleConnection) {
        boolean notifyLost = false;
        boolean needsPooledRenew = false;
        long pooledNow = 0L;
        int pooledStatus = 0;
        long pooledExpectedTime = 0L;

        synchronized (this) {
            activeInProcessWork = Math.max(0, activeInProcessWork - 1);
            if (!canRenewIdleLeaseLocked()) {
                return;
            }
            long now = epochSeconds.getAsLong();
            if (!busyDeferred && !isExpired(now)) {
                return;
            }
            if (isUsableIdleConnection(idleConnection)) {
                notifyLost = renewOnIdleConnectionLocked(idleConnection, now);
            }
            else if (!pooledConnection) {
                notifyLost = renewDedicatedAfterWorkLocked(now);
            }
            else if (!isConnectionBusyLocked()) {
                needsPooledRenew = true;
                pooledNow = now;
                pooledStatus = ownedStatus;
                pooledExpectedTime = ownedTime;
            }
            else {
                busyDeferred = true;
            }
        }

        if (needsPooledRenew) {
            PooledUpdateOutcome outcome = executePooledUpdateOutsideMonitor(pooledNow, pooledStatus, pooledExpectedTime, false);
            notifyLost = outcome.notifyLost;
        }
        notifyLockLost(notifyLost);
    }

    private boolean canRenewIdleLeaseLocked() {
        return activeInProcessWork == 0 && !closed && owned;
    }

    private void recordRenewedLeaseLocked(long now) {
        ownedTime = now;
        refreshFailure = null;
        busyDeferred = false;
        consumer.recordLockUpdate((int) now);
    }

    private boolean renewOnIdleConnectionLocked(Connection idleConnection, long now) {
        try {
            int updated = executeOwnedUpdate(idleConnection, ownedStatus, now, ownedStatus, ownedTime);
            if (updated == 1) {
                recordRenewedLeaseLocked(now);
                return false;
            }
            return markLostLocked();
        }
        catch (SQLException exception) {
            refreshFailure = exception;
            if (pooledConnection && isConnectionBusyLocked()) {
                busyDeferred = true;
            }
            else if (isExpired(epochSeconds.getAsLong()) && !isConnectionBusyLocked()) {
                busyDeferred = false;
                return markLostLocked();
            }
            return false;
        }
    }

    private boolean renewDedicatedAfterWorkLocked(long now) {
        try {
            int updated = executeRevalidateUpdateWithRetry(now);
            if (updated == 1) {
                recordRenewedLeaseLocked(now);
                return false;
            }
            return markLostLocked();
        }
        catch (SQLException exception) {
            refreshFailure = exception;
            if (isExpired(epochSeconds.getAsLong())) {
                busyDeferred = false;
                return markLostLocked();
            }
            return false;
        }
    }

    private void revalidatePooled() {
        long now;
        int expectedStatus = 0;
        long expectedTime = 0L;
        boolean notifyLost = false;
        SQLException failureCause = null;
        boolean failedPreCheck = false;

        synchronized (this) {
            now = epochSeconds.getAsLong();
            if (closed || !owned) {
                notifyLost = markLostLocked();
                failureCause = refreshFailure;
                failedPreCheck = true;
            }
            else {
                expectedStatus = ownedStatus;
                expectedTime = ownedTime;
            }
        }
        if (failedPreCheck) {
            notifyLockLost(notifyLost);
            throw ownershipLostException(failureCause);
        }

        PooledUpdateOutcome outcome = executePooledUpdateOutsideMonitor(now, expectedStatus, expectedTime, true);
        notifyLockLost(outcome.notifyLost);
        if (outcome.failed) {
            throw ownershipLostException(outcome.failureCause);
        }
    }

    private PooledUpdateOutcome executePooledUpdateOutsideMonitor(long now, int expectedStatus, long expectedTime, boolean failOnException) {
        synchronized (pooledUpdateLock) {
            synchronized (this) {
                if (closed || !owned) {
                    return new PooledUpdateOutcome(false, failOnException, refreshFailure);
                }
                long currentNow = epochSeconds.getAsLong();
                if (ownedTime != expectedTime) {
                    if (!busyDeferred && !isExpired(currentNow)) {
                        return new PooledUpdateOutcome(false, false, null);
                    }
                    expectedTime = ownedTime;
                    expectedStatus = ownedStatus;
                }
                now = Math.max(now, currentNow);
            }

            int updated = 0;
            SQLException failure = null;
            Connection temp = null;
            try {
                try {
                    temp = factory != null ? factory.open() : null;
                    if (temp == null) {
                        throw new SQLException("Unable to open pooled database lock connection");
                    }
                    now = Math.max(now, epochSeconds.getAsLong());
                    updated = executeOwnedUpdate(temp, expectedStatus, now, expectedStatus, expectedTime);
                }
                catch (SQLException exception) {
                    failure = exception;
                }

                synchronized (this) {
                    return completePooledUpdateLocked(now, expectedTime, updated, failure, failOnException);
                }
            }
            finally {
                closeQuietly(temp, null);
            }
        }
    }

    private PooledUpdateOutcome completePooledUpdateLocked(
            long now, long expectedTime, int updated, SQLException failure, boolean failOnException) {
        if (!owned) {
            return new PooledUpdateOutcome(false, failOnException, refreshFailure);
        }
        if (ownedTime != expectedTime) {
            return new PooledUpdateOutcome(false, false, null);
        }
        if (updated == 1) {
            return completeSuccessfulPooledUpdateLocked(now, failOnException);
        }
        if (closed) {
            return new PooledUpdateOutcome(false, failOnException, refreshFailure);
        }
        if (activeInProcessWork > 0) {
            return new PooledUpdateOutcome(false, false, null);
        }
        if (failure != null) {
            return completeFailedPooledUpdateLocked(failure, failOnException);
        }
        return new PooledUpdateOutcome(markLostLocked(), true, refreshFailure);
    }

    private PooledUpdateOutcome completeSuccessfulPooledUpdateLocked(long now, boolean failOnException) {
        recordRenewedLeaseLocked(now);
        if (closed || activeInProcessWork > 0) {
            return new PooledUpdateOutcome(false, false, null);
        }
        if (failOnException && isExpired(epochSeconds.getAsLong())) {
            return new PooledUpdateOutcome(markLostLocked(), true, null);
        }
        return new PooledUpdateOutcome(false, false, null);
    }

    private PooledUpdateOutcome completeFailedPooledUpdateLocked(SQLException failure, boolean failOnException) {
        refreshFailure = failure;
        boolean busyNow = isConnectionBusyLocked();
        boolean expiredNow = isExpired(epochSeconds.getAsLong());
        if (expiredNow && !busyNow) {
            busyDeferred = false;
            return new PooledUpdateOutcome(markLostLocked(), failOnException, failure);
        }
        if (busyNow) {
            busyDeferred = true;
        }
        return new PooledUpdateOutcome(false, failOnException, failure);
    }

    private static final class PooledUpdateOutcome {
        private final boolean notifyLost;
        private final boolean failed;
        private final SQLException failureCause;

        private PooledUpdateOutcome(boolean notifyLost, boolean failed, SQLException failureCause) {
            this.notifyLost = notifyLost;
            this.failed = failed;
            this.failureCause = failureCause;
        }
    }

    private boolean isConnectionBusyLocked() {
        return connectionBusyCheck != null && connectionBusyCheck.getAsBoolean();
    }

    private static boolean isUsableIdleConnection(Connection idleConnection) {
        if (idleConnection == null) {
            return false;
        }
        try {
            return !idleConnection.isClosed() && idleConnection.getAutoCommit();
        }
        catch (SQLException ignored) {
            return false;
        }
    }

    private boolean isExpired(long now) {
        return (now - ownedTime) > EXPIRY_SECONDS;
    }

    private boolean markLostLocked() {
        if (closed) {
            return false;
        }
        owned = false;
        heartbeat.shutdown();
        if (!lockLostNotified) {
            lockLostNotified = true;
            return true;
        }
        return false;
    }

    private void notifyLockLost(boolean notifyLost) {
        if (notifyLost && onLockLost != null) {
            onLockLost.run();
            Logger.getLogger("HyperProtect").log(Level.SEVERE, Phrase.build(Phrase.DATABASE_LOCK_LOST), refreshFailure);
        }
    }

    private static DatabaseLockOwnershipException ownershipLostException(SQLException cause) {
        return cause != null
                ? new DatabaseLockOwnershipException(cause)
                : new DatabaseLockOwnershipException("The HyperProtect database lock lease is no longer owned");
    }

    void heartbeat() {
        if (pooledConnection) {
            heartbeatPooled();
        }
        else {
            heartbeatDedicated();
        }
    }

    private void heartbeatPooled() {
        long now;
        int expectedStatus;
        long expectedTime;
        synchronized (this) {
            if (closed || !owned || activeInProcessWork > 0) {
                return;
            }
            if (isConnectionBusyLocked()) {
                busyDeferred = true;
                return;
            }
            now = epochSeconds.getAsLong();
            expectedStatus = ownedStatus;
            expectedTime = ownedTime;
        }
        PooledUpdateOutcome outcome = executePooledUpdateOutsideMonitor(now, expectedStatus, expectedTime, false);
        notifyLockLost(outcome.notifyLost);
    }

    private void heartbeatDedicated() {
        boolean notifyLost = false;
        synchronized (this) {
            if (closed || !owned || activeInProcessWork > 0) {
                return;
            }
            boolean sqliteBusyActive = sqliteBusyDeferral != null && sqliteBusyDeferral.getAsBoolean();
            if (busyDeferred && sqliteBusyActive) {
                return;
            }
            long now = epochSeconds.getAsLong();
            try {
                if (connection == null) {
                    connection = factory.open();
                    if (connection == null) {
                        throw new SQLException("Unable to reopen the HyperProtect database lock connection");
                    }
                }
                int updated = executeOwnedUpdate(connection, ownedStatus, now, ownedStatus, ownedTime);
                if (updated == 1) {
                    recordRenewedLeaseLocked(now);
                }
                else {
                    notifyLost = markLostLocked();
                }
            }
            catch (SQLException exception) {
                notifyLost = handleDedicatedHeartbeatFailureLocked(exception);
            }
        }
        notifyLockLost(notifyLost);
    }

    private boolean handleDedicatedHeartbeatFailureLocked(SQLException exception) {
        refreshFailure = exception;
        if (isConnectionError(exception)) {
            Connection broken = connection;
            connection = null;
            closeQuietly(broken, exception);
        }
        if (isExpired(epochSeconds.getAsLong())) {
            busyDeferred = false;
            return markLostLocked();
        }
        return false;
    }

    public void close(boolean releaseOwnership) throws SQLException {
        Connection connectionToClose;
        boolean shouldRelease;
        long expectedTime;
        int expectedStatus;
        synchronized (this) {
            if (closed) {
                return;
            }
            shouldRelease = releaseOwnership && ownedStatus == ACTIVE && (pooledConnection ? owned : isOwned());
            expectedTime = ownedTime;
            expectedStatus = ownedStatus;
            closed = true;
            lockLostNotified = true;
            if (!pooledConnection || !shouldRelease) {
                owned = false;
            }
            heartbeat.shutdown();
            connectionToClose = connection;
            connection = null;
        }

        if (pooledConnection) {
            closePooledOwnership(connectionToClose, shouldRelease);
            return;
        }
        closeDedicatedOwnership(connectionToClose, shouldRelease, expectedStatus, expectedTime);
    }

    private void closePooledOwnership(Connection connectionToClose, boolean shouldRelease) throws SQLException {
        closeQuietly(connectionToClose, null);
        if (!shouldRelease) {
            return;
        }
        int expectedStatus;
        long expectedTime;
        synchronized (pooledUpdateLock) {
            synchronized (this) {
                expectedStatus = ownedStatus;
                expectedTime = ownedTime;
                owned = false;
            }
            Connection closeable = factory != null ? factory.open() : null;
            if (closeable != null) {
                try (Connection target = closeable) {
                    executeOwnedUpdate(target, INACTIVE, epochSeconds.getAsLong(), expectedStatus, expectedTime);
                }
            }
        }
    }

    private void closeDedicatedOwnership(Connection connectionToClose, boolean shouldRelease, int expectedStatus, long expectedTime)
            throws SQLException {
        Connection target = connectionToClose != null ? connectionToClose : (shouldRelease ? factory.open() : null);
        if (target != null) {
            try (Connection closeable = target) {
                if (shouldRelease) {
                    executeOwnedUpdate(closeable, INACTIVE, epochSeconds.getAsLong(), expectedStatus, expectedTime);
                }
            }
        }
    }

    @Override
    public void close() throws SQLException {
        close(true);
    }

    private int executeOwnedUpdate(Connection target, int nextStatus, long nextTime, int expectedStatus, long expectedTime)
            throws SQLException {
        try (PreparedStatement statement = target.prepareStatement(updateSql + " AND status=? AND time=?")) {
            statement.setInt(1, nextStatus);
            statement.setLong(2, nextTime);
            statement.setInt(3, expectedStatus);
            statement.setLong(4, expectedTime);
            return statement.executeUpdate();
        }
    }

    private static Integer readStatus(Connection connection, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT status FROM " + table + " WHERE rowid=1");
                ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                return null;
            }
            int value = resultSet.getInt(1);
            return resultSet.wasNull() ? null : Integer.valueOf(value);
        }
    }

    private static boolean isConnectionError(SQLException root) {
        return Throwables.anyMatch(root, current -> {
            if (!(current instanceof SQLException)) {
                return false;
            }
            String state = ((SQLException) current).getSQLState();
            return state != null && state.startsWith("08");
        });
    }

    private static void closeQuietly(Connection connection, Throwable primaryFailure) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        }
        catch (SQLException closeFailure) {
            if (primaryFailure != null) {
                primaryFailure.addSuppressed(closeFailure);
            }
        }
    }
}
