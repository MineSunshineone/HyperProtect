package net.coreprotect.services;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer.OperationStartResult;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ConsumerState;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseResources;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.language.Phrase;
import net.coreprotect.thread.RuntimeCaches;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnSession;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.farm.RuntimeFarmControl;
import top.minesunshineone.hyperprotect.runtime.LeasedConnection;

/**
 * Instance-scoped runtime coordinating lifecycle, read leases, operation claims,
 * database reopen fencing, reload orchestration, and bounded shutdown cleanup.
 */
public final class CoreProtectRuntime {

    public static final long DEFAULT_SHUTDOWN_WAIT_MILLIS = 30_000L;
    public static final long DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS = 60_000L;
    private static final long DEFAULT_PURGE_READ_DRAIN_TIMEOUT_MILLIS = 5_000L;

    private static final Logger FALLBACK_LOGGER = Logger.getLogger(CoreProtectRuntime.class.getName());
    private static final CoreProtectRuntime FALLBACK_RUNTIME = new CoreProtectRuntime(null, FALLBACK_LOGGER, true, true);
    private static final Object LEGACY_ROLLBACK_TOKEN = new Object();
    private static volatile CoreProtectRuntime activeRuntime;

    private final CoreProtect plugin;
    private final Logger logger;
    private final boolean syncLegacyGlobals;
    private final boolean fallbackRuntime;
    private final DatabaseResources databaseResources;
    private final ConsumerState consumerState;
    private final EntitySpawnSession entitySession = new EntitySpawnSession();
    private volatile RuntimeCaches caches;
    private volatile RuntimeFarmControl farmControl = new RuntimeFarmControl();

    private final Object operationMonitor = new Object();
    private final RuntimeReload reloads;

    private final OperationGate operationGate = new OperationGate();
    private volatile RuntimeCommandState commandState = new RuntimeCommandState();
    private final CommandBusyState commandBusyState = new CommandBusyState();
    private final RuntimeFlags runtimeFlags = new RuntimeFlags();
    private final ShutdownCleanupState shutdownCleanupState = new ShutdownCleanupState();

    private boolean enabled;
    private boolean everActivated;
    private volatile boolean shuttingDown = true;
    private boolean persistenceHalted;
    private volatile boolean databaseReopenRequired;
    private volatile long databaseFenceGeneration;
    private RetainedDatabaseLockTarget retainedDatabaseLockTarget;
    private boolean databaseReloadPaused;
    private volatile boolean databaseReloadRunning;
    private boolean databaseReloadBlockedForShutdown;
    private boolean operationPaused;
    private boolean maintenancePaused;
    private boolean manualPause;
    private boolean legacyShutdownExecuted;
    private OperationClaim activeMaintenanceOperation;
    private CompletableFuture<Void> shutdownSignal = new CompletableFuture<>();
    private Thread deferredCleanupThread;

    private volatile Object databaseHandle;
    private volatile ConfigHandler.ReloadSnapshot lastSnapshot;
    private volatile Runnable shutdownCleanupAction;

    public CoreProtectRuntime() {
        this(null, FALLBACK_LOGGER, false, false);
    }

    public CoreProtectRuntime(CoreProtect plugin) {
        this(plugin, plugin != null ? safeLogger(plugin) : FALLBACK_LOGGER, false, false);
    }

    public static CoreProtectRuntime forPlugin(CoreProtect plugin) {
        return new CoreProtectRuntime(plugin, plugin != null ? safeLogger(plugin) : FALLBACK_LOGGER, true, false);
    }

    CoreProtectRuntime(Logger logger) {
        this(null, logger != null ? logger : FALLBACK_LOGGER, false, false);
    }

    private CoreProtectRuntime(CoreProtect plugin, Logger logger, boolean syncLegacyGlobals, boolean fallbackRuntime) {
        this.plugin = plugin;
        this.logger = logger != null ? logger : FALLBACK_LOGGER;
        this.syncLegacyGlobals = syncLegacyGlobals;
        this.fallbackRuntime = fallbackRuntime;
        this.databaseResources = new DatabaseResources(syncLegacyGlobals, fallbackRuntime);
        this.consumerState = new ConsumerState(this);
        this.reloads = new RuntimeReload(this, this.logger, syncLegacyGlobals);
        if (fallbackRuntime) {
            this.enabled = true;
            this.shuttingDown = false;
            this.operationGate.openAdmission();
        }
    }

    private static Logger safeLogger(CoreProtect plugin) {
        try {
            Logger pluginLogger = plugin.getLogger();
            return pluginLogger != null ? pluginLogger : FALLBACK_LOGGER;
        }
        catch (RuntimeException e) {
            return FALLBACK_LOGGER;
        }
    }

    /** A draining writer must close its original resources even after another plugin instance is bound. */
    private final class PersistenceWorker extends Thread {
        PersistenceWorker(Runnable work, String name) { super(work, name); }
        CoreProtectRuntime owner() { return CoreProtectRuntime.this; }
    }

    public Thread newPersistenceWorker(Runnable work, String name) {
        return new PersistenceWorker(work, name);
    }

    public static CoreProtectRuntime active() {
        if (Thread.currentThread() instanceof PersistenceWorker worker) return worker.owner();
        return installed();
    }

    public static CoreProtectRuntime installed() {
        CoreProtect instance = CoreProtect.getInstance();
        if (instance != null) {
            CoreProtectRuntime pluginRuntime = instance.getRuntime();
            if (pluginRuntime != null) {
                return pluginRuntime;
            }
        }
        CoreProtectRuntime bound = activeRuntime;
        return bound != null ? bound : FALLBACK_RUNTIME;
    }

    private boolean ownsLegacyGlobals() {
        return syncLegacyGlobals && installed() == this;
    }

    public static CoreProtectRuntime fallback() {
        return FALLBACK_RUNTIME;
    }

    public static boolean hasBoundActiveRuntime() {
        if (activeRuntime != null) {
            return true;
        }
        CoreProtect instance = CoreProtect.getInstance();
        return instance != null && instance.getRuntime() != null;
    }

    public static void bindActive(CoreProtectRuntime runtime) {
        activeRuntime = runtime;
    }

    public static void unbindActive(CoreProtectRuntime runtime) {
        if (runtime == null || activeRuntime == runtime) {
            activeRuntime = null;
        }
    }

    public static void resetFallbackForTests() {
        FALLBACK_RUNTIME.resetForTests();
    }

    public static boolean isReadGated() {
        return hasBoundActiveRuntime();
    }

    public static DatabaseReadLease tryAcquireActiveReadLease() {
        if (!hasBoundActiveRuntime()) {
            return null;
        }
        return active().tryAcquireDatabaseRead();
    }

    public static boolean canAcquireActiveUnscopedRead() {
        return !isReadGated() || active().canAcquireUnscopedRead();
    }

    public boolean canAcquireUnscopedRead() {
        synchronized (operationMonitor) {
            return !shuttingDown && !operationGate.isAdmissionClosed()
                    && !databaseReopenRequired && !operationGate.consumerCleanupPending
                    && !operationGate.maintenanceClaimed && !operationGate.isMaintenanceDrainingLocked();
        }
    }

    public boolean canAllocateInMemoryIdentifier() {
        synchronized (operationMonitor) {
            if ((shuttingDown || operationGate.isAdmissionClosed() || operationGate.consumerCleanupPending)
                    && !runtimeFlags.isShutdownDrainRunning()
                    && !ConfigHandler.shutdownDrainRunning) {
                return false;
            }
            if (operationGate.maintenanceClaimed
                    && (operationGate.activeMaintenanceKind == MaintenanceKind.RELOAD
                            || operationGate.activeMaintenanceKind == MaintenanceKind.MIGRATION
                            || operationGate.activeMaintenanceKind == MaintenanceKind.CONVERTER)) {
                return false;
            }
            return true;
        }
    }

    public static Connection wrapReadConnection(Connection connection, DatabaseReadLease lease) {
        if (connection == null) {
            if (lease != null) {
                lease.close();
            }
            return null;
        }
        if (lease == null) {
            return connection;
        }
        return new LeasedConnection(connection, lease);
    }

    public static Connection acquirePostOpenReadConnection(Connection connection) throws SQLException {
        if (connection == null || connection instanceof LeasedConnection) {
            return connection;
        }
        if (!isReadGated()) {
            return connection;
        }
        DatabaseReadLease lease = tryAcquireActiveReadLease();
        if (lease == null) {
            connection.close();
            return null;
        }
        return new LeasedConnection(connection, lease);
    }

