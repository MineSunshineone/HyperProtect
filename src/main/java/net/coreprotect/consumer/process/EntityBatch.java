package net.coreprotect.consumer.process;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.ConsumerEntitySpawnUpdates;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.logger.EntityInteractionLogger;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.model.entity.EntityContainerRollbackUpdate;
import net.coreprotect.model.entity.EntityContainerTransaction;
import net.coreprotect.model.entity.EntityInteraction;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.model.entity.EntitySpawnIdentity;
import net.coreprotect.model.rollback.RollbackUpdateTargets;
import net.coreprotect.utility.EntitySpawnSession;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.ingest.BatchCommitPolicy.TransactionOutcome;
import top.minesunshineone.hyperprotect.ingest.RollbackMarkers;

/** Entity writes share resolved identities across subbatches, but pending effects belong to one commit only. */
final class EntityBatch {
    private record Container(String user, EntityContainerTransaction transaction, boolean active, boolean retry) {}
    private record Interaction(String user, EntityInteraction interaction, boolean active, boolean retry) {}
    private record Spawn(String user, EntitySpawnData data, boolean confirm, boolean retry) {}
    private record Rollback(String user, Location location, List<Object[]> rows, int type, boolean inventory, boolean retry) {}

    final long session = EntitySpawnSession.current();
    final Map<UUID, EntitySpawnIdentity> identities = new LinkedHashMap<>();
    ConsumerEntitySpawnUpdates updates;

    private final Map<UUID, Location> confirmations = new LinkedHashMap<>();
    private final Set<UUID> invalidated = new HashSet<>();
    private final Set<UUID> promoted = new HashSet<>();
    private final List<Container> containers = new ArrayList<>();
    private final List<Interaction> interactions = new ArrayList<>();
    private final List<Spawn> spawns = new ArrayList<>();
    private final List<Rollback> rollbacks = new ArrayList<>();

    void container(ConsumerWriteBatch batch, int index, String user, EntityContainerTransaction transaction) throws Exception {
        EntitySpawnIdentity identity = identities.get(transaction.getEntityUuid());
        ContainerTransactionProcess.EntityProcessResult result = null;
        try {
            result = ContainerTransactionProcess.processEntity(batch, index, user, transaction, identity);
        }
        finally {
            if (result == null) containers.add(new Container(user, transaction, false, true));
        }
        if (result == null) return;
        identities.put(transaction.getEntityUuid(), result.identity);
        if (result.createdIdentity) {
            promoted.add(transaction.getEntityUuid());
        }
        if (transaction.hasIdentityPromotion()) {
            containers.add(new Container(user, transaction, result.identityActive, false));
        }
    }

    void interaction(ConsumerWriteBatch batch, String user, EntityInteraction interaction) throws Exception {
        EntityInteractionLogger.LogContext logContext = EntityInteractionLogger.prepare(user, interaction);
        if (logContext == null) {
            cancelPromotion(session, interaction);
            return;
        }
        EntitySpawnIdentity existing = identities.get(interaction.getEntityUuid());
        EntitySpawnIdentity[] loggedIdentity = { existing };
        boolean[] identityActive = new boolean[1];
        try {
            logEntityInteraction(batch, interaction, logContext, loggedIdentity, identityActive);
        }
        catch (Exception e) {
            interactions.add(new Interaction(user, interaction, false, true));
            throw e;
        }
        identities.put(interaction.getEntityUuid(), loggedIdentity[0]);
        interactions.add(new Interaction(user, interaction, identityActive[0], false));
        if (existing == null) {
            promoted.add(interaction.getEntityUuid());
        }
        if (identityActive[0]) {
            confirmations.put(interaction.getEntityUuid(), interaction.getCurrentLocation());
            if (updates != null) {
                updates.identityFound(interaction.getEntityUuid());
            }
        }
    }

    void spawn(ConsumerWriteBatch batch, String user, Object object) throws Exception {
        if (!(object instanceof EntitySpawnData spawnData)) {
            return;
        }
        EntitySpawnIdentity existing = identities.get(spawnData.getUuid());
        EntitySpawnIdentity spawnIdentity;
        try {
            spawnIdentity = EntitySpawnLogProcess.process(batch, spawnData, user, existing);
        }
        catch (Exception e) {
            spawns.add(new Spawn(user, spawnData, false, true));
            throw e;
        }
        if (spawnIdentity != null) {
            identities.put(spawnData.getUuid(), spawnIdentity);
            if (existing == null) {
                promoted.add(spawnData.getUuid());
                spawns.add(new Spawn(user, spawnData, true, false));
                if (updates != null) {
                    updates.identityFound(spawnData.getUuid());
                }
            }
        }
        else if (existing == null) {
            spawns.add(new Spawn(user, spawnData, false, false));
        }
    }

