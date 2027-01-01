package net.coreprotect.services;

import java.util.List;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime.OperationClaim;
import net.coreprotect.services.CoreProtectRuntime.ReloadBackend;
import net.coreprotect.services.CoreProtectRuntime.ReloadOutcome;
import net.coreprotect.services.CoreProtectRuntime.RetainedDatabaseLockTarget;

/** One claimed backend reload. CoreProtectRuntime retains exclusive ownership of admission and fence changes. */
final class BackendReload {
    private final CoreProtectRuntime runtime;
    private final ReloadBackend backend;
    private final OperationClaim claim;

    BackendReload(CoreProtectRuntime runtime, ReloadBackend backend, OperationClaim claim) {
        this.runtime = runtime;
        this.backend = backend;
        this.claim = claim;
    }

    ReloadOutcome execute(ConfigHandler.ReloadSnapshot previousSnapshot, boolean forceReopen,
            long expectedFenceGeneration, boolean automaticRecovery) throws Exception {
        claim.requireContinuing();
        if (forceReopen) {
            return reopen(previousSnapshot, expectedFenceGeneration, automaticRecovery);
        }

        ConfigHandler.ReloadSnapshot candidateSnapshot = backend.loadCandidateSnapshot();
        claim.requireContinuing();
        boolean restartRequired = DatabaseReloadPolicy.requiresDatabaseRestart(previousSnapshot, candidateSnapshot);
        boolean previousDatabaseClosed = false;
        Object previousHandle = runtime.databaseHandle();
        Object replacementHandle = null;
        try {
            if (restartRequired) {
                // Never throw IllegalStateException on same-target connection setting changes (M1-20).
                CoreProtectRuntime.closeHandleQuietly(previousHandle);
                previousDatabaseClosed = true;
                runtime.setDatabaseHandle(null);
                replacementHandle = backend.bootstrapDatabase(candidateSnapshot, null);
                backend.validateHealth(replacementHandle);
            }
            else {
                replacementHandle = previousHandle;
            }

            if (!backend.applyPatches(replacementHandle, candidateSnapshot)) {
                throw new IllegalStateException("Database patch application failed");
            }
            if (!runtime.commitBackendReloadHandle(claim, previousHandle, replacementHandle, previousDatabaseClosed, candidateSnapshot)) {
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            backend.afterReloadApplied(candidateSnapshot);
            if (!runtime.verifyBackendReloadNotAbortedAfterApply(claim, previousHandle, replacementHandle, previousDatabaseClosed)) {
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            runtime.clearLegacySessionsAfterBackendReload();
            List<String> notes = ConfigHandler.configNotes(previousSnapshot, candidateSnapshot);
            return ReloadOutcome.success(notes);
        }
        catch (Exception failure) {
            runtime.handleBackendReloadFailure(previousHandle, replacementHandle, previousDatabaseClosed);
            throw failure;
        }
    }

    private ReloadOutcome reopen(ConfigHandler.ReloadSnapshot previousSnapshot, long expectedFenceGeneration, boolean automaticRecovery) {
        Object previousHandle = runtime.databaseHandle();
        RetainedDatabaseLockTarget ownedLockTarget = runtime.retainedDatabaseLockTarget();
        boolean previousDatabaseClosed = previousHandle == null;
        Object replacementHandle = null;
        try {
            if (previousHandle != null) {
                CoreProtectRuntime.closeHandleQuietly(previousHandle);
                previousDatabaseClosed = true;
            }
            // Immediately null closed DB handles so reopen failures never leave stale handles (M1-15b).
            runtime.setDatabaseHandle(null);

            ConfigHandler.ReloadSnapshot candidateSnapshot = resolveReopenCandidateSnapshot(previousSnapshot, automaticRecovery);
            claim.requireContinuing();
            Long retainedTime = resolveRetainedLockTime(ownedLockTarget, candidateSnapshot);
            replacementHandle = bootstrapValidateAndPatchBackend(candidateSnapshot, retainedTime);

            if (!runtime.commitBackendReopenAndReleaseFence(claim, replacementHandle, candidateSnapshot, expectedFenceGeneration)) {
                replacementHandle = null;
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            backend.afterReloadApplied(candidateSnapshot);
            if (runtime.abortBackendReopenIfCancelledAfterApply(claim, replacementHandle)) {
                replacementHandle = null;
                return ReloadOutcome.failure(Phrase.RELOAD_FAILED, null);
            }
            runtime.clearLegacySessionsAfterBackendReload();
            List<String> notes = ConfigHandler.configNotes(previousSnapshot, candidateSnapshot);
            return ReloadOutcome.success(notes);
        }
        catch (Exception failure) {
            return runtime.handleBackendReopenFailure(replacementHandle, previousDatabaseClosed, automaticRecovery, failure);
        }
    }

    private ConfigHandler.ReloadSnapshot resolveReopenCandidateSnapshot(
            ConfigHandler.ReloadSnapshot previousSnapshot,
            boolean automaticRecovery) throws Exception {
        if (automaticRecovery && previousSnapshot != null) {
            return previousSnapshot;
        }
        return backend.loadCandidateSnapshot();
    }

    private static Long resolveRetainedLockTime(
            RetainedDatabaseLockTarget ownedLockTarget,
            ConfigHandler.ReloadSnapshot candidateSnapshot) {
        if (ownedLockTarget != null && ownedLockTarget.matchesSnapshot(candidateSnapshot)) {
            return ownedLockTarget.lockTime();
        }
        return null;
    }

    private Object bootstrapValidateAndPatchBackend(
            ConfigHandler.ReloadSnapshot candidateSnapshot,
            Long retainedTime) throws Exception {
        Object handle = backend.bootstrapDatabase(candidateSnapshot, retainedTime);
        try {
            backend.validateHealth(handle);
            if (!backend.applyPatches(handle, candidateSnapshot)) {
                throw new IllegalStateException("Database patch application failed");
            }
            return handle;
        }
        catch (Exception failure) {
            CoreProtectRuntime.closeHandleQuietly(handle);
            throw failure;
        }
    }
}
