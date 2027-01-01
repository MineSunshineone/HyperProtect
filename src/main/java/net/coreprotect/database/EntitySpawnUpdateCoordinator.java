package net.coreprotect.database;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.rollback.EntityRollbackState;
import net.coreprotect.model.entity.EntityContainerRollbackUpdate;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.utility.EntitySpawnSession;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;

public final class EntitySpawnUpdateCoordinator {

    private final Map<UUID, LocationConfirmation> locationConfirmations = new LinkedHashMap<>();
    private final Map<UUID, Long> verificationConfirmations = new LinkedHashMap<>();
    private final Map<UUID, Long> missingRows = new LinkedHashMap<>();
    private final List<EntitySpawnData> lifecycleData = new ArrayList<>();
    private final Set<EntitySpawnData> appliedLifecycleData = new HashSet<>();
    private final Set<UUID> deferredLifecycleUuids = new HashSet<>();
    private final Map<Integer, EntitySpawnData> transitionData = new LinkedHashMap<>();
    private final Set<Integer> transitionRows = new HashSet<>();
    private final Set<Integer> permanentTransitionRows = new HashSet<>();
    private final Map<Integer, EntityContainerRollbackUpdate> combinedTransitionData = new LinkedHashMap<>();
    private final Set<Integer> combinedTransitionRows = new HashSet<>();
    private final Set<Integer> permanentCombinedTransitionRows = new HashSet<>();
    private final EntityRollbackState rowOwner = EntitySpawnSession.rollback();
    private final long trackingSession = rowOwner.session();

    public boolean begin(EntitySpawnData data) {
        Objects.requireNonNull(data, "data");
        if (isLifecycle(data)) {
            lifecycleData.add(data);
            if (dependsOnDeferredLifecycle(data)) {
                deferLifecycle(data);
                return false;
            }
        }
        if (isTransition(data)) {
            int trackingRowId = data.getTrackingRowId();
            transitionData.put(trackingRowId, data);
            transitionRows.remove(trackingRowId);
            permanentTransitionRows.remove(trackingRowId);
        }
        return true;
    }

    public void applied(EntitySpawnData data) {
        if (isLifecycle(data)) {
            appliedLifecycleData.add(data);
            if (data.getOperation() == EntitySpawnData.Operation.REMOVED) {
                clearActiveConfirmations(data.getUuid());
            }
        }
    }

    public void failed(EntitySpawnData data) {
        if (isLifecycle(data) || introducesTrackedUuid(data)) {
            deferLifecycle(data);
        }
    }

    public boolean permanentTransitionFailed(EntitySpawnData data, Exception failure) {
        if (failure.getSuppressed().length == 0) {
            permanentTransitionRows.add(data.getTrackingRowId());
            return true;
        }
        failed(data);
        return false;
    }

    public void beginCombined(EntityContainerRollbackUpdate update) {
        EntitySpawnData data = update.getTransition();
        int trackingRowId = data.getTrackingRowId();
        combinedTransitionData.put(trackingRowId, update);
        combinedTransitionRows.remove(trackingRowId);
        permanentCombinedTransitionRows.remove(trackingRowId);
    }

    public void combinedApplied(int trackingRowId) {
        transitionRows.remove(trackingRowId);
        combinedTransitionRows.add(trackingRowId);
    }

    public boolean permanentCombinedFailed(EntitySpawnData data, Exception failure) {
        transitionRows.remove(data.getTrackingRowId());
        if (failure.getSuppressed().length == 0) {
            permanentCombinedTransitionRows.add(data.getTrackingRowId());
            return true;
        }
        failed(data);
        return false;
    }

    public void combinedFailed(EntitySpawnData data) {
        transitionRows.remove(data.getTrackingRowId());
        failed(data);
    }

    public void transitionApplied(int trackingRowId) {
        transitionRows.add(trackingRowId);
    }

    public void verificationFound(EntitySpawnData data) {
        UUID uuid = data.getUuid();
        missingRows.remove(uuid);
        verificationConfirmations.put(uuid, data.getVerificationEpoch());
    }

    public void verificationMissing(EntitySpawnData data) {
        entityMissing(data.getUuid(), data.getVerificationEpoch());
    }

    public void locationFound(EntitySpawnData data) {
        UUID uuid = data.getUuid();
        missingRows.remove(uuid);
        locationConfirmations.put(uuid, new LocationConfirmation(data));
    }

    public void locationMissing(EntitySpawnData data) {
        entityMissing(data.getUuid(), data.getVerificationEpoch());
    }

    public void entityFound(UUID uuid) {
        missingRows.remove(uuid);
    }

    public void entityMissing(UUID uuid) {
        entityMissing(uuid, Long.MIN_VALUE);
    }

    private void entityMissing(UUID uuid, long epoch) {
        clearActiveConfirmations(uuid);
        missingRows.put(uuid, epoch);
    }