    void update(Object object) throws Exception {
        if (!(object instanceof EntitySpawnData update)) {
            return;
        }
        if (update.getOperation() == EntitySpawnData.Operation.REMOVED && update.getUuid() != null) {
            confirmations.remove(update.getUuid());
            invalidated.add(update.getUuid());
        }
        if (update.getPreviousUuid() != null) {
            EntitySpawnIdentity previousIdentity = identities.get(update.getPreviousUuid());
            if (previousIdentity != null && identities.putIfAbsent(update.getUuid(), previousIdentity) == null) {
                promoted.add(update.getUuid());
            }
        }
        EntitySpawnIdentity createdIdentity = updates.apply(update);
        if (createdIdentity != null) {
            identities.put(createdIdentity.getUuid(), createdIdentity);
            promoted.add(createdIdentity.getUuid());
        }
    }

    private static void logEntityInteraction(ConsumerWriteBatch batch,
            EntityInteraction interaction, EntityInteractionLogger.LogContext context,
            EntitySpawnIdentity[] identity, boolean[] active) throws Exception {
        batch.executeAtomically("entity_interaction_log", () -> {
            if (identity[0] == null) {
                identity[0] = EntitySpawnStatement.insertIdentity(batch, interaction.getTime(), interaction.getEntityUuid(), interaction.getOrigin(), interaction.getCurrentLocation());
            }
            active[0] = EntityInteractionLogger.log(batch, identity[0], interaction, context);
        });
    }

    void rollback(ConsumerWriteBatch batch, String user, Location location, List<Object[]> rows,
            int type, boolean inventory) throws Exception {
        if (rows == null) return;
        boolean applied = false;
        try {
            batch.executeAtomically("entity_container_rollback", () -> RollbackUpdateProcess.processChecked(
                    batch, rows, type, RollbackUpdateTargets.ENTITY_CONTAINER, inventory));
            applied = true;
        }
        finally {
            // The queue already stores immutable, compact markers. Copy only legacy mutable row lists.
            List<Object[]> markers = rows instanceof RollbackMarkers ? rows : EntityContainerRollbackUpdate.copyRows(rows);
            rollbacks.add(new Rollback(user, location == null ? null : location.clone(), markers, type, inventory, !applied));
        }
    }

    void complete(TransactionOutcome outcome) {
        try {
            if (updates != null) {
                switch (outcome) {
                    case RETAINED -> updates.afterRetain();
                    case DISCARDED -> updates.afterDiscard();
                    case COMMITTED, RETRY -> updates.afterCommit(outcome == TransactionOutcome.COMMITTED);
                }
            }
        }
        finally {
            finishPending(outcome);
        }
    }

    private void finishPending(TransactionOutcome outcome) {
        try {
            // Retained rows are still in the consumer buffer. Requeueing them would duplicate the writes.
            if (outcome == TransactionOutcome.RETAINED) return;
            if (outcome == TransactionOutcome.DISCARDED) verifyDiscardedPromotions();
            else publishPending(outcome == TransactionOutcome.RETRY);
            for (Spawn pending : spawns) apply(() -> finishSpawn(pending, outcome));
        }
        finally {
            if (outcome != TransactionOutcome.COMMITTED) promoted.forEach(identities::remove);
            containers.clear();
            rollbacks.clear();
            interactions.clear();
            spawns.clear();
            confirmations.clear();
            invalidated.clear();
            promoted.clear();
        }
    }

    private void publishPending(boolean retryAll) {
        if (!retryAll) confirmContainers();
        for (Container pending : containers) {
            if (retryAll || pending.retry) apply(() -> retryContainer(pending));
        }
        for (Rollback pending : rollbacks) {
            if (retryAll || pending.retry) {
                apply(() -> Queue.queueEntityContainerRollbackUpdate(pending.user, pending.location,
                        pending.rows, pending.type, pending.inventory));
            }
        }
        if (!retryAll) confirmInteractions();
        for (Interaction pending : interactions) {
            if (retryAll || pending.retry) apply(() -> retryInteraction(pending));
        }
    }

    private void confirmContainers() {
        for (Container pending : containers) {
            EntityContainerTransaction transaction = pending.transaction;
            if (pending.retry || !transaction.hasIdentityPromotion()) continue;
            apply(() -> {
                if (pending.active) {
                    EntitySpawnTracking.confirmDatabaseIdentity(transaction.getEntityUuid(), transaction.getCurrentLocation());
                }
                else {
                    EntitySpawnTracking.clearTracking(transaction.getEntityUuid());
                }
            });
        }
    }

