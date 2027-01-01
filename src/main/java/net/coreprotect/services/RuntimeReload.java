package net.coreprotect.services;

import static net.coreprotect.services.CoreProtectRuntime.DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS;
import static net.coreprotect.services.CoreProtectRuntime.mapStartResultPhrase;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.command.CommandSender;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.ConfigHandler.ReloadSnapshot;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.Consumer.OperationStartResult;
import net.coreprotect.database.Database;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime.ClaimOutcome;
import net.coreprotect.services.CoreProtectRuntime.MaintenanceKind;
import net.coreprotect.services.CoreProtectRuntime.OperationClaim;
import net.coreprotect.services.CoreProtectRuntime.RecoveryReloadResult;
import net.coreprotect.services.CoreProtectRuntime.ReloadBackend;
import net.coreprotect.services.CoreProtectRuntime.ReloadOutcome;
import net.coreprotect.services.CoreProtectRuntime.ReloadResult;
import net.coreprotect.thread.NetworkHandler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.VersionUtils;

/** Serializes reload work and runs I/O outside the runtime's admission monitor. */
final class RuntimeReload {
    record Target(ReloadSnapshot previous, boolean reopen, long generation) {}
    private record RecoveryScope(ReloadSnapshot snapshot) {}

    private final CoreProtectRuntime runtime;
    private final Logger logger;
    private final boolean syncLegacyGlobals;
    private final ReentrantLock execution = new ReentrantLock();
    private final AtomicBoolean inProgress = new AtomicBoolean();
    private final ThreadLocal<RecoveryScope> recovery = new ThreadLocal<>();
    private volatile ReloadBackend backend;
    private volatile boolean cutoverStarted;

    RuntimeReload(CoreProtectRuntime runtime, Logger logger, boolean syncLegacyGlobals) {
        this.runtime = runtime;
        this.logger = logger;
        this.syncLegacyGlobals = syncLegacyGlobals;
    }

    void setBackend(ReloadBackend backend) {
        this.backend = backend;
    }

    boolean isExecuting() {
        return execution.isLocked();
    }

    boolean inProgress() {
        return inProgress.get();
    }

    void markCutover() {
        cutoverStarted = true;
    }

    boolean cutoverStarted() {
        return cutoverStarted;
    }

    boolean recovering() {
        return recovery.get() != null;
    }

    ReloadSnapshot recoverySnapshot() {
        RecoveryScope scope = recovery.get();
        return scope == null ? null : scope.snapshot();
    }

    CompletableFuture<ReloadOutcome> reloadAsync() {
        if (!inProgress.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(ReloadOutcome.busy(Phrase.RELOAD_IN_PROGRESS));
        }
        // Cancellation of a caller's future must not skip the worker that releases inProgress.
        return CompletableFuture.supplyAsync(() -> runReload(false)).copy();
    }

    CompletableFuture<RecoveryReloadResult> recoverAsync() {
        CancellationException cancellation = runtime.checkRecoveryCancellation();
        if (cancellation != null) return CompletableFuture.failedFuture(cancellation);
        if (!inProgress.compareAndSet(false, true)) {
            cancellation = runtime.checkRecoveryCancellation();
            return cancellation == null ? CompletableFuture.completedFuture(RecoveryReloadResult.BUSY)
                    : CompletableFuture.failedFuture(cancellation);
        }
        return CompletableFuture.supplyAsync(() -> toRecoveryReloadResult(runReload(true))).copy();
    }

    ReloadOutcome reloadSync(boolean automaticRecovery) {
        if (!inProgress.compareAndSet(false, true)) return ReloadOutcome.busy(Phrase.RELOAD_IN_PROGRESS);
        return runReload(automaticRecovery);
    }

    private ReloadOutcome runReload(boolean automaticRecovery) {
        try {
            return execute(automaticRecovery);
        }
        finally {
            inProgress.set(false);
        }
    }