    private void clearActiveConfirmations(UUID uuid) {
        locationConfirmations.remove(uuid);
        verificationConfirmations.remove(uuid);
    }

    public void afterCommit(boolean committed) {
        Set<UUID> deferredUuids = new HashSet<>();
        List<EntitySpawnData> lifecycleRetries = collectLifecycleRetries(committed, deferredUuids);
        deferUnappliedTransitions(committed, deferredUuids);

        try {
            if (committed) {
                confirmTracking(deferredUuids);
            }
        }
        finally {
            finalizeTransitionsAfterCommit(committed, lifecycleRetries);
        }
    }

    private List<EntitySpawnData> collectLifecycleRetries(boolean committed, Set<UUID> deferredUuids) {
        List<EntitySpawnData> lifecycleRetries = new ArrayList<>();
        for (EntitySpawnData data : lifecycleData) {
            if (!committed || !appliedLifecycleData.contains(data)) {
                lifecycleRetries.add(data);
                deferLifecycle(data);
                addDeferredUuid(data, deferredUuids);
            }
        }
        return lifecycleRetries;
    }

    private void deferUnappliedTransitions(boolean committed, Set<UUID> deferredUuids) {
        for (Map.Entry<Integer, EntitySpawnData> transition : transitionData.entrySet()) {
            deferTransitionIfUnapplied(transition.getKey(), transition.getValue(), committed, permanentTransitionRows, transitionRows, deferredUuids);
        }
        for (Map.Entry<Integer, EntityContainerRollbackUpdate> transition : combinedTransitionData.entrySet()) {
            deferTransitionIfUnapplied(transition.getKey(), transition.getValue().getTransition(), committed, permanentCombinedTransitionRows, combinedTransitionRows, deferredUuids);
        }
    }

    private void deferTransitionIfUnapplied(Integer trackingRowId, EntitySpawnData data, boolean committed,
            Set<Integer> permanentRows, Set<Integer> appliedRows, Set<UUID> deferredUuids) {
        if (!permanentRows.contains(trackingRowId) && introducesTrackedUuid(data) && (!committed || !appliedRows.contains(trackingRowId))) {
            deferLifecycle(data);
            deferredUuids.add(data.getUuid());
        }
    }

    private void finalizeTransitionsAfterCommit(boolean committed, List<EntitySpawnData> lifecycleRetries) {
        List<EntitySpawnData> retries = new ArrayList<>();
        List<EntitySpawnData> transitionRetries = new ArrayList<>();
        for (Map.Entry<Integer, EntitySpawnData> transition : transitionData.entrySet()) {
            if (!releaseCompletedOrPermanentTransition(transition.getKey(), transition.getValue(), committed, permanentTransitionRows, transitionRows)) {
                retries.add(transition.getValue());
                transitionRetries.add(transition.getValue());
            }
        }
        List<EntityContainerRollbackUpdate> combinedRetries = new ArrayList<>();
        for (Map.Entry<Integer, EntityContainerRollbackUpdate> transition : combinedTransitionData.entrySet()) {
            EntityContainerRollbackUpdate update = transition.getValue();
            if (!releaseCompletedOrPermanentTransition(transition.getKey(), update.getTransition(), committed, permanentCombinedTransitionRows, combinedTransitionRows)) {
                combinedRetries.add(update);
            }
        }
        retries.addAll(lifecycleRetries);
        EntitySpawnSession.applyCommit(trackingSession, () -> queueRetries(combinedRetries, retries, transitionRetries));
        clearPending();
    }

    private boolean releaseCompletedOrPermanentTransition(int trackingRowId, EntitySpawnData data, boolean committed,
            Set<Integer> permanentRows, Set<Integer> appliedRows) {
        if (permanentRows.contains(trackingRowId)) {
            clearTracking(data);
            rowOwner.release(trackingRowId);
            return true;
        }
        if (committed && appliedRows.contains(trackingRowId)) {
            rowOwner.release(trackingRowId);
            return true;
        }
        return false;
    }