    public static boolean checkCommandReadiness(CommandSender sender, boolean requiresServer) {
        if (!hasBoundActiveRuntime()) {
            return true;
        }
        CoreProtect instance = CoreProtect.getInstance();
        CoreProtectRuntime runtime = instance != null ? instance.getRuntime() : null;
        if (runtime == null) {
            runtime = activeRuntime;
        }
        if (runtime == null) {
            return true;
        }
        if (!runtime.isReadyForCommand()) {
            if (sender != null) {
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.CORE_NOT_READY));
            }
            return false;
        }
        if (requiresServer && !runtime.isServerReady()) {
            if (sender != null) {
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.SERVER_NOT_READY));
            }
            return false;
        }
        return true;
    }

    public OperationGate operationGate() {
        return operationGate;
    }

    public void closeDatabaseResources() {
        databaseResources.close();
        commandState.storageStatus().invalidate();
    }

    public ConsumerState consumerState() {
        return consumerState;
    }

    public DatabaseResources databaseResources() {
        return databaseResources;
    }

    public EntitySpawnSession entitySession() {
        return entitySession;
    }

    public RuntimeFarmControl farmControl() {
        return farmControl;
    }

    public RuntimeCaches initializedCaches() {
        return caches;
    }

    public RuntimeCaches caches() {
        RuntimeCaches current = caches;
        if (current == null) {
            synchronized (this) {
                current = caches;
                if (current == null) caches = current = new RuntimeCaches();
            }
        }
        return current;
    }

    public RuntimeCommandState commandState() {
        return commandState;
    }

    public CommandBusyState commandBusyState() {
        return commandBusyState;
    }

    public RuntimeFlags runtimeFlags() {
        return runtimeFlags;
    }

    public void setReloadBackend(ReloadBackend reloadBackend) {
        reloads.setBackend(reloadBackend);
    }

    public void setShutdownCleanupAction(Runnable shutdownCleanupAction) {
        this.shutdownCleanupAction = shutdownCleanupAction;
    }

    public void setDatabaseHandle(Object databaseHandle) {
        this.databaseHandle = databaseHandle;
    }

    public Object databaseHandle() {
        return databaseHandle;
    }

    public boolean hasOpenDatabase() {
        if (databaseHandle != null) {
            return true;
        }
        if (!syncLegacyGlobals && plugin == null) {
            return false;
        }
        return Database.isActiveDatabaseOpen();
    }

    public boolean enable(BooleanSupplier initializer) {
        if (!beginEnable()) {
            return false;
        }
        boolean success = false;
        try {
            success = initializer != null && initializer.getAsBoolean();
            if (success) {
                markEnabled();
                return true;
            }
            markEnableFailed();
            return false;
        }
        catch (RuntimeException | Error failure) {
            markEnableFailed();
            throw failure;
        }
    }

    public boolean beginEnable() {
        synchronized (operationMonitor) {
            if (!shutdownCleanupState.prepareForEnable(shutdownCleanupBlockedLocked())) {
                return false;
            }
            shuttingDown = false;
            enabled = false;
            databaseReloadBlockedForShutdown = false;
            persistenceHalted = false;
            databaseReopenRequired = false;
            retainedDatabaseLockTarget = null;
            databaseReloadPaused = false;
            databaseReloadRunning = false;
            operationPaused = false;
            maintenancePaused = false;
            manualPause = false;
            legacyShutdownExecuted = false;
            commandBusyState.reset();
            runtimeFlags.setShutdownDrainRunning(false);
            runtimeFlags.setDatabaseReachable(true);
            operationGate.openAdmission();
            shutdownSignal.complete(null);
            shutdownSignal = new CompletableFuture<>();
            operationMonitor.notifyAll();
            return true;
        }
    }

    public void setInitialSnapshot(ConfigHandler.ReloadSnapshot snapshot) {
        synchronized (operationMonitor) {
            this.lastSnapshot = snapshot;
        }
    }

    public void markEnabled() {
        synchronized (operationMonitor) {
            enabled = true;
            everActivated = true;
            shuttingDown = false;
            operationGate.openAdmission();
            runtimeFlags.setServerRunning(true);
            if (ownsLegacyGlobals()) {
                ConfigHandler.serverRunning = true;
            }
            if (lastSnapshot == null) {
                lastSnapshot = ConfigHandler.captureReloadSnapshot();
            }
            operationMonitor.notifyAll();
        }
    }

    public void markEnableFailed() {
        synchronized (operationMonitor) {
            enabled = false;
            shuttingDown = true;
            operationGate.closeAdmission();
            commandState = new RuntimeCommandState();
            runtimeFlags.setServerRunning(false);
            runtimeFlags.setShutdownDrainRunning(false);
            closeDatabaseHandleQuietly();
            databaseHandle = null;
            retainedDatabaseLockTarget = null;
            if (ownsLegacyGlobals()) {
                ConfigHandler.serverRunning = false;
                ConfigHandler.shutdownDrainRunning = false;
            }
            shutdownSignal.complete(null);
            operationMonitor.notifyAll();
        }
    }

    public void resetForTests() {
        entitySession.reset();
        farmControl = new RuntimeFarmControl();
        caches = null;
        synchronized (operationMonitor) {
            commandState = new RuntimeCommandState();
            shutdownCleanupState.resetForTests();
            enabled = fallbackRuntime;
            everActivated = false;
            shuttingDown = !fallbackRuntime;
            persistenceHalted = false;
            databaseReopenRequired = false;
            databaseFenceGeneration = 0L;
            retainedDatabaseLockTarget = null;
            databaseReloadPaused = false;
            databaseReloadRunning = false;
            databaseReloadBlockedForShutdown = false;
            operationPaused = false;
            maintenancePaused = false;
            manualPause = false;
            legacyShutdownExecuted = false;
            activeMaintenanceOperation = null;
            databaseHandle = null;
            lastSnapshot = null;
            operationGate.reset(!fallbackRuntime);
            commandBusyState.reset();
            runtimeFlags.reset();
            shutdownSignal.complete(null);
            shutdownSignal = new CompletableFuture<>();
            operationMonitor.notifyAll();
        }
    }

    public boolean isEnabled() {
        synchronized (operationMonitor) {
            return enabled;
        }
    }

    public boolean isShuttingDown() {
        return shuttingDown;
    }

    public boolean isReady() {
        synchronized (operationMonitor) {
            return enabled && !shuttingDown && !operationGate.isAdmissionClosed();
        }
    }

    public boolean isReadyForCommand() {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed()) {
                return false;
            }
            return enabled;
        }
    }

    public boolean isServerReady() {
        if (Bukkit.getServer() == null) {
            return false;
        }
        if (plugin != null && isPluginDisabledOrMissingServer(plugin)) {
            return false;
        }
        return fallbackRuntime || enabled || runtimeFlags.isServerRunning() || !syncLegacyGlobals;
    }

    private static boolean isPluginDisabledOrMissingServer(CoreProtect plugin) {
        try {
            return !plugin.isEnabled();
        }
        catch (RuntimeException ignored) {
            // Ignore missing or unavailable Server instance in unit test environments
            return false;
        }
    }

    public boolean wasEverActivated() {
        synchronized (operationMonitor) {
            return everActivated || enabled || runtimeFlags.isServerRunning();
        }
    }

    public void closeAdmission() {
        synchronized (operationMonitor) {
            operationGate.closeAdmission();
            operationMonitor.notifyAll();
        }
    }

    public void openAdmission() {
        synchronized (operationMonitor) {
            operationGate.openAdmission();
            operationMonitor.notifyAll();
        }
    }

    public boolean isAdmissionClosed() {
        return operationGate.isAdmissionClosed();
    }

    public void beginShutdown() {
        OperationClaim activeClaim;
        synchronized (operationMonitor) {
            shuttingDown = true;
            databaseReloadBlockedForShutdown = true;
            operationGate.closeAdmission();
            shutdownCleanupState.startShutdown();
            activeClaim = activeMaintenanceOperation;
            shutdownSignal.complete(null);
            operationMonitor.notifyAll();
        }
        if (activeClaim != null) {
            activeClaim.requestCancellation();
        }
        if (ownsLegacyGlobals()) {
            ConfigHandler.clearRollbackSessions();
        }
    }

    public boolean disable() {
        return disable(DEFAULT_SHUTDOWN_WAIT_MILLIS, true);
    }

    public boolean disable(long maintenanceWaitMillis, boolean logDisableSuccess) {
        boolean wasActive;
        synchronized (operationMonitor) {
            wasActive = everActivated || enabled || runtimeFlags.isServerRunning()
                    || (syncLegacyGlobals && (ConfigHandler.serverRunning || ConfigHandler.converterRunning || Consumer.isRunning()));
            enabled = false;
        }
        beginShutdown();

        long timeout = Math.max(0L, maintenanceWaitMillis);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        boolean interrupted = false;
        boolean blocked;
        synchronized (operationMonitor) {
            while (shutdownCleanupBlockedLocked()) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                try {
                    operationMonitor.wait(waitMillis);
                }
                catch (InterruptedException e) {
                    interrupted = true;
                    break;
                }
            }
            blocked = shutdownCleanupBlockedLocked();
            shutdownCleanupState.deferForOperations(blocked);
        }

        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        if (blocked) {
            return false;
        }

        return completeShutdownResourceCleanup(wasActive && logDisableSuccess && !interrupted);
    }

    public void completeLegacyShutdownCleanup() {
        synchronized (operationMonitor) {
            legacyShutdownExecuted = true;
            if (shutdownCleanupState.isComplete()) {
                return;
            }
            boolean blocked = shutdownCleanupBlockedLocked();
            if (shutdownCleanupState.begin(blocked)) {
                shutdownCleanupState.finish();
            }
            operationMonitor.notifyAll();
        }
    }

    boolean completeShutdownResourceCleanup(boolean logDisableSuccess) {
        boolean skipLegacyShutdown;
        synchronized (operationMonitor) {
            if (!shutdownCleanupState.begin(shutdownCleanupBlockedLocked())) {
                return false;
            }
            skipLegacyShutdown = legacyShutdownExecuted;
        }
        boolean cleanupSucceeded = false;
        try {
            Runnable action = shutdownCleanupAction;
            if (action != null) {
                action.run();
            }
            else if (!skipLegacyShutdown && installed() != this) {
                closeDatabaseHandleQuietly();
                ShutdownService.closeRetired(this);
            }
            else if (plugin != null && syncLegacyGlobals && !skipLegacyShutdown) {
                ShutdownService.safeShutdown(plugin);
                if (ownsLegacyGlobals()) ErrorReporter.shutdownAndDrain(2_000L);
            }
            else {
                closeDatabaseHandleQuietly();
            }
            cleanupSucceeded = true;
            return true;
        }
        finally {
            synchronized (operationMonitor) {
                databaseHandle = null;
                retainedDatabaseLockTarget = null;
                runtimeFlags.setServerRunning(false);
                runtimeFlags.setShutdownDrainRunning(false);
                if (ownsLegacyGlobals()) {
                    ConfigHandler.serverRunning = false;
                    ConfigHandler.shutdownDrainRunning = false;
                }
                shutdownCleanupState.finish();
                operationMonitor.notifyAll();
            }
            if (logDisableSuccess && cleanupSucceeded && plugin != null && shutdownCleanupAction != null) {
                try {
                    Chat.console(Phrase.build(Phrase.DISABLE_SUCCESS, "HyperProtect v" + plugin.getDescription().getVersion()));
                }
                catch (RuntimeException ignored) {
                    // Ignore missing plugin metadata during shutdown logging
                }
            }
        }
    }

    private void closeDatabaseHandleQuietly() {
        Object handle = databaseHandle;
        if (handle instanceof AutoCloseable) {
            try {
                ((AutoCloseable) handle).close();
            }
            catch (Exception e) {
                logger.log(Level.WARNING, "Failed closing database handle during cleanup", e);
            }
        }
    }

    private boolean shutdownCleanupBlockedLocked() {
        return operationGate.hasActiveDatabaseOperation() || reloads.isExecuting();
    }

    private boolean shouldFinishDeferredShutdownLocked() {
        return shutdownCleanupState.isDeferred() && !shutdownCleanupBlockedLocked();
    }

    private void scheduleDeferredShutdownCleanup() {
        synchronized (operationMonitor) {
            if (deferredCleanupThread != null && deferredCleanupThread.isAlive()) {
                return;
            }
            Thread cleanupThread = newPersistenceWorker(() -> runDeferredCleanup(() -> completeShutdownResourceCleanup(false)),
                    "HyperProtect-Shutdown-Cleanup");
            // Never use daemon threads for shutdown cleanup (M1-12 / M1-15a / M1-15b).
            cleanupThread.setDaemon(false);
            deferredCleanupThread = cleanupThread;
            cleanupThread.start();
        }
    }

    public static void runDeferredCleanup(Runnable cleanup) {
        boolean interrupted = Thread.interrupted();
        try {
            cleanup.run();
        }
        finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public Thread deferredCleanupThread() {
        synchronized (operationMonitor) {
            return deferredCleanupThread;
        }
    }

    public ShutdownCleanupState.CleanupState cleanupState() {
        return shutdownCleanupState.currentState();
    }

    public CompletableFuture<Void> shutdownSignal() {
        synchronized (operationMonitor) {
            return shutdownSignal.copy();
        }
    }

    public DatabaseReadLease tryAcquireDatabaseRead() {
        return tryAcquireDatabaseRead(null);
    }

    private DatabaseReadLease tryAcquireDatabaseRead(OperationClaim operationClaim) {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed() || databaseReopenRequired || operationGate.consumerCleanupPending) {
                return null;
            }
            if (operationClaim == null) {
                if (operationGate.maintenanceClaimed || operationGate.isMaintenanceDrainingLocked()) {
                    return null;
                }
            }
            else if (!operationClaim.isActive()
                    || (operationClaim.kind == OperationKind.MAINTENANCE && activeMaintenanceOperation != operationClaim)
                    || (operationClaim.kind == OperationKind.ROLLBACK && !operationClaim.isActiveRollbackClaim())) {
                return null;
            }
            operationGate.activeDatabaseReads++;
            return new DatabaseReadLease(databaseHandle, lastSnapshot);
        }
    }

    public ClaimOutcome tryBeginRollbackOperation() {
        return tryBeginRollbackOperation(null, true);
    }

    public ClaimOutcome tryBeginRollbackOperation(String ownerKey, boolean requiresPersistence) {
        synchronized (operationMonitor) {
            OperationStartResult rejection = rollbackContentionLocked(requiresPersistence);
            if (rejection != null) {
                return new ClaimOutcome(null, rejection);
            }

            OperationClaim claim = new OperationClaim(OperationKind.ROLLBACK, null, ownerKey);
            operationGate.activeRollbackOperations++;
            if (ownerKey != null) {
                operationGate.activeRollbackOwners.add(ownerKey);
                operationGate.activeRollbackOwnerTokens.put(ownerKey, claim);
                if (syncLegacyGlobals) {
                    consumerState.markRollback(ownerKey);
                }
            }
            return new ClaimOutcome(claim, OperationStartResult.STARTED);
        }
    }

    private OperationStartResult rollbackContentionLocked(boolean requiresPersistence) {
        if (shuttingDown || operationGate.isAdmissionClosed() || operationGate.consumerCleanupPending) {
            return OperationStartResult.INTERRUPTED;
        }
        if (requiresPersistence && isEffectivePersistenceHaltedLocked()) {
            return OperationStartResult.PERSISTENCE_HALTED;
        }
        if (isRollbackBlockedByReloadLocked()) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (isRollbackBlockedByPurgeLocked()) {
            return OperationStartResult.PURGE_RUNNING;
        }
        if (operationGate.maintenanceClaimed || operationGate.isMaintenanceDrainingLocked()) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (hasActiveRollbackOrPublicationLocked()) {
            return OperationStartResult.ROLLBACK_RUNNING;
        }
        return null;
    }

    private boolean isRollbackBlockedByReloadLocked() {
        return databaseReopenRequired
                || isEffectiveDatabaseReloadPausedLocked()
                || isReloadOrRecoveryKind(operationGate.activeMaintenanceKind);
    }

    private boolean isRollbackBlockedByPurgeLocked() {
        MaintenanceKind activeKind = operationGate.activeMaintenanceKind;
        return isEffectivePurgeRunningLocked()
                || isBackgroundPurgeRunning()
                || activeKind == MaintenanceKind.PURGE
                || activeKind == MaintenanceKind.BACKGROUND_PURGE;
    }

    private static boolean isReloadOrRecoveryKind(MaintenanceKind kind) {
        return kind == MaintenanceKind.RELOAD || kind == MaintenanceKind.RECOVERY;
    }

    private boolean hasActiveRollbackOrPublicationLocked() {
        return operationGate.activeRollbackOperations > 0
                || operationGate.pendingRollbackPublications > 0
                || (syncLegacyGlobals && !consumerState.activeRollbacks().isEmpty());
    }

    public ClaimOutcome tryBeginMaintenanceOperation(MaintenanceKind kind, boolean allowActiveRollbacks) {
        return awaitBeginMaintenanceOperation(kind, 0L, allowActiveRollbacks);
    }

    public ClaimOutcome awaitBeginMaintenanceOperation(MaintenanceKind kind, long timeoutMillis, boolean allowActiveRollbacks) {
        Objects.requireNonNull(kind, "kind");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        boolean draining = false;
        synchronized (operationMonitor) {
            try {
                while (true) {
                    OperationStartResult rejection = maintenanceContentionLocked(kind, allowActiveRollbacks);
                    if (rejection != null) {
                        return new ClaimOutcome(null, rejection);
                    }
                    if (operationGate.activeDatabaseReads == 0) {
                        break;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return new ClaimOutcome(null, maintenanceContentionCode(kind));
                    }
                    if (!draining) {
                        operationGate.maintenanceDrainWaiters++;
                        draining = true;
                    }
                    long waitMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    try {
                        operationMonitor.wait(waitMillis);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return new ClaimOutcome(null, OperationStartResult.INTERRUPTED);
                    }
                }

                OperationClaim claim = activateMaintenanceClaimLocked(kind);
                return new ClaimOutcome(claim, OperationStartResult.STARTED);
            }
            finally {
                if (draining) {
                    if (operationGate.maintenanceDrainWaiters > 0) {
                        operationGate.maintenanceDrainWaiters--;
                    }
                    operationMonitor.notifyAll();
                }
            }
        }
    }

    private OperationClaim activateMaintenanceClaimLocked(MaintenanceKind kind) {
        OperationClaim claim = new OperationClaim(OperationKind.MAINTENANCE, kind, null);
        operationGate.maintenanceClaimed = true;
        operationGate.activeMaintenanceKind = kind;
        activeMaintenanceOperation = claim;
        setMaintenanceKindRunningLocked(kind, true);
        operationMonitor.notifyAll();
        return claim;
    }

    private void setMaintenanceKindRunningLocked(MaintenanceKind kind, boolean running) {
        if (isReloadOrRecoveryKind(kind)) {
            databaseReloadRunning = running;
            if (running || !databaseReopenRequired) {
                databaseReloadPaused = running;
            }
        }
        else if (kind == MaintenanceKind.PURGE) {
            setPurgeBusyLocked(running);
        }
        else if (kind == MaintenanceKind.MIGRATION) {
            setMigrationBusyLocked(running);
        }
        else if (kind == MaintenanceKind.CONVERTER) {
            setConverterBusyLocked(running);
        }
    }

    private void setPurgeBusyLocked(boolean running) {
        commandBusyState.setPurgeRunning(running);
        if (ownsLegacyGlobals()) {
            ConfigHandler.purgeRunning = running;
        }
    }

    private void setMigrationBusyLocked(boolean running) {
        commandBusyState.setMigrationRunning(running);
        if (ownsLegacyGlobals()) {
            ConfigHandler.migrationRunning = running;
        }
    }

    private void setConverterBusyLocked(boolean running) {
        commandBusyState.setConverterRunning(running);
        if (ownsLegacyGlobals()) {
            ConfigHandler.converterRunning = running;
        }
    }

    private boolean isShutdownOrUnavailableForMaintenanceLocked() {
        return shuttingDown
                || operationGate.isAdmissionClosed()
                || databaseReloadBlockedForShutdown
                || operationGate.consumerCleanupPending;
    }

    private OperationStartResult maintenanceContentionLocked(MaintenanceKind kind, boolean allowActiveRollbacks) {
        if (isShutdownOrUnavailableForMaintenanceLocked()) {
            return OperationStartResult.INTERRUPTED;
        }
        if (isEffectivePersistenceHaltedLocked()) {
            return OperationStartResult.PERSISTENCE_HALTED;
        }
        if (operationGate.maintenanceClaimed) {
            return maintenanceContentionCode(operationGate.activeMaintenanceKind);
        }
        if (isEffectiveDatabaseReloadRunningLocked()) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (isEffectivePurgeRunningLocked() || isBackgroundPurgeRunning()) {
            return OperationStartResult.PURGE_RUNNING;
        }
        if (!isReloadOrRecoveryKind(kind) && (databaseReopenRequired || isEffectiveDatabaseReloadPausedLocked())) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (!allowActiveRollbacks && hasActiveRollbackOrPublicationLocked()) {
            return OperationStartResult.ROLLBACK_RUNNING;
        }
        return null;
    }

    private static OperationStartResult maintenanceContentionCode(MaintenanceKind kind) {
        if (kind == MaintenanceKind.PURGE || kind == MaintenanceKind.BACKGROUND_PURGE) {
            return OperationStartResult.PURGE_RUNNING;
        }
        return OperationStartResult.RELOAD_RUNNING;
    }

    public void releaseRollbackOwner(String ownerKey) {
        boolean finishDeferred = false;
        synchronized (operationMonitor) {
            if (ownerKey != null) {
                operationGate.activeRollbackOwnerTokens.remove(ownerKey);
                boolean removed = operationGate.activeRollbackOwners.remove(ownerKey);
                if (removed && operationGate.activeRollbackOperations > 0) {
                    operationGate.activeRollbackOperations--;
                }
                if (syncLegacyGlobals) {
                    consumerState.clearRollback(ownerKey);
                }
                finishDeferred = shouldFinishDeferredShutdownLocked();
                operationMonitor.notifyAll();
            }
        }
        if (finishDeferred) {
            scheduleDeferredShutdownCleanup();
        }
    }

    public void registerRollbackPublications(int count) {
        if (count <= 0) {
            return;
        }
        synchronized (operationMonitor) {
            operationGate.pendingRollbackPublications += count;
        }
    }

    public void completeRollbackPublications(int count) {
        if (count <= 0) {
            return;
        }
        boolean finishDeferred;
        synchronized (operationMonitor) {
            if (operationGate.pendingRollbackPublications < count) {
                throw new IllegalStateException("Invalid rollback publication completion");
            }
            operationGate.pendingRollbackPublications -= count;
            finishDeferred = shouldFinishDeferredShutdownLocked();
            operationMonitor.notifyAll();
        }
        if (finishDeferred) {
            scheduleDeferredShutdownCleanup();
        }
    }

    public boolean trySetManualPause(boolean paused) {
        synchronized (operationMonitor) {
            if (isConsumerPauseBlockedByMaintenanceLocked()) {
                return false;
            }
            manualPause = paused;
            if (ownsLegacyGlobals()) {
                ConfigHandler.pauseConsumer = paused;
            }
            return true;
        }
    }

    public ConsumerPauseResult setConsumerPausedFromCommand(boolean paused) {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed() || !enabled) {
                return ConsumerPauseResult.UNAVAILABLE;
            }
            if (isConsumerPauseBlockedByMaintenanceLocked()) {
                return ConsumerPauseResult.BUSY;
            }
            boolean current = syncLegacyGlobals ? ConfigHandler.pauseConsumer : manualPause;
            if (current == paused) {
                return ConsumerPauseResult.UNCHANGED;
            }
            manualPause = paused;
            if (ownsLegacyGlobals()) {
                ConfigHandler.pauseConsumer = paused;
            }
            return ConsumerPauseResult.CHANGED;
        }
    }

    private boolean isConsumerPauseBlockedByMaintenanceLocked() {
        if (databaseReopenRequired || isEffectiveDatabaseReloadPausedLocked() || isEffectivePersistenceHaltedLocked()) {
            return true;
        }
        return isUpgradeTaskRunning() || isEffectivePurgeRunningLocked() || isBackgroundPurgeRunning();
    }

    boolean isUpgradeTaskRunning() {
        if (commandBusyState.isConverterRunning() || commandBusyState.isMigrationRunning()) {
            return true;
        }
        return syncLegacyGlobals && (ConfigHandler.converterRunning || ConfigHandler.migrationRunning);
    }

    public void haltPersistence() {
        synchronized (operationMonitor) {
            persistenceHalted = true;
            runtimeFlags.setDatabaseReachable(false);
            if (ownsLegacyGlobals()) {
                ConfigHandler.databaseReachable = false;
            }
            operationMonitor.notifyAll();
        }
    }

    public OperationStartResult beginLegacyReload(boolean allowActiveRollbacks) {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed() || databaseReloadBlockedForShutdown || operationGate.consumerCleanupPending) {
                return OperationStartResult.INTERRUPTED;
            }
            if (isEffectivePersistenceHaltedLocked()) {
                return OperationStartResult.PERSISTENCE_HALTED;
            }
            if (operationGate.maintenanceClaimed) {
                return maintenanceContentionCode(operationGate.activeMaintenanceKind);
            }
            if (!allowActiveRollbacks && (operationGate.activeRollbackOperations > 0 || operationGate.pendingRollbackPublications > 0)) {
                return OperationStartResult.ROLLBACK_RUNNING;
            }
            databaseReloadRunning = true;
            databaseReloadPaused = true;
            operationGate.maintenanceClaimed = true;
            operationGate.activeMaintenanceKind = allowActiveRollbacks ? MaintenanceKind.RECOVERY : MaintenanceKind.RELOAD;
            operationMonitor.notifyAll();
            return OperationStartResult.STARTED;
        }
    }

    public void endLegacyReload(boolean resumePersistence) {
        boolean finishDeferred;
        synchronized (operationMonitor) {
            databaseReloadRunning = false;
            if (resumePersistence && !isEffectivePersistenceHaltedLocked()) {
                databaseReloadPaused = false;
                databaseReopenRequired = false;
                retainedDatabaseLockTarget = null;
                runtimeFlags.setDatabaseReachable(true);
            }
            if (operationGate.activeMaintenanceKind == MaintenanceKind.RELOAD
                    || operationGate.activeMaintenanceKind == MaintenanceKind.RECOVERY) {
                operationGate.maintenanceClaimed = false;
                operationGate.activeMaintenanceKind = null;
            }
            finishDeferred = shouldFinishDeferredShutdownLocked();
            operationMonitor.notifyAll();
        }
        if (finishDeferred) {
            scheduleDeferredShutdownCleanup();
        }
    }

    public OperationStartResult beginLegacyPurge(boolean background) {
        return beginLegacyPurge(background, DEFAULT_PURGE_READ_DRAIN_TIMEOUT_MILLIS);
    }

    public OperationStartResult beginLegacyPurge(boolean background, long readDrainTimeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, readDrainTimeoutMillis));
        boolean draining = false;
        synchronized (operationMonitor) {
            try {
                while (true) {
                    OperationStartResult rejection = legacyPurgeContentionLocked();
                    if (rejection != null) {
                        return rejection;
                    }
                    if (operationGate.activeDatabaseReads == 0) {
                        break;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return OperationStartResult.RELOAD_RUNNING;
                    }
                    if (!draining) {
                        operationGate.maintenanceDrainWaiters++;
                        draining = true;
                    }
                    long waitMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    try {
                        operationMonitor.wait(waitMillis);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return OperationStartResult.INTERRUPTED;
                    }
                }
                if (!background) {
                    commandBusyState.setPurgeRunning(true);
                }
                operationGate.maintenanceClaimed = true;
                operationGate.activeMaintenanceKind = background ? MaintenanceKind.BACKGROUND_PURGE : MaintenanceKind.PURGE;
                operationMonitor.notifyAll();
                return OperationStartResult.STARTED;
            }
            finally {
                if (draining) {
                    if (operationGate.maintenanceDrainWaiters > 0) {
                        operationGate.maintenanceDrainWaiters--;
                    }
                    operationMonitor.notifyAll();
                }
            }
        }
    }

    public boolean isLegacyPurgeBlockedOnlyByReads() {
        synchronized (operationMonitor) {
            return legacyPurgeContentionLocked() == null && operationGate.activeDatabaseReads > 0;
        }
    }

    public OperationStartResult awaitPurgeReadDrain(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        boolean draining = false;
        synchronized (operationMonitor) {
            try {
                while (true) {
                    OperationStartResult rejection = legacyPurgeContentionLocked();
                    if (rejection != null) {
                        return rejection;
                    }
                    if (operationGate.activeDatabaseReads == 0) {
                        return OperationStartResult.STARTED;
                    }
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return OperationStartResult.RELOAD_RUNNING;
                    }
                    if (!draining) {
                        operationGate.maintenanceDrainWaiters++;
                        draining = true;
                    }
                    long waitMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    try {
                        operationMonitor.wait(waitMillis);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return OperationStartResult.INTERRUPTED;
                    }
                }
            }
            finally {
                if (draining) {
                    if (operationGate.maintenanceDrainWaiters > 0) {
                        operationGate.maintenanceDrainWaiters--;
                    }
                    operationMonitor.notifyAll();
                }
            }
        }
    }

    private OperationStartResult legacyPurgeContentionLocked() {
        if (isShutdownOrUnavailableForMaintenanceLocked()) {
            return OperationStartResult.INTERRUPTED;
        }
        if (isEffectivePersistenceHaltedLocked()) {
            return OperationStartResult.PERSISTENCE_HALTED;
        }
        if (databaseReopenRequired || isUpgradeTaskRunning()) {
            return OperationStartResult.RELOAD_RUNNING;
        }
        if (operationGate.maintenanceClaimed) {
            return maintenanceContentionCode(operationGate.activeMaintenanceKind);
        }
        if (operationGate.activeRollbackOperations > 0 || operationGate.pendingRollbackPublications > 0) {
            return OperationStartResult.ROLLBACK_RUNNING;
        }
        return null;
    }

    public void endLegacyPurge(boolean background) {
        boolean finishDeferred;
        synchronized (operationMonitor) {
            if (!background) {
                commandBusyState.setPurgeRunning(false);
            }
            if (operationGate.activeMaintenanceKind == (background ? MaintenanceKind.BACKGROUND_PURGE : MaintenanceKind.PURGE)) {
                operationGate.maintenanceClaimed = false;
                operationGate.activeMaintenanceKind = null;
            }
            finishDeferred = shouldFinishDeferredShutdownLocked();
            operationMonitor.notifyAll();
        }
        if (finishDeferred) {
            scheduleDeferredShutdownCleanup();
        }
    }

    public OperationStartResult beginLegacyRollback(String ownerKey, boolean requiresPersistence) {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed() || operationGate.consumerCleanupPending) {
                return OperationStartResult.INTERRUPTED;
            }
            if (requiresPersistence && isEffectivePersistenceHaltedLocked()) {
                return OperationStartResult.PERSISTENCE_HALTED;
            }
            if (databaseReopenRequired) {
                return OperationStartResult.RELOAD_RUNNING;
            }
            if (operationGate.maintenanceClaimed || operationGate.isMaintenanceDrainingLocked()) {
                return maintenanceContentionCode(operationGate.activeMaintenanceKind);
            }
            if (operationGate.activeRollbackOperations > 0 || operationGate.pendingRollbackPublications > 0) {
                return OperationStartResult.ROLLBACK_RUNNING;
            }
            operationGate.activeRollbackOperations++;
            if (ownerKey != null) {
                operationGate.activeRollbackOwners.add(ownerKey);
                operationGate.activeRollbackOwnerTokens.put(ownerKey, LEGACY_ROLLBACK_TOKEN);
            }
            operationMonitor.notifyAll();
            return OperationStartResult.STARTED;
        }
    }

    public ClaimOutcome claimLegacyRollback(String ownerKey, boolean requiresPersistence) {
        synchronized (operationMonitor) {
            if (shuttingDown || operationGate.isAdmissionClosed() || operationGate.consumerCleanupPending) {
                return new ClaimOutcome(null, OperationStartResult.INTERRUPTED);
            }
            if (requiresPersistence && isEffectivePersistenceHaltedLocked()) {
                return new ClaimOutcome(null, OperationStartResult.PERSISTENCE_HALTED);
            }
            if (databaseReopenRequired) {
                return new ClaimOutcome(null, OperationStartResult.RELOAD_RUNNING);
            }
            if (operationGate.maintenanceClaimed || operationGate.isMaintenanceDrainingLocked()) {
                return new ClaimOutcome(null, maintenanceContentionCode(operationGate.activeMaintenanceKind));
            }
            if (operationGate.activeRollbackOperations > 0 || operationGate.pendingRollbackPublications > 0) {
                return new ClaimOutcome(null, OperationStartResult.ROLLBACK_RUNNING);
            }
            OperationClaim claim = new OperationClaim(OperationKind.ROLLBACK, null, ownerKey);
            operationGate.activeRollbackOperations++;
            if (ownerKey != null) {
                operationGate.activeRollbackOwners.add(ownerKey);
                operationGate.activeRollbackOwnerTokens.put(ownerKey, claim);
            }
            operationMonitor.notifyAll();
            return new ClaimOutcome(claim, OperationStartResult.STARTED);
        }
    }

    public void endLegacyRollback(String ownerKey) {
        releaseRollbackOwner(ownerKey);
    }

    public void markReloadDatabaseCutover() {
        reloads.markCutover();
    }

    public static boolean isAutomaticRecoveryInitializationActive() {
        return active().reloads.recovering();
    }

    public static ConfigHandler.ReloadSnapshot automaticRecoverySnapshot() {
        return active().reloads.recoverySnapshot();
    }

    public boolean isLegacyShutdownSignalDone() {
        synchronized (operationMonitor) {
            return shutdownSignal.isDone();
        }
    }

    public void clearLegacyShutdownForInitialize() {
        synchronized (operationMonitor) {
            shuttingDown = false;
            persistenceHalted = false;
            databaseReloadBlockedForShutdown = false;
            databaseReloadPaused = false;
            databaseReloadRunning = false;
            databaseReopenRequired = false;
            retainedDatabaseLockTarget = null;
            operationGate.openAdmission();
            operationGate.maintenanceClaimed = false;
            operationGate.maintenanceDrainWaiters = 0;
            operationGate.activeMaintenanceKind = null;
            operationGate.activeRollbackOperations = 0;
            operationGate.activeRollbackOwners.clear();
            operationGate.activeRollbackOwnerTokens.clear();
            operationGate.pendingRollbackPublications = 0L;
            commandBusyState.setPurgeRunning(false);
            shutdownSignal.complete(null);
            shutdownSignal = new CompletableFuture<>();
            operationMonitor.notifyAll();
        }
    }

    public boolean hasActiveRuntimeContentionForReads() {
        synchronized (operationMonitor) {
            return shuttingDown || operationGate.isAdmissionClosed() || databaseReopenRequired;
        }
    }

    public boolean isLegacyReloadBlocked() {
        synchronized (operationMonitor) {
            return databaseReopenRequired || databaseReloadPaused;
        }
    }

    public boolean isPersistenceHalted() {
        synchronized (operationMonitor) {
            return isEffectivePersistenceHaltedLocked();
        }
    }

    public void requireDatabaseReopen() {
        requireDatabaseReopenWithRetainedActiveLock(null, null, null);
    }

    public void requireDatabaseReopenWithRetainedActiveLock(Path duckdbFile, String tablePrefix, Long lockTime) {
        synchronized (operationMonitor) {
            DatabaseType type = lastSnapshot != null && lastSnapshot.databaseType() != null
                    ? lastSnapshot.databaseType()
                    : ConfigHandler.databaseType;
            applyDatabaseReopenFenceLocked(RetainedDatabaseLockTarget.capture(type, duckdbFile, tablePrefix, lockTime));
        }
        clearRollbackSessionsIfSyncLegacy();
    }

    public void requireDatabaseReopenWithRetainedActiveLock(DatabaseType databaseType, Path duckdbFile, String tablePrefix, Long lockTime) {
        synchronized (operationMonitor) {
            applyDatabaseReopenFenceLocked(RetainedDatabaseLockTarget.capture(databaseType, duckdbFile, tablePrefix, lockTime));
        }
        clearRollbackSessionsIfSyncLegacy();
    }

    public void captureRetainedLockTarget(DatabaseType databaseType, Path duckdbFile, String tablePrefix, Long lockTime) {
        synchronized (operationMonitor) {
            RetainedDatabaseLockTarget captured = RetainedDatabaseLockTarget.capture(databaseType, duckdbFile, tablePrefix, lockTime);
            if (captured != null) {
                this.retainedDatabaseLockTarget = captured;
            }
        }
    }

    public void fenceDatabase(Throwable failure) {
        synchronized (operationMonitor) {
            applyDatabaseReopenFenceLocked(null);
        }
        clearRollbackSessionsIfSyncLegacy();
    }

    private void applyDatabaseReopenFenceLocked(RetainedDatabaseLockTarget retainedTarget) {
        databaseFenceGeneration++;
        databaseReopenRequired = true;
        databaseReloadPaused = true;
        runtimeFlags.setDatabaseReachable(false);
        if (retainedTarget != null) {
            retainedDatabaseLockTarget = retainedTarget;
        }
        if (ownsLegacyGlobals()) {
            ConfigHandler.databaseReachable = false;
        }
        operationMonitor.notifyAll();
    }

    private void clearRollbackSessionsIfSyncLegacy() {
        if (ownsLegacyGlobals()) {
            ConfigHandler.clearRollbackSessions();
        }
    }

    public boolean isDatabaseReopenRequired() {
        return databaseReopenRequired;
    }

    public long databaseFenceGeneration() {
        return databaseFenceGeneration;
    }

    public RetainedDatabaseLockTarget retainedDatabaseLockTarget() {
        synchronized (operationMonitor) {
            return retainedDatabaseLockTarget;
        }
    }

    public static boolean canReleaseDatabaseFence(boolean reopenRequired, long expectedGeneration, long currentGeneration) {
        return reopenRequired && expectedGeneration == currentGeneration;
    }

    public int activeDatabaseReads() {
        synchronized (operationMonitor) {
            return operationGate.activeDatabaseReads;
        }
    }

    public int activeRollbackOperations() {
        synchronized (operationMonitor) {
            return operationGate.activeRollbackOperations;
        }
    }

    public long pendingRollbackPublications() {
        synchronized (operationMonitor) {
            return operationGate.pendingRollbackPublications;
        }
    }

    public boolean isMaintenanceOperationActive() {
        synchronized (operationMonitor) {
            return operationGate.maintenanceClaimed;
        }
    }

    public boolean hasActiveDatabaseOperation() {
        synchronized (operationMonitor) {
            return operationGate.hasActiveDatabaseOperation();
        }
    }

    public boolean hasPendingPersistenceWork() {
        return Consumer.hasPendingConsumerData();
    }

    public boolean isDatabaseReloadRunning() {
        return reloads.inProgress() || databaseReloadRunning;
    }

    public CompletableFuture<ReloadOutcome> reloadAsync() {
        return reloads.reloadAsync();
    }

    public CompletableFuture<RecoveryReloadResult> reloadAfterDatabaseFailureAsync() {
        return reloads.recoverAsync();
    }

    public ReloadOutcome reloadSync(boolean automaticRecovery, boolean allowAlreadyPaused) {
        return reloads.reloadSync(automaticRecovery);
    }

    public boolean performLegacyReload(CommandSender sender) throws InterruptedException {
        return performLegacyReload(sender, null);
    }

    public boolean performLegacyReload(CommandSender sender, Runnable beforeCompletionOutput) throws InterruptedException {
        return reloads.performCommand(sender, beforeCompletionOutput);
    }

    RuntimeReload.Target reloadTarget() {
        synchronized (operationMonitor) {
            if (shuttingDown || !enabled) return null;
            ConfigHandler.ReloadSnapshot previous = lastSnapshot != null ? lastSnapshot : captureCurrentSnapshotSafe();
            return new RuntimeReload.Target(previous, databaseReopenRequired, databaseFenceGeneration);
        }
    }

    CancellationException checkRecoveryCancellation() {
        synchronized (operationMonitor) {
            if (shuttingDown || !enabled || operationGate.isAdmissionClosed() || databaseReloadBlockedForShutdown) {
                return new CancellationException("Database recovery was cancelled during shutdown.");
            }
            if (isEffectivePersistenceHaltedLocked()) {
                return new CancellationException("Database persistence is halted.");
            }
            return null;
        }
    }

    boolean abortLegacyReloadIfShuttingDown(OperationClaim claim) {
        boolean aborted;
        synchronized (operationMonitor) {
            aborted = legacyReloadStoppedLocked(claim);
            if (aborted) {
                discardLegacyHandleLocked();
            }
        }
        if (aborted) {
            clearRollbackSessionsIfSyncLegacy();
            Database.closeConnection();
        }
        return aborted;
    }

    boolean shouldResumePersistenceOnPreInitFailure(boolean resumePersistenceAfterCancellation) {
        synchronized (operationMonitor) {
            if (isEffectivePersistenceHaltedLocked() || databaseReopenRequired) {
                return false;
            }
            return resumePersistenceAfterCancellation;
        }
    }

    boolean commitLegacyReloadSnapshot(OperationClaim claim, ConfigHandler.ReloadSnapshot snapshot) {
        synchronized (operationMonitor) {
            // A command can reopen a fenced database. A normal claimed reload cannot lift a newer fence.
            boolean aborted = legacyReloadStoppedLocked(claim) || (claim != null && databaseReopenRequired);
            if (!aborted) {
                lastSnapshot = snapshot;
                if (claim == null) {
                    databaseReopenRequired = false;
                    retainedDatabaseLockTarget = null;
                }
                else {
                    databaseReloadPaused = false;
                }
                runtimeFlags.setDatabaseReachable(true);
                if (ownsLegacyGlobals()) ConfigHandler.databaseReachable = true;
                return true;
            }
            discardLegacyHandleLocked();
        }
        clearRollbackSessionsIfSyncLegacy();
        Database.closeConnection();
        return false;
    }

    boolean canStartBackgroundNetwork() {
        synchronized (operationMonitor) {
            return !legacyReloadStoppedLocked(null);
        }
    }

    void onLegacyReloadReleased() {
        boolean scheduleDeferred;
        synchronized (operationMonitor) {
            scheduleDeferred = shouldFinishDeferredShutdownLocked();
            operationMonitor.notifyAll();
        }
        if (scheduleDeferred) {
            scheduleDeferredShutdownCleanup();
        }
    }

    private void discardLegacyHandleLocked() {
        databaseHandle = null;
        retainedDatabaseLockTarget = null;
        applyDatabaseReopenFenceLocked(null);
    }

    void fenceAndCloseLegacyDatabase() {
        synchronized (operationMonitor) {
            discardLegacyHandleLocked();
        }
        clearRollbackSessionsIfSyncLegacy();
        Database.closeConnection();
    }

    boolean fenceLegacyReloadOnCancellation(boolean initAttempted, OperationClaim claim) {
        boolean abortFence;
        synchronized (operationMonitor) {
            abortFence = initAttempted && (databaseReopenRequired || (reloads.cutoverStarted() && legacyReloadStoppedLocked(claim)));
            if (abortFence) {
                discardLegacyHandleLocked();
            }
        }
        if (abortFence) {
            clearRollbackSessionsIfSyncLegacy();
            Database.closeConnection();
        }
        return abortFence;
    }

    private boolean legacyReloadStoppedLocked(OperationClaim claim) {
        return shuttingDown || operationGate.isAdmissionClosed() || databaseReloadBlockedForShutdown
                || (claim != null && claim.isCancellationRequested());
    }

    // BackendReload performs slow I/O outside operationMonitor. These methods own the commit/fence checks.
    boolean commitBackendReloadHandle(
            OperationClaim claim,
            Object previousHandle,
            Object replacementHandle,
            boolean previousDatabaseClosed,
            ConfigHandler.ReloadSnapshot candidateSnapshot) {
        Object preCommitAbortHandle = null;
        boolean abortedPreCommit = false;
        synchronized (operationMonitor) {
            if (isBackendReloadAbortedLocked(claim)) {
                if (shouldCloseBackendReplacementOnAbort(previousHandle, replacementHandle, previousDatabaseClosed)) {
                    preCommitAbortHandle = replacementHandle;
                    this.databaseHandle = null;
                }
                this.retainedDatabaseLockTarget = null;
                applyDatabaseReopenFenceLocked(null);
                abortedPreCommit = true;
            }
            else {
                this.databaseHandle = replacementHandle;
                this.lastSnapshot = candidateSnapshot;
                this.runtimeFlags.setDatabaseReachable(true);
            }
        }
        if (abortedPreCommit) {
            clearRollbackSessionsIfSyncLegacy();
            closeHandleQuietly(preCommitAbortHandle);
            return false;
        }
        return true;
    }

    boolean verifyBackendReloadNotAbortedAfterApply(
            OperationClaim claim,
            Object previousHandle,
            Object replacementHandle,
            boolean previousDatabaseClosed) {
        Object postApplyAbortHandle = null;
        boolean abortedAfterApply = false;
        synchronized (operationMonitor) {
            if (isBackendReloadAbortedLocked(claim)) {
                if (shouldCloseBackendReplacementOnAbort(previousHandle, replacementHandle, previousDatabaseClosed)) {
                    postApplyAbortHandle = replacementHandle;
                }
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
                applyDatabaseReopenFenceLocked(null);
                abortedAfterApply = true;
            }
        }
        if (abortedAfterApply) {
            clearRollbackSessionsIfSyncLegacy();
            closeHandleQuietly(postApplyAbortHandle);
            return false;
        }
        return true;
    }

    private boolean isBackendReloadAbortedLocked(OperationClaim claim) {
        return shuttingDown || operationGate.isAdmissionClosed() || claim.isCancellationRequested();
    }

    private static boolean shouldCloseBackendReplacementOnAbort(
            Object previousHandle,
            Object replacementHandle,
            boolean previousDatabaseClosed) {
        return replacementHandle != null && (replacementHandle != previousHandle || !previousDatabaseClosed);
    }

    void clearLegacySessionsAfterBackendReload() {
        if (ownsLegacyGlobals()) {
            ConfigHandler.clearLookupSessions();
            ConfigHandler.clearRollbackSessions();
            Consumer.clearDatabaseReloadPause();
        }
    }

    void handleBackendReloadFailure(Object previousHandle, Object replacementHandle, boolean previousDatabaseClosed) {
        if (replacementHandle != null && replacementHandle != previousHandle) {
            closeHandleQuietly(replacementHandle);
        }
        if (previousDatabaseClosed) {
            synchronized (operationMonitor) {
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
                applyDatabaseReopenFenceLocked(null);
            }
            clearRollbackSessionsIfSyncLegacy();
        }
    }

    boolean commitBackendReopenAndReleaseFence(
            OperationClaim claim,
            Object replacementHandle,
            ConfigHandler.ReloadSnapshot candidateSnapshot,
            long expectedFenceGeneration) {
        boolean fenceApplied = false;
        boolean fenceReleased;
        synchronized (operationMonitor) {
            if (isBackendReloadAbortedLocked(claim)) {
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
                applyDatabaseReopenFenceLocked(null);
                fenceApplied = true;
                fenceReleased = false;
            }
            else if (!canReleaseDatabaseFence(databaseReopenRequired, expectedFenceGeneration, databaseFenceGeneration)) {
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
                fenceReleased = false;
            }
            else {
                this.databaseHandle = replacementHandle;
                this.lastSnapshot = candidateSnapshot;
                this.databaseReopenRequired = false;
                this.databaseReloadPaused = false;
                this.retainedDatabaseLockTarget = null;
                this.runtimeFlags.setDatabaseReachable(true);
                if (ownsLegacyGlobals()) {
                    ConfigHandler.databaseReachable = true;
                }
                fenceReleased = true;
            }
        }
        if (!fenceReleased) {
            if (fenceApplied) {
                clearRollbackSessionsIfSyncLegacy();
            }
            closeHandleQuietly(replacementHandle);
            return false;
        }
        return true;
    }

    boolean abortBackendReopenIfCancelledAfterApply(OperationClaim claim, Object replacementHandle) {
        boolean abortedAfterApply = false;
        synchronized (operationMonitor) {
            if (isBackendReloadAbortedLocked(claim)) {
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
                applyDatabaseReopenFenceLocked(null);
                abortedAfterApply = true;
            }
        }
        if (abortedAfterApply) {
            clearRollbackSessionsIfSyncLegacy();
            closeHandleQuietly(replacementHandle);
            return true;
        }
        return false;
    }

    ReloadOutcome handleBackendReopenFailure(
            Object replacementHandle,
            boolean previousDatabaseClosed,
            boolean automaticRecovery,
            Exception failure) {
        closeHandleQuietly(replacementHandle);
        synchronized (operationMonitor) {
            if (previousDatabaseClosed) {
                this.databaseHandle = null;
                this.retainedDatabaseLockTarget = null;
            }
            applyDatabaseReopenFenceLocked(null);
        }
        clearRollbackSessionsIfSyncLegacy();
        if (!automaticRecovery) {
            logger.log(Level.SEVERE, "Failed to force a clean HyperProtect database reopen.", failure);
        }
        return ReloadOutcome.failure(Phrase.RELOAD_FAILED, failure);
    }

    void closeLegacyHandleAndDatabaseConnection() {
        Object previousHandle = this.databaseHandle;
        this.databaseHandle = null;
        closeHandleQuietly(previousHandle);
        Database.closeConnection();
    }

    boolean releaseLegacyReopenFence(
            OperationClaim claim,
            ConfigHandler.ReloadSnapshot nextSnapshot,
            long expectedFenceGeneration) {
        synchronized (operationMonitor) {
            if (!isBackendReloadAbortedLocked(claim)
                    && canReleaseDatabaseFence(databaseReopenRequired, expectedFenceGeneration, databaseFenceGeneration)) {
                lastSnapshot = nextSnapshot;
                databaseReopenRequired = false;
                databaseReloadPaused = false;
                retainedDatabaseLockTarget = null;
                runtimeFlags.setDatabaseReachable(true);
                if (ownsLegacyGlobals()) ConfigHandler.databaseReachable = true;
                return true;
            }
            discardLegacyHandleLocked();
        }
        clearRollbackSessionsIfSyncLegacy();
        Database.closeConnection();
        return false;
    }

    ReloadOutcome failLegacyDatabaseReopen(boolean automaticRecovery, Exception failure) {
        Database.closeConnection();
        synchronized (operationMonitor) {
            discardLegacyHandleLocked();
        }
        clearRollbackSessionsIfSyncLegacy();
        if (!automaticRecovery) {
            logger.log(Level.SEVERE, "Failed to force a clean HyperProtect database reopen.", failure);
        }
        return ReloadOutcome.failure(Phrase.RELOAD_FAILED, failure);
    }

    static void closeHandleQuietly(Object handle) {
        if (handle instanceof AutoCloseable) {
            try {
                ((AutoCloseable) handle).close();
            }
            catch (Exception ignored) {
                // Best-effort close during reload or failure recovery
            }
        }
    }

    private ConfigHandler.ReloadSnapshot captureCurrentSnapshotSafe() {
        try {
            return ConfigHandler.captureReloadSnapshot();
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    boolean awaitDatabaseReadDrain(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        synchronized (operationMonitor) {
            boolean draining = false;
            try {
                while (operationGate.activeDatabaseReads > 0) {
                    long remainingNanos = deadline - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    if (!draining) {
                        operationGate.maintenanceDrainWaiters++;
                        draining = true;
                    }
                    operationMonitor.wait(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                }
                return true;
            }
            finally {
                if (draining) {
                    if (operationGate.maintenanceDrainWaiters > 0) {
                        operationGate.maintenanceDrainWaiters--;
                    }
                    operationMonitor.notifyAll();
                }
            }
        }
    }

    public static Phrase mapStartResultPhrase(OperationStartResult startResult) {
        if (startResult == OperationStartResult.PURGE_RUNNING) {
            return Phrase.PURGE_IN_PROGRESS;
        }
        if (startResult == OperationStartResult.ROLLBACK_RUNNING) {
            return Phrase.ROLLBACK_IN_PROGRESS;
        }
        if (startResult == OperationStartResult.RELOAD_RUNNING) {
            return Phrase.RELOAD_IN_PROGRESS;
        }
        if (startResult == OperationStartResult.PERSISTENCE_HALTED) {
            return Phrase.DATABASE_PERSISTENCE_HALTED;
        }
        return Phrase.DATABASE_BUSY;
    }

    public static boolean sameDatabaseTarget(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        return DatabaseReloadPolicy.sameDatabaseTarget(previous, next);
    }

    public static boolean sameDatabaseConnectionSettings(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        return DatabaseReloadPolicy.sameDatabaseConnectionSettings(previous, next);
    }

    public static boolean requiresDatabaseRestart(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        return DatabaseReloadPolicy.requiresDatabaseRestart(previous, next);
    }

    public static boolean requiresConsumerTimingRefresh(ConfigHandler.ReloadSnapshot previous, ConfigHandler.ReloadSnapshot next) {
        return previous == null || next == null;
    }

    private boolean isEffectivePersistenceHaltedLocked() {
        return persistenceHalted || (syncLegacyGlobals && consumerState.halted());
    }

    private boolean isEffectiveDatabaseReloadPausedLocked() {
        return databaseReloadPaused || (syncLegacyGlobals && consumerState.reloadPaused());
    }

    private boolean isEffectiveDatabaseReloadRunningLocked() {
        return databaseReloadRunning || (syncLegacyGlobals && consumerState.reloadRunning());
    }

    private boolean isEffectivePurgeRunningLocked() {
        return commandBusyState.isPurgeRunning() || (syncLegacyGlobals && ConfigHandler.purgeRunning);
    }

    /** Lock-free observation for the consumer and shutdown path; all transitions own operationMonitor. */
    public boolean isBackgroundPurgeRunning() {
        return operationGate.activeMaintenanceKind == MaintenanceKind.BACKGROUND_PURGE;
    }

    private enum OperationKind {
        ROLLBACK,
        MAINTENANCE
    }

    public enum MaintenanceKind {
        RELOAD,
        RECOVERY,
        PURGE,
        BACKGROUND_PURGE,
        MIGRATION,
        CONVERTER
    }

    public enum ReloadResult {
        SUCCESS,
        BUSY,
        FAILED
    }

    public enum RecoveryReloadResult {
        SUCCESS,
        FAILED,
        BUSY
    }

    public enum ConsumerPauseResult {
        CHANGED,
        UNCHANGED,
        BUSY,
        UNAVAILABLE
    }

    public final class OperationGate {

        private volatile boolean admissionClosed = true;
        private boolean maintenanceClaimed;
        private int maintenanceDrainWaiters;
        private volatile MaintenanceKind activeMaintenanceKind;
        private int activeDatabaseReads;
        private int activeRollbackOperations;
        private final Set<String> activeRollbackOwners = new HashSet<>();
        private final Map<String, Object> activeRollbackOwnerTokens = new HashMap<>();
        private long pendingRollbackPublications;
        private boolean consumerCleanupPending;

        private OperationGate() {
        }

        public void openAdmission() {
            synchronized (operationMonitor) {
                admissionClosed = false;
                operationMonitor.notifyAll();
            }
        }

        public void closeAdmission() {
            synchronized (operationMonitor) {
                admissionClosed = true;
                operationMonitor.notifyAll();
            }
        }

        public boolean isAdmissionClosed() {
            return admissionClosed;
        }

        public boolean isMaintenanceClaimed() {
            synchronized (operationMonitor) {
                return maintenanceClaimed;
            }
        }

        public boolean isMaintenanceDraining() {
            synchronized (operationMonitor) {
                return isMaintenanceDrainingLocked();
            }
        }

        private boolean isMaintenanceDrainingLocked() {
            return maintenanceDrainWaiters > 0;
        }

        public boolean hasActiveDatabaseOperation() {
            synchronized (operationMonitor) {
                return activeDatabaseReads > 0 || activeRollbackOperations > 0
                        || pendingRollbackPublications > 0 || maintenanceClaimed || consumerCleanupPending;
            }
        }

        private void reset(boolean closed) {
            admissionClosed = closed;
            maintenanceClaimed = false;
            maintenanceDrainWaiters = 0;
            activeMaintenanceKind = null;
            activeDatabaseReads = 0;
            activeRollbackOperations = 0;
            activeRollbackOwners.clear();
            activeRollbackOwnerTokens.clear();
            pendingRollbackPublications = 0L;
            consumerCleanupPending = false;
        }
    }

    public static final class CommandBusyState {

        private volatile boolean converterRunning;
        private volatile boolean purgeRunning;
        private volatile boolean migrationRunning;

        public boolean isConverterRunning() {
            return converterRunning;
        }

        public void setConverterRunning(boolean converterRunning) {
            this.converterRunning = converterRunning;
        }

        public boolean isPurgeRunning() {
            return purgeRunning;
        }

        public void setPurgeRunning(boolean purgeRunning) {
            this.purgeRunning = purgeRunning;
        }

        public boolean isMigrationRunning() {
            return migrationRunning;
        }

        public void setMigrationRunning(boolean migrationRunning) {
            this.migrationRunning = migrationRunning;
        }

        private void reset() {
            converterRunning = false;
            purgeRunning = false;
            migrationRunning = false;
        }
    }

    public static final class RuntimeFlags {

        private volatile boolean serverRunning;
        private volatile boolean databaseReachable = true;
        private volatile boolean shutdownDrainRunning;

        public boolean isServerRunning() {
            return serverRunning;
        }

        public void setServerRunning(boolean serverRunning) {
            this.serverRunning = serverRunning;
        }

        public boolean isDatabaseReachable() {
            return databaseReachable;
        }

        public void setDatabaseReachable(boolean databaseReachable) {
            this.databaseReachable = databaseReachable;
        }

        public boolean isShutdownDrainRunning() {
            return shutdownDrainRunning;
        }

        public void setShutdownDrainRunning(boolean shutdownDrainRunning) {
            this.shutdownDrainRunning = shutdownDrainRunning;
        }

        private void reset() {
            serverRunning = false;
            databaseReachable = true;
            shutdownDrainRunning = false;
        }
    }

    public final class OperationClaim implements AutoCloseable {

        private final OperationKind kind;
        private final MaintenanceKind maintenanceKind;
        private final String ownerKey;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final MaintenanceCancellation cancellation;

        private OperationClaim(OperationKind kind, MaintenanceKind maintenanceKind, String ownerKey) {
            this.kind = kind;
            this.maintenanceKind = maintenanceKind;
            this.ownerKey = ownerKey;
            this.cancellation = kind == OperationKind.MAINTENANCE ? new MaintenanceCancellation() : null;
        }

        public boolean isActive() {
            return active.get();
        }

        private boolean isActiveRollbackClaim() {
            return kind == OperationKind.ROLLBACK && active.get();
        }

        public MaintenanceKind maintenanceKind() {
            return maintenanceKind;
        }

        public boolean isCancellationRequested() {
            return cancellation != null && cancellation.isRequested();
        }

        public void requireContinuing() {
            if (cancellation != null && (cancellation.isRequested() || shuttingDown)) {
                throw new CancellationException("Database maintenance cancelled by shutdown");
            }
        }

        public DatabaseReadLease tryAcquireDatabaseRead() {
            return CoreProtectRuntime.this.tryAcquireDatabaseRead(this);
        }

        public <T> T execute(Callable<T> operation) throws Exception {
            if (kind != OperationKind.MAINTENANCE) {
                throw new IllegalStateException("Only maintenance claims can execute maintenance work");
            }
            try {
                return Objects.requireNonNull(cancellation).execute(() -> {
                    requireContinuing();
                    return operation.call();
                });
            }
            finally {
                close();
            }
        }

        private void requestCancellation() {
            if (cancellation != null) {
                cancellation.request();
            }
        }

        @Override
        public void close() {
            if (!active.compareAndSet(true, false)) {
                return;
            }
            boolean finishDeferredShutdown;
            synchronized (operationMonitor) {
                if (kind == OperationKind.ROLLBACK) {
                    releaseRollbackClaimLocked();
                }
                else {
                    releaseMaintenanceClaimLocked();
                }
                finishDeferredShutdown = shouldFinishDeferredShutdownLocked();
                operationMonitor.notifyAll();
            }
            if (finishDeferredShutdown) {
                scheduleDeferredShutdownCleanup();
            }
        }

        private void releaseRollbackClaimLocked() {
            boolean ownsOperation = ownerKey == null || operationGate.activeRollbackOwnerTokens.get(ownerKey) == this;
            if (ownsOperation && operationGate.activeRollbackOperations > 0) {
                operationGate.activeRollbackOperations--;
            }
            if (ownerKey != null && ownsOperation) {
                operationGate.activeRollbackOwnerTokens.remove(ownerKey);
                operationGate.activeRollbackOwners.remove(ownerKey);
                if (syncLegacyGlobals) {
                    consumerState.clearRollback(ownerKey);
                }
            }
        }

        private void releaseMaintenanceClaimLocked() {
            operationGate.maintenanceClaimed = false;
            operationGate.activeMaintenanceKind = null;
            if (activeMaintenanceOperation == this) {
                activeMaintenanceOperation = null;
            }
            setMaintenanceKindRunningLocked(maintenanceKind, false);
        }
    }

    public final class DatabaseReadLease implements AutoCloseable {

        private final Object databaseHandle;
        private final ConfigHandler.ReloadSnapshot configSnapshot;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private DatabaseReadLease(Object databaseHandle, ConfigHandler.ReloadSnapshot configSnapshot) {
            this.databaseHandle = databaseHandle;
            this.configSnapshot = configSnapshot;
        }

        public Object databaseHandle() {
            return databaseHandle;
        }

        public ConfigHandler.ReloadSnapshot configSnapshot() {
            return configSnapshot;
        }

        public boolean isActive() {
            return active.get();
        }

        @Override
        public void close() {
            if (!active.compareAndSet(true, false)) {
                return;
            }
            boolean finishDeferredShutdown;
            synchronized (operationMonitor) {
                if (operationGate.activeDatabaseReads > 0) {
                    operationGate.activeDatabaseReads--;
                }
                finishDeferredShutdown = shouldFinishDeferredShutdownLocked();
                operationMonitor.notifyAll();
            }
            if (finishDeferredShutdown) {
                scheduleDeferredShutdownCleanup();
            }
        }
    }

    public static final class ClaimOutcome {

        private final OperationClaim claim;
        private final OperationStartResult result;

        public ClaimOutcome(OperationClaim claim, OperationStartResult result) {
            this.claim = claim;
            this.result = Objects.requireNonNull(result, "result");
        }

        public boolean isStarted() {
            return result == OperationStartResult.STARTED && claim != null;
        }

        public OperationClaim claim() {
            return claim;
        }

        public OperationStartResult result() {
            return result;
        }
    }

    public static final class ReloadOutcome {

        private final ReloadResult result;
        private final List<String> notes;
        private final Phrase failurePhrase;
        private final Throwable failure;

        private ReloadOutcome(ReloadResult result, List<String> notes, Phrase failurePhrase, Throwable failure) {
            this.result = Objects.requireNonNull(result, "result");
            this.notes = notes == null ? Collections.emptyList() : Collections.unmodifiableList(notes);
            this.failurePhrase = failurePhrase;
            this.failure = failure;
        }

        public static ReloadOutcome success(List<String> notes) {
            return new ReloadOutcome(ReloadResult.SUCCESS, notes, null, null);
        }

        public static ReloadOutcome busy(Phrase failurePhrase) {
            return new ReloadOutcome(ReloadResult.BUSY, Collections.emptyList(), failurePhrase, null);
        }

        public static ReloadOutcome failure(Phrase failurePhrase, Throwable failure) {
            return new ReloadOutcome(ReloadResult.FAILED, Collections.emptyList(), failurePhrase, failure);
        }

        public ReloadResult result() {
            return result;
        }

        public List<String> notes() {
            return notes;
        }

        public Phrase failurePhrase() {
            return failurePhrase;
        }

        public Throwable failure() {
            return failure;
        }
    }

    public static final class RetainedDatabaseLockTarget {

        private final Path file;
        private final String tablePrefix;
        private final Long lockTime;

        private RetainedDatabaseLockTarget(Path file, String tablePrefix, Long lockTime) {
            this.file = file;
            this.tablePrefix = tablePrefix;
            this.lockTime = lockTime;
        }

        public static RetainedDatabaseLockTarget capture(DatabaseType databaseType, Path file, String tablePrefix, Long lockTime) {
            return null;
        }

        public boolean matches(DatabaseType databaseType, Path file, String tablePrefix) {
            return false;
        }

        public boolean matchesSnapshot(ConfigHandler.ReloadSnapshot snapshot) {
            return false;
        }

        public Path file() {
            return file;
        }

        public String tablePrefix() {
            return tablePrefix;
        }

        public Long lockTime() {
            return lockTime;
        }
    }

    public static final class MaintenanceCancellation {

        private volatile boolean requested;
        private Thread worker;

        public boolean isRequested() {
            return requested;
        }

        public synchronized void request() {
            requested = true;
            if (worker != null) {
                worker.interrupt();
            }
        }

        public <T> T execute(Callable<T> operation) throws Exception {
            Objects.requireNonNull(operation, "operation");
            Thread currentThread = Thread.currentThread();
            synchronized (this) {
                if (worker != null) {
                    throw new IllegalStateException("Database maintenance is already running");
                }
                if (requested) {
                    throw new CancellationException("Database maintenance cancelled by shutdown");
                }
                worker = currentThread;
            }
            try {
                return operation.call();
            }
            finally {
                synchronized (this) {
                    worker = null;
                }
            }
        }
    }

    public static final class ShutdownCleanupState {

        private CleanupState state = CleanupState.READY;

        public synchronized boolean prepareForEnable(boolean operationsActive) {
            if (operationsActive || state == CleanupState.PENDING || state == CleanupState.DEFERRED || state == CleanupState.IN_PROGRESS) {
                return false;
            }
            state = CleanupState.READY;
            return true;
        }

        public synchronized void startShutdown() {
            if (state == CleanupState.READY) {
                state = CleanupState.PENDING;
            }
        }

        public synchronized boolean deferForOperations(boolean operationsActive) {
            if (state == CleanupState.IN_PROGRESS || state == CleanupState.COMPLETE) {
                return false;
            }
            if (operationsActive) {
                state = CleanupState.DEFERRED;
                return true;
            }
            if (state == CleanupState.READY) {
                state = CleanupState.PENDING;
            }
            return false;
        }

        public synchronized boolean begin(boolean operationsActive) {
            if (state == CleanupState.COMPLETE || state == CleanupState.IN_PROGRESS) {
                return false;
            }
            if (operationsActive) {
                state = CleanupState.DEFERRED;
                return false;
            }
            if (state != CleanupState.PENDING && state != CleanupState.DEFERRED) {
                return false;
            }
            state = CleanupState.IN_PROGRESS;
            return true;
        }

        public synchronized boolean isDeferred() {
            return state == CleanupState.DEFERRED;
        }

        public synchronized boolean isComplete() {
            return state == CleanupState.COMPLETE;
        }

        public synchronized CleanupState currentState() {
            return state;
        }

        public synchronized void finish() {
            state = CleanupState.COMPLETE;
        }

        public synchronized void resetForTests() {
            state = CleanupState.READY;
        }

        public enum CleanupState {
            READY,
            PENDING,
            DEFERRED,
            IN_PROGRESS,
            COMPLETE
        }
    }

    public interface ReloadBackend {

        ConfigHandler.ReloadSnapshot loadCandidateSnapshot() throws Exception;

        Object bootstrapDatabase(ConfigHandler.ReloadSnapshot snapshot, Long retainedLockTime) throws Exception;

        void validateHealth(Object databaseHandle) throws Exception;

        boolean applyPatches(Object databaseHandle, ConfigHandler.ReloadSnapshot snapshot) throws Exception;

        void afterReloadApplied(ConfigHandler.ReloadSnapshot snapshot);
    }
}