    private static RecoveryReloadResult toRecoveryReloadResult(ReloadOutcome outcome) {
        if (outcome.result() == ReloadResult.SUCCESS) {
            return RecoveryReloadResult.SUCCESS;
        }
        if (outcome.result() == ReloadResult.BUSY) {
            return RecoveryReloadResult.BUSY;
        }
        if (outcome.failure() != null) {
            throw new CompletionException(outcome.failure());
        }
        return RecoveryReloadResult.FAILED;
    }

    private ReloadOutcome execute(boolean automaticRecovery) {
        MaintenanceKind kind = automaticRecovery ? MaintenanceKind.RECOVERY : MaintenanceKind.RELOAD;
        ClaimOutcome claimOutcome = runtime.awaitBeginMaintenanceOperation(kind, DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS, automaticRecovery);
        if (!claimOutcome.isStarted()) {
            return mapClaimRejectionToReloadOutcome(claimOutcome.result());
        }

        ReloadBackend selected;
        ReloadOutcome outcome;
        try (OperationClaim claim = claimOutcome.claim()) {
            execution.lock();
            try {
                selected = backend;
                outcome = runClaimedReload(claim, selected, automaticRecovery);
            }
            finally {
                execution.unlock();
            }
        }
        catch (CancellationException e) {
            return ReloadOutcome.failure(Phrase.RELOAD_FAILED, e);
        }
        catch (Exception e) {
            if (!automaticRecovery) {
                logger.log(Level.SEVERE, "Failed to reload HyperProtect.", e);
            }
            return ReloadOutcome.failure(Phrase.RELOAD_FAILED, e);
        }
        if (selected == null && outcome.result() == ReloadResult.SUCCESS && syncLegacyGlobals) {
            // The claim and write lock are released: the worker can now open the activated target.
            Database.scheduleDeferredIndexMaintenance();
        }
        return outcome;
    }

    private static ReloadOutcome mapClaimRejectionToReloadOutcome(OperationStartResult startResult) {
        if (startResult == OperationStartResult.PERSISTENCE_HALTED) {
            return ReloadOutcome.failure(Phrase.DATABASE_PERSISTENCE_HALTED,
                    new CancellationException("Database persistence is halted."));
        }
        if (startResult == OperationStartResult.INTERRUPTED) {
            return ReloadOutcome.failure(Phrase.RELOAD_FAILED,
                    new CancellationException("Database reload was cancelled during shutdown."));
        }
        return ReloadOutcome.busy(mapStartResultPhrase(startResult));
    }

    private ReloadOutcome runClaimedReload(OperationClaim claim, ReloadBackend backend, boolean automaticRecovery) throws Exception {
        Target target = runtime.reloadTarget();
        if (target == null) {
            return ReloadOutcome.failure(Phrase.CORE_NOT_READY,
                    new CancellationException("Database reload was cancelled because HyperProtect is not enabled."));
        }
        if (backend != null) {
            return new BackendReload(runtime, backend, claim).execute(target.previous(), target.reopen(), target.generation(), automaticRecovery);
        }
        return target.reopen() ? reopen(claim, target.previous(), target.generation(), automaticRecovery) : reloadLegacy(claim);
    }