    public void afterDiscard() {
        Set<Integer> trackingRows = new HashSet<>(transitionData.keySet());
        trackingRows.addAll(combinedTransitionData.keySet());
        Map<UUID, EntitySpawnData> identityVerifications = new LinkedHashMap<>();
        for (EntitySpawnData data : lifecycleData) {
            if (data.getOperation() == EntitySpawnData.Operation.VERIFY) {
                identityVerifications.put(data.getUuid(), data);
            }
        }
        try {
            for (Integer trackingRowId : trackingRows) {
                rowOwner.release(trackingRowId);
            }
        }
        finally {
            clearPending();
            deferredLifecycleUuids.clear();
            for (Map.Entry<UUID, EntitySpawnData> verification : identityVerifications.entrySet()) {
                runTrackingConfirmation(() -> {
                    EntitySpawnData data = verification.getValue();
                    UUID trackedUuid = EntitySpawnTracking.currentTrackingUuid(data.getUuid());
                    UUID targetUuid = trackedUuid != null ? trackedUuid : data.getUuid();
                    EntitySpawnData retry = data.relocateVerification(targetUuid);
                    if (retry == null) {
                        EntitySpawnTracking.abandonDatabaseIdentityVerification(verification.getKey(), data.getVerificationEpoch());
                        ErrorReporter.report(new IllegalStateException("Dropped entity identity verification after three retries: " + verification.getKey()));
                    }
                    else if (!EntitySpawnTracking.retryPendingDatabaseIdentityVerification(verification.getKey())) {
                        Queue.queueEntitySpawnUpdateFirst(retry);
                    }
                });
            }
        }
    }

    public void afterRetain() {
        clearPending();
        deferredLifecycleUuids.clear();
    }

    public Checkpoint checkpoint() {
        return new Checkpoint(this);
    }

    public void restore(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        replace(locationConfirmations, checkpoint.locationConfirmations);
        replace(verificationConfirmations, checkpoint.verificationConfirmations);
        replace(missingRows, checkpoint.missingRows);
        replace(lifecycleData, checkpoint.lifecycleData);
        replace(appliedLifecycleData, checkpoint.appliedLifecycleData);
        replace(deferredLifecycleUuids, checkpoint.deferredLifecycleUuids);
        replace(transitionData, checkpoint.transitionData);
        replace(transitionRows, checkpoint.transitionRows);
        replace(permanentTransitionRows, checkpoint.permanentTransitionRows);
        replace(combinedTransitionData, checkpoint.combinedTransitionData);
        replace(combinedTransitionRows, checkpoint.combinedTransitionRows);
        replace(permanentCombinedTransitionRows, checkpoint.permanentCombinedTransitionRows);
    }

    public void clearDeferred() {
        deferredLifecycleUuids.clear();
    }

    public static boolean isLifecycle(EntitySpawnData data) {
        EntitySpawnData.Operation operation = data.getOperation();
        return operation == EntitySpawnData.Operation.VERIFY || operation == EntitySpawnData.Operation.LOCATION || operation == EntitySpawnData.Operation.REMOVED || operation == EntitySpawnData.Operation.REVIVED;
    }

    private static boolean isTransition(EntitySpawnData data) {
        EntitySpawnData.Operation operation = data.getOperation();
        return operation == EntitySpawnData.Operation.ROLLBACK || operation == EntitySpawnData.Operation.RESTORE || operation == EntitySpawnData.Operation.KILL_ROLLBACK || operation == EntitySpawnData.Operation.KILL_RESTORE || operation == EntitySpawnData.Operation.COMPOSITE_ROLLBACK || operation == EntitySpawnData.Operation.COMPOSITE_RESTORE || operation == EntitySpawnData.Operation.CLAIM_RELEASE;
    }

    private static boolean introducesTrackedUuid(EntitySpawnData data) {
        return data.getOperation() == EntitySpawnData.Operation.RESTORE || data.getOperation() == EntitySpawnData.Operation.KILL_ROLLBACK;
    }

    private boolean dependsOnDeferredLifecycle(EntitySpawnData data) {
        return deferredLifecycleUuids.contains(data.getUuid()) || (data.getOperation() == EntitySpawnData.Operation.REVIVED && data.getPreviousUuid() != null && deferredLifecycleUuids.contains(data.getPreviousUuid()));
    }

    private void deferLifecycle(EntitySpawnData data) {
        addDeferredUuid(data, deferredLifecycleUuids);
    }

    private void confirmTracking(Set<UUID> deferredUuids) {
        for (LocationConfirmation confirmation : locationConfirmations.values()) {
            if (!deferredUuids.contains(confirmation.uuid)) {
                runTrackingConfirmation(() -> EntitySpawnTracking.confirmDatabaseLocation(confirmation.uuid, confirmation.location, confirmation.epoch));
            }
        }
        for (Map.Entry<UUID, Long> confirmation : verificationConfirmations.entrySet()) {
            if (!deferredUuids.contains(confirmation.getKey())) {
                runTrackingConfirmation(() -> EntitySpawnTracking.confirmDatabaseVerification(confirmation.getKey(), confirmation.getValue()));
            }
        }
        for (Map.Entry<UUID, Long> missing : missingRows.entrySet()) {
            if (!deferredUuids.contains(missing.getKey())) {
                runTrackingConfirmation(() -> {
                    if (missing.getValue() == Long.MIN_VALUE) {
                        EntitySpawnTracking.confirmDatabaseIdentityMissing(missing.getKey());
                    }
                    else {
                        EntitySpawnTracking.confirmDatabaseIdentityMissing(missing.getKey(), missing.getValue());
                    }
                });
            }
        }
    }