    private void confirmInteractions() {
        confirmations.forEach((uuid, location) -> {
            if (!invalidated.contains(uuid)) apply(() -> EntitySpawnTracking.confirmDatabaseIdentity(uuid, location));
        });
        for (Interaction pending : interactions) {
            if (!pending.retry && !pending.active) invalidated.add(pending.interaction.getEntityUuid());
        }
        for (UUID uuid : invalidated) apply(() -> EntitySpawnTracking.clearTracking(uuid));
    }

    private void verifyDiscardedPromotions() {
        Set<UUID> verified = new HashSet<>();
        for (Container pending : containers) {
            EntityContainerTransaction transaction = pending.transaction;
            if (transaction.hasIdentityPromotion()) verifyOnce(verified, transaction.getEntityUuid(), transaction.getCurrentLocation());
        }
        for (Container pending : containers) apply(() -> cancelPromotion(pending.transaction));
        for (Interaction pending : interactions) {
            EntityInteraction interaction = pending.interaction;
            if (pending.retry) apply(() -> cancelPromotion(interaction));
            else verifyOnce(verified, interaction.getEntityUuid(), interaction.getCurrentLocation());
        }
        for (Interaction pending : interactions) {
            if (!pending.retry && verified.contains(pending.interaction.getEntityUuid())) {
                apply(() -> cancelPromotion(pending.interaction));
            }
        }
    }

    private void verifyOnce(Set<UUID> verified, UUID uuid, Location location) {
        if (verified.contains(uuid)) return;
        apply(() -> {
            EntitySpawnTracking.verifyPendingDatabaseIdentity(uuid, location);
            verified.add(uuid);
        });
    }

    private void apply(Runnable action) {
        try {
            EntitySpawnSession.applyCommit(session, action);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    static void cancelPromotion(long session, Object object) {
        if (object instanceof EntityInteraction || object instanceof EntityContainerTransaction) {
            EntitySpawnSession.applyCommit(session, () -> cancelPromotion(object));
        }
    }

    private static void cancelPromotion(Object object) {
        if (object instanceof EntityInteraction interaction && interaction.hasIdentityPromotion()) {
            EntitySpawnTracking.cancelDatabaseIdentityPromotion(interaction.getEntityUuid(), interaction.getCurrentLocation());
        }
        else if (object instanceof EntityContainerTransaction transaction && transaction.hasIdentityPromotion()) {
            EntitySpawnTracking.cancelDatabaseIdentityPromotion(transaction.getEntityUuid(), transaction.getCurrentLocation());
        }
    }

    private static void retryContainer(Container pending) {
        EntityContainerTransaction retry = pending.transaction.retry();
        if (retry != null) Queue.queueEntityContainerTransaction(pending.user, retry);
        else {
            cancelPromotion(pending.transaction);
            reportDropped("entity container transaction without tracking row", pending.transaction.getEntityUuid());
        }
    }

    private static void retryInteraction(Interaction pending) {
        EntityInteraction retry = pending.interaction.retry();
        if (retry != null) Queue.queueEntityInteraction(pending.user, retry);
        else {
            cancelPromotion(pending.interaction);
            reportDropped("entity interaction after repeated persistence failures", pending.interaction.getEntityUuid());
        }
    }

    private static void finishSpawn(Spawn pending, TransactionOutcome outcome) {
        EntitySpawnData data = pending.data;
        if (outcome != TransactionOutcome.COMMITTED) {
            EntitySpawnTracking.reverifyDatabaseRow(data.getUuid(), data.getLocation());
        }
        else if (pending.retry) {
            EntitySpawnData retry = data.retryLog();
            if (retry != null) Queue.queueEntitySpawnLog(pending.user, retry);
            else {
                EntitySpawnTracking.clearTracking(data.getUuid());
                reportDropped("entity spawn log after repeated persistence failures", data.getUuid());
            }
        }
        else if (pending.confirm) {
            EntitySpawnTracking.confirmDatabaseIdentity(data.getUuid(), data.getLocation());
        }
        else {
            EntitySpawnTracking.clearTracking(data.getUuid());
        }
    }

    private static void reportDropped(String reason, UUID uuid) {
        ErrorReporter.report(new IllegalStateException("Dropped " + reason + ": " + uuid), ConfigHandler.EDITION_BRANCH.contains("-dev"));
    }
}