    private ReloadOutcome reloadLegacy(OperationClaim claim) {
        long deadline = System.nanoTime() + DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS * 1_000_000L;
        boolean reloadLocked = false;
        boolean initAttempted = false;
        try {
            claim.requireContinuing();
            reloadLocked = Consumer.lockDatabaseReload(DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS);
            if (!reloadLocked || !Database.awaitConnectionDrain(remainingMillis(deadline))) {
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            ReloadSnapshot before = ConfigHandler.captureReloadSnapshot();
            cutoverStarted = false;
            initAttempted = true;
            if (!ConfigHandler.performInitialization(false)) {
                runtime.fenceAndCloseLegacyDatabase();
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            return finishClaimedReload(claim, applySnapshot(claim, before));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (initAttempted) runtime.fenceDatabase(e);
            return ReloadOutcome.failure(Phrase.RELOAD_FAILED, e);
        }
        catch (CancellationException e) {
            runtime.fenceLegacyReloadOnCancellation(initAttempted, claim);
            throw e;
        }
        catch (RuntimeException e) {
            if (initAttempted) runtime.fenceDatabase(e);
            throw e;
        }
        finally {
            if (reloadLocked) {
                Consumer.unlockDatabaseMaintenance();
            }
        }
    }

    private ReloadOutcome reopen(OperationClaim claim, ReloadSnapshot previousSnapshot,
            long expectedFenceGeneration, boolean automaticRecovery) {
        long deadline = System.nanoTime() + DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS * 1_000_000L;
        boolean reloadLocked = false;
        try {
            claim.requireContinuing();
            reloadLocked = Consumer.lockDatabaseReload(DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS);
            if (!reloadLocked || !Database.awaitConnectionDrain(remainingMillis(deadline))) {
                throw new IllegalStateException("Timed out waiting for database connections to drain");
            }
            runtime.closeLegacyHandleAndDatabaseConnection();
            claim.requireContinuing();
            cutoverStarted = false;
            if (!initializeLegacyConfigForReopen(automaticRecovery, previousSnapshot)) {
                throw new IllegalStateException("Database reopen initialization failed");
            }
            validateActiveDatabaseHealth();
            ReloadSnapshot nextSnapshot = (automaticRecovery && previousSnapshot != null)
                    ? previousSnapshot
                    : ConfigHandler.captureReloadSnapshot();
            if (!runtime.releaseLegacyReopenFence(claim, nextSnapshot, expectedFenceGeneration)) {
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            if (!refreshSessions(claim)) return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            return finishClaimedReload(claim, ConfigHandler.configNotes(previousSnapshot, nextSnapshot));
        }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return runtime.failLegacyDatabaseReopen(automaticRecovery, failure);
        }
        catch (Exception failure) {
            return runtime.failLegacyDatabaseReopen(automaticRecovery, failure);
        }
        finally {
            if (reloadLocked) {
                Consumer.unlockDatabaseMaintenance();
            }
        }
    }

    private boolean initializeLegacyConfigForReopen(boolean automaticRecovery, ReloadSnapshot previousSnapshot) {
        if (!automaticRecovery) {
            return ConfigHandler.performInitialization(false);
        }
        recovery.set(new RecoveryScope(previousSnapshot));
        try {
            return ConfigHandler.performInitialization(false);
        }
        finally {
            recovery.remove();
        }
    }

    private static void validateActiveDatabaseHealth() throws SQLException {
        try (Connection connection = Database.getConnection(true, 0)) {
            if (connection == null) {
                throw new SQLException("Unable to open database during forced reopen");
            }
            try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT 1")) {
                if (!resultSet.next() || resultSet.getInt(1) != 1) {
                    throw new SQLException("Database reopen health check failed");
                }
            }
        }
    }

    boolean performCommand(CommandSender sender, Runnable beforeCompletionOutput) throws InterruptedException {
        Util.SenderConnection connection = Util.captureSenderConnection(sender);
        if (runtime.isUpgradeTaskRunning()) {
            sendLegacyReloadPhrase(connection, sender, Phrase.UPGRADE_IN_PROGRESS);
            return false;
        }
        final boolean reopenRequiredBeforeStart = runtime.isDatabaseReopenRequired();
        final boolean resumePersistenceAfterCancellation = !Consumer.isDatabaseReloadPaused() && !reopenRequiredBeforeStart;
        boolean resumePersistence = resumePersistenceAfterCancellation;
        boolean endedReload = false;
        OperationStartResult startResult = Consumer.beginDatabaseReload();
        if (startResult != OperationStartResult.STARTED) {
            sendLegacyReloadPhrase(connection, sender, mapStartResultPhrase(startResult));
            return false;
        }
        long deadline = System.nanoTime() + DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS * 1_000_000L;
        execution.lock();
        try {
            sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_STARTED);
            if (!drainForLegacyReload(deadline)) {
                resumePersistence = runtime.shouldResumePersistenceOnPreInitFailure(resumePersistenceAfterCancellation);
                sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_FAILED);
                return false;
            }
            resumePersistence = false;
            cutoverStarted = false;
            ReloadSnapshot previousSnapshot = ConfigHandler.captureReloadSnapshot();
            boolean initialized;
            try {
                initialized = ConfigHandler.performInitialization(false);
            }
            catch (CancellationException e) {
                boolean abortFence = runtime.fenceLegacyReloadOnCancellation(true, null);
                resumePersistence = !abortFence && resumePersistenceAfterCancellation;
                sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_FAILED);
                return false;
            }
            if (!initialized) {
                runtime.fenceAndCloseLegacyDatabase();
                sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_FAILED);
                return false;
            }
            List<String> notes = applySnapshot(null, previousSnapshot);
            if (notes == null) {
                sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_FAILED);
                return false;
            }
            resumePersistence = true;
            Consumer.endDatabaseReload(true);
            endedReload = true;
            emitLegacyReloadSuccessAndStartNetwork(connection, sender, notes, beforeCompletionOutput);
            return true;
        }
        finally {
            try {
                if (!endedReload) {
                    Consumer.endDatabaseReload(resumePersistence);
                }
            }
            finally {
                execution.unlock();
                runtime.onLegacyReloadReleased();
            }
        }
    }

    private boolean drainForLegacyReload(long deadlineNanos) throws InterruptedException {
        if (!runtime.awaitDatabaseReadDrain(remainingMillis(deadlineNanos))) {
            return false;
        }
        if (!Consumer.lockDatabaseReload(DEFAULT_CONNECTION_DRAIN_TIMEOUT_MILLIS)) {
            return false;
        }
        return Database.awaitConnectionDrain(remainingMillis(deadlineNanos));
    }

    private void emitLegacyReloadSuccessAndStartNetwork(
            Util.SenderConnection connection,
            CommandSender sender,
            List<String> notes,
            Runnable beforeCompletionOutput) {
        Database.scheduleDeferredIndexMaintenance();
        if (beforeCompletionOutput != null) {
            beforeCompletionOutput.run();
        }
        sendLegacyReloadPhrase(connection, sender, Phrase.RELOAD_SUCCESS);
        for (String note : notes) {
            sendConnectedMessage(connection, sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + note);
        }
        if (runtime.canStartBackgroundNetwork()) {
            restartBackgroundNetworkFromConfig();
        }
    }

    private static void sendLegacyReloadPhrase(Util.SenderConnection connection, CommandSender sender, Phrase phrase) {
        sendConnectedMessage(connection, sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(phrase));
    }

    private static void sendConnectedMessage(Util.SenderConnection connection, CommandSender sender, String message) {
        connection.runIfConnected(() -> Chat.sendMessage(sender, message));
    }

    private List<String> applySnapshot(OperationClaim claim, ReloadSnapshot before) {
        if (runtime.abortLegacyReloadIfShuttingDown(claim)) return null;
        ReloadSnapshot after = ConfigHandler.captureReloadSnapshot();
        List<String> notes = ConfigHandler.configNotes(before, after);
        if (!runtime.commitLegacyReloadSnapshot(claim, after)) return null;
        return refreshSessions(claim) ? notes : null;
    }

    private boolean refreshSessions(OperationClaim claim) {
        if (syncLegacyGlobals) {
            ConfigHandler.clearLookupSessions();
            ConfigHandler.clearRollbackSessions();
        }
        EntitySpawnTracking.invalidateDatabaseVerification();
        NetworkHandler.stopThreads(2_000L);
        if (runtime.abortLegacyReloadIfShuttingDown(claim)) return false;
        Consumer.notifyConfigReloaded();
        return !runtime.abortLegacyReloadIfShuttingDown(claim);
    }

    private ReloadOutcome finishClaimedReload(OperationClaim claim, List<String> notes) {
        if (notes == null || runtime.abortLegacyReloadIfShuttingDown(claim)) {
            return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
        }
        if (syncLegacyGlobals) Consumer.clearDatabaseReloadPause();
        restartBackgroundNetworkFromConfig();
        return ReloadOutcome.success(notes);
    }

    private static void restartBackgroundNetworkFromConfig() {
        UpdateCheckService.configure(Config.getGlobal().CHECK_UPDATES, VersionUtils.getPluginVersion());
        NetworkHandler.startThread(new NetworkHandler(false, Config.getGlobal().CHECK_UPDATES));
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }
}