    private void queueRetries(List<EntityContainerRollbackUpdate> combinedRetries, List<EntitySpawnData> retries, List<EntitySpawnData> transitionRetries) {
        try {
            Queue.queueEntityRetriesFirst(combinedRetries, retries);
        }
        catch (Exception exception) {
            for (EntitySpawnData data : transitionRetries) {
                cleanupFailedRetry(data, exception);
            }
            for (EntityContainerRollbackUpdate update : combinedRetries) {
                cleanupFailedRetry(update.getTransition(), exception);
            }
            ErrorReporter.report(exception);
        }
    }

    private void cleanupFailedRetry(EntitySpawnData data, Exception failure) {
        try {
            rowOwner.release(data.getTrackingRowId());
            if (data.getUuid() != null) {
                EntitySpawnSession.applyCommit(trackingSession, () -> EntitySpawnTracking.clearTracking(data.getUuid()));
            }
        }
        catch (Exception cleanupException) {
            failure.addSuppressed(cleanupException);
        }
    }

    private void clearTracking(EntitySpawnData data) {
        if (data.getUuid() != null) {
            runTrackingConfirmation(() -> EntitySpawnTracking.clearTracking(data.getUuid()));
        }
    }

    private void clearPending() {
        locationConfirmations.clear();
        verificationConfirmations.clear();
        missingRows.clear();
        lifecycleData.clear();
        appliedLifecycleData.clear();
        transitionData.clear();
        transitionRows.clear();
        permanentTransitionRows.clear();
        combinedTransitionData.clear();
        combinedTransitionRows.clear();
        permanentCombinedTransitionRows.clear();
    }

    private static void addDeferredUuid(EntitySpawnData data, Set<UUID> uuids) {
        if (data.getUuid() != null) {
            uuids.add(data.getUuid());
        }
        if (data.getOperation() == EntitySpawnData.Operation.REVIVED && data.getPreviousUuid() != null) {
            uuids.add(data.getPreviousUuid());
        }
    }

    private void runTrackingConfirmation(Runnable confirmation) {
        EntitySpawnSession.applyCommit(trackingSession, () -> {
            try {
                confirmation.run();
            }
            catch (Exception exception) {
                ErrorReporter.report(exception);
            }
        });
    }

    private static <K, V> void replace(Map<K, V> target, Map<K, V> source) {
        target.clear();
        target.putAll(source);
    }

    private static <E> void replace(Set<E> target, Set<E> source) {
        target.clear();
        target.addAll(source);
    }

    private static <E> void replace(List<E> target, List<E> source) {
        target.clear();
        target.addAll(source);
    }

    public static final class Checkpoint {

        private final Map<UUID, LocationConfirmation> locationConfirmations;
        private final Map<UUID, Long> verificationConfirmations;
        private final Map<UUID, Long> missingRows;
        private final List<EntitySpawnData> lifecycleData;
        private final Set<EntitySpawnData> appliedLifecycleData;
        private final Set<UUID> deferredLifecycleUuids;
        private final Map<Integer, EntitySpawnData> transitionData;
        private final Set<Integer> transitionRows;
        private final Set<Integer> permanentTransitionRows;
        private final Map<Integer, EntityContainerRollbackUpdate> combinedTransitionData;
        private final Set<Integer> combinedTransitionRows;
        private final Set<Integer> permanentCombinedTransitionRows;

        private Checkpoint(EntitySpawnUpdateCoordinator coordinator) {
            locationConfirmations = new LinkedHashMap<>(coordinator.locationConfirmations);
            verificationConfirmations = new LinkedHashMap<>(coordinator.verificationConfirmations);
            missingRows = new LinkedHashMap<>(coordinator.missingRows);
            lifecycleData = new ArrayList<>(coordinator.lifecycleData);
            appliedLifecycleData = new HashSet<>(coordinator.appliedLifecycleData);
            deferredLifecycleUuids = new HashSet<>(coordinator.deferredLifecycleUuids);
            transitionData = new LinkedHashMap<>(coordinator.transitionData);
            transitionRows = new HashSet<>(coordinator.transitionRows);
            permanentTransitionRows = new HashSet<>(coordinator.permanentTransitionRows);
            combinedTransitionData = new LinkedHashMap<>(coordinator.combinedTransitionData);
            combinedTransitionRows = new HashSet<>(coordinator.combinedTransitionRows);
            permanentCombinedTransitionRows = new HashSet<>(coordinator.permanentCombinedTransitionRows);
        }
    }

    private static final class LocationConfirmation {

        private final UUID uuid;
        private final Location location;
        private final long epoch;

        private LocationConfirmation(EntitySpawnData data) {
            uuid = data.getUuid();
            location = data.getLocation();
            epoch = data.getVerificationEpoch();
        }
    }
}
