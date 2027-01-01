package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;

final class EntityCheckpoints {

    private final EntityTracker tracker;

    EntityCheckpoints(EntityTracker tracker) {
        this.tracker = tracker;
    }

    void queueLoadedLocationsForShutdown() {
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        for (Map.Entry<UUID, TrackedLocation> entry : tracker.trackedLocations.entrySet()) {
            try {
                UUID uuid = entry.getKey();
                if (!entry.getValue().isLoaded()) {
                    continue;
                }

                Entity entity = Bukkit.getEntity(uuid);
                if (entity == null) {
                    tracker.forget(uuid);
                    continue;
                }

                // Folia grants the shutdown thread entity ownership after region ticking stops.
                // Checkpoint owned entities directly: a newly scheduled task may never run during shutdown.
                if (ConfigHandler.isFolia && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(entity)) {
                    pending.add(scheduleCheckpoint(uuid, entity, entry.getValue()));
                }
                else {
                    checkpointLoadedEntity(uuid, entity);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }

        if (!pending.isEmpty()) {
            try {
                CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0])).get(30, TimeUnit.SECONDS);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
    }

    CompletableFuture<Void> scheduleCheckpoint(UUID uuid, Entity entity, TrackedLocation expected) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        Runnable retired = () -> {
            tracker.trackedLocations.remove(uuid, expected);
            completion.complete(null);
        };
        boolean scheduled = PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), entity, () -> {
            try {
                // A database acknowledgement can replace the position while we wait for region ownership.
                if (tracker.isCurrent()) checkpointLoadedEntity(uuid, entity);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
            finally {
                completion.complete(null);
            }
        }, retired);
        if (!scheduled) retired.run();
        return completion;
    }

    /**
     * Periodically checkpoints loaded tracked entities and queues a DB location update ONLY when an entity
     * has crossed a 16x16x16 section boundary (never flushing entity containers and never writing on 1-block jitter).
     * Replaces per-tick {@code EntityMoveListener} so Paper does not allocate EntityMoveEvent for every moving mob.
     */
    void checkpointTrackedEntitySections() {
        // On Folia, EntityMoveListener checkpoints on the owning region; never look up entities
        // or inspect their state from the cache worker.
        if (ConfigHandler.isFolia || tracker.trackedLocations.isEmpty() || !ConfigHandler.serverRunning) {
            return;
        }
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }

        Scheduler.scheduleSyncDelayedTask(plugin, () -> {
            if (!tracker.isCurrent()) return;
            for (Map.Entry<UUID, TrackedLocation> entry : tracker.trackedLocations.entrySet()) {
                TrackedLocation tracked = entry.getValue();
                if (tracked == null || !tracked.isLoaded()) {
                    continue;
                }
                UUID uuid = entry.getKey();
                Entity entity = Bukkit.getEntity(uuid);
                if (entity == null || !entity.isValid()) {
                    continue;
                }
                checkpointLoadedEntitySection(uuid, entity);
            }
        }, 0);
    }

    private void checkpointLoadedEntitySection(UUID uuid, Entity entity) {
        Location location = entity.getLocation();
        if (location == null || location.getWorld() == null) {
            return;
        }
        long[] updateEpoch = { -1L };
        tracker.trackedLocations.computeIfPresent(uuid, (key, tracked) -> {
            if (!tracked.isLoaded() || tracked.matchesSection(location)) {
                return tracked;
            }
            long epoch = tracker.verificationEpoch.get();
            updateEpoch[0] = epoch;
            return TrackedLocation.from(location, true, -1L);
        });
        if (updateEpoch[0] >= 0L) {
            Queue.queueEntitySpawnLocation(uuid, location, updateEpoch[0]);
        }
    }

    private void checkpointLoadedEntity(UUID uuid, Entity entity) {
        InventoryChangeListener.flushEntityContainer(entity);
        Location location = entity.getLocation();
        long[] updateEpoch = { -1L };
        tracker.trackedLocations.computeIfPresent(uuid, (key, tracked) -> {
            long epoch = tracker.verificationEpoch.get();
            if (!tracked.isLoaded() || (tracked.matches(location) && tracked.isVerified(epoch))) {
                return tracked;
            }
            updateEpoch[0] = epoch;
            return TrackedLocation.from(location, true, -1L);
        });
        if (updateEpoch[0] >= 0L) {
            Queue.queueEntitySpawnLocation(uuid, location, updateEpoch[0]);
        }
    }
}
