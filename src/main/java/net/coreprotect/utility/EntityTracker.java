package net.coreprotect.utility;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.persistence.PersistentDataType;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.rollback.EntityRollbackState;
import net.coreprotect.listener.entity.VehicleDestroyListener;
import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.model.entity.EntityInteractionOrigin;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.Scheduler;

/** One tracking generation. Delayed work keeps this instance rather than re-resolving mutable maps. */
final class EntityTracker {
    private static final int ORIGIN_SEED_SIZE = Integer.BYTES + Double.BYTES * 3;
    private static final long PENDING_CLEAR_TTL_MILLIS = 300_000L;
    private static final long CLEANUP_INTERVAL_MILLIS = 60_000L;

    final Map<UUID, TrackedLocation> trackedLocations = new ConcurrentHashMap<>();
    private final Map<UUID, PendingClear> pendingClear = new ConcurrentHashMap<>();
    private final Map<UUID, PendingIdentity> pendingIdentityConfirmations = new ConcurrentHashMap<>();
    private final Map<UUID, PendingIdentity> pendingIdentityVerifications = new ConcurrentHashMap<>();
    private final Map<UUID, PendingIdentityPromotion> pendingIdentityPromotions = new ConcurrentHashMap<>();
    private final Map<UUID, PendingTrackingMove> pendingTrackingMoves = new ConcurrentHashMap<>();
    private final Set<UUID> coreProtectRemovals = ConcurrentHashMap.newKeySet();
    final AtomicLong verificationEpoch;
    private final AtomicLong nextCleanup = new AtomicLong();

    final long session;
    final EntityRollbackState rollback;
    final LoadedEntityScanner scanner = new LoadedEntityScanner(this);
    final EntityCheckpoints checkpoints = new EntityCheckpoints(this);
    private volatile Keys keys;

    EntityTracker(long session, long epoch) {
        this.session = session;
        this.verificationEpoch = new AtomicLong(epoch);
        this.rollback = new EntityRollbackState(session);
    }

    boolean isCurrent() {
        return EntitySpawnSession.current() == session;
    }

    private record Keys(NamespacedKey tracking, NamespacedKey origin, NamespacedKey pending, NamespacedKey hive) {
        Keys(CoreProtect plugin) {
            this(new NamespacedKey(plugin, "spawn"), new NamespacedKey(plugin, "entity_origin"),
                    new NamespacedKey(plugin, "pending_entity_identity"), new NamespacedKey(plugin, "hive_entity_identity"));
        }
    }

    private Keys keys() {
        Keys current = keys;
        if (current == null) keys = current = new Keys(CoreProtect.getInstance());
        return current;
    }

    private static World worldOf(Location location) {
        try {
            return location == null ? null : location.getWorld();
        }
        catch (IllegalArgumentException unloadedWorld) {
            return null; // Bukkit Location holds a weak world reference.
        }
    }

    private static boolean activeLocation(Location location) {
        return CoreProtectRuntime.active().caches().isWorldActive(worldOf(location));
    }

    boolean isTracked(Entity entity) {
        return entity != null && entity.getPersistentDataContainer().has(keys().tracking(), PersistentDataType.BYTE);
    }

    boolean isTrackedOrPendingIdentity(Entity entity) {
        return entity != null && (isTracked(entity) || entity.getPersistentDataContainer().has(keys().pending(), PersistentDataType.BYTE));
    }

    boolean isTrackedCachedOrMarked(Entity entity) {
        return entity != null && (trackedLocations.containsKey(entity.getUniqueId()) || isTracked(entity));
    }

    void preserveHiveOccupant(Entity entity) {
        if (CoreProtect.getInstance() == null || !isTrackedOrPendingIdentity(entity)) {
            return;
        }
        NamespacedKey key = keys().hive();
        entity.getPersistentDataContainer().set(key, PersistentDataType.STRING, entity.getUniqueId().toString());
    }

    boolean beginDatabaseIdentityPromotion(Entity entity) {
        if (entity == null || CoreProtect.getInstance() == null || !CoreProtectRuntime.active().caches().isWorldActive(entity.getWorld())) {
            return false;
        }

        scheduleCleanup();
        UUID uuid = entity.getUniqueId();
        return runIdentityUpdate(uuid, false, () -> {
            boolean tracked = isTracked(entity);
            boolean pendingMarker = entity.getPersistentDataContainer().has(keys().pending(), PersistentDataType.BYTE);
            pendingIdentityPromotions.compute(uuid, (key, promotion) -> promotion == null
                    ? new PendingIdentityPromotion(entity.getWorld().getUID(), 1, !tracked && !pendingMarker)
                    : promotion.withCount(promotion.count + 1));
            try {
                if (!tracked && !pendingMarker) {
                    entity.getPersistentDataContainer().set(keys().pending(), PersistentDataType.BYTE, (byte) 1);
                }
            }
            catch (RuntimeException e) {
                cancelDatabaseIdentityPromotion(uuid, entity.getLocation());
                throw e;
            }
            return true;
        });
    }

    void cancelDatabaseIdentityPromotion(UUID uuid, Location location) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null || (location != null && !activeLocation(location))) {
            return;
        }

        PendingIdentityPromotion[] cancelled = new PendingIdentityPromotion[1];
        pendingIdentityPromotions.computeIfPresent(targetUuid, (key, promotion) -> {
            if (promotion.count > 1) return promotion.withCount(promotion.count - 1);
            cancelled[0] = promotion.withCount(0);
            return cancelled[0];
        });
        if (cancelled[0] != null) {
            clearPendingIdentityMarker(targetUuid, location, cancelled[0]);
            PendingClear request = pendingClear.get(targetUuid);
            if (request != null && request.reason == PendingClearReason.RECOVERY_MISSING) {
                long now = System.currentTimeMillis();
                if (request.expiry < now) {
                    expirePendingClear(targetUuid, request, now);
                }
                else {
                    schedulePendingClear(targetUuid, request);
                }
            }
        }
    }

    Location track(Entity entity) {
        Location location = entity.getLocation();
        if (!activeLocation(location)) return null;
        scheduleCleanup();
        UUID uuid = entity.getUniqueId();
        runIdentityUpdate(uuid, false, () -> {
            pendingIdentityConfirmations.remove(uuid);
            pendingIdentityVerifications.remove(uuid);
            pendingIdentityPromotions.remove(uuid);
            entity.getPersistentDataContainer().set(keys().tracking(), PersistentDataType.BYTE, (byte) 1);
            entity.getPersistentDataContainer().remove(keys().pending());
            entity.getPersistentDataContainer().remove(keys().origin());
            trackedLocations.compute(uuid, (key, previous) -> TrackedLocation.from(location, true, verificationEpoch.get()));
            return true;
        });
        return location;
    }

    void seedOrigin(Entity entity) {
        if (!EntitySpawnTracking.isEligibleInteractionEntity(entity) || isTracked(entity)) {
            return;
        }
        byte[] existingSeed = entity.getPersistentDataContainer().get(keys().origin(), PersistentDataType.BYTE_ARRAY);
        if (existingSeed != null && existingSeed.length == ORIGIN_SEED_SIZE) {
            return;
        }

        Location location = entity.getLocation();
        if (location.getWorld() == null) {
            return;
        }
        int worldId = WorldUtils.getWorldId(location.getWorld().getName());
        if (worldId < 0) {
            return;
        }
        ByteBuffer buffer = ByteBuffer.allocate(ORIGIN_SEED_SIZE);
        buffer.putInt(worldId);
        buffer.putDouble(location.getX());
        buffer.putDouble(location.getY());
        buffer.putDouble(location.getZ());
        entity.getPersistentDataContainer().set(keys().origin(), PersistentDataType.BYTE_ARRAY, buffer.array());
    }

    EntityInteractionOrigin getOrCreateInteractionOrigin(Entity entity) {
        if (entity == null) {
            return null;
        }
        seedOrigin(entity);
        byte[] data = entity.getPersistentDataContainer().get(keys().origin(), PersistentDataType.BYTE_ARRAY);
        if (data == null || data.length != ORIGIN_SEED_SIZE) {
            Location location = entity.getLocation();
            if (location.getWorld() == null) {
                return null;
            }
            int worldId = WorldUtils.getWorldId(location.getWorld().getName());
            return worldId < 0 ? null : new EntityInteractionOrigin(worldId, location.getX(), location.getY(), location.getZ());
        }

        ByteBuffer buffer = ByteBuffer.wrap(data);
        int worldId = buffer.getInt();
        double x = buffer.getDouble();
        double y = buffer.getDouble();
        double z = buffer.getDouble();
        return new EntityInteractionOrigin(worldId, x, y, z);
    }

    void confirmDatabaseIdentity(UUID uuid, Location location) {
        confirmDatabaseIdentity(uuid, location, null);
    }

    private void confirmDatabaseIdentity(UUID uuid, Location location, PendingIdentity expectedVerification) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null || !activeLocation(location)) {
            return;
        }

        scheduleCleanup();
        PendingIdentity confirmation = registerIdentityConfirmation(targetUuid, location, expectedVerification);
        if (confirmation == null) {
            return;
        }
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin != null && plugin.isEnabled()) {
            scheduleIdentityConfirmationTask(plugin, targetUuid, location, confirmation);
        }
    }

    private PendingIdentity registerIdentityConfirmation(UUID targetUuid, Location location, PendingIdentity expectedVerification) {
        long registrationEpoch = expectedVerification != null ? expectedVerification.epoch : verificationEpoch.get();
        PendingIdentity confirmation = new PendingIdentity(location, registrationEpoch, System.currentTimeMillis() + PENDING_CLEAR_TTL_MILLIS);
        boolean registered = runIdentityUpdate(targetUuid, true, () -> {
            if (expectedVerification != null && !pendingIdentityVerifications.remove(targetUuid, expectedVerification)) {
                return false;
            }
            pendingIdentityConfirmations.put(targetUuid, confirmation);
            if (expectedVerification == null) {
                pendingIdentityVerifications.remove(targetUuid);
            }
            pendingIdentityPromotions.remove(targetUuid);
            return true;
        });
        if (!registered) {
            if (expectedVerification != null) {
                pendingIdentityVerifications.remove(targetUuid, expectedVerification);
            }
            return null;
        }
        return confirmation;
    }

    private void scheduleIdentityConfirmationTask(CoreProtect plugin, UUID targetUuid, Location location, PendingIdentity confirmation) {
        try {
            Scheduler.runTask(plugin, () -> {
                if (!isCurrent() || !activeLocation(confirmation.location)) {
                    return;
                }
                Entity entity = Bukkit.getEntity(targetUuid);
                if (entity == null) {
                    return;
                }
                Runnable confirm = () -> applyIdentityConfirmation(entity, confirmation);
                if (ConfigHandler.isFolia && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(entity)) {
                    PaperAdapter.ADAPTER.executeEntityTask(plugin, entity, confirm, () -> {
                        // Entity retired before confirmation task ran
                    });
                }
                else {
                    confirm.run();
                }
            }, location);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    boolean trackRevivedEntity(Entity entity, UUID previousUuid) {
        Location location = track(entity);
        if (location == null) return false;
        Queue.queueEntitySpawnRevived(previousUuid, entity.getUniqueId(), location);
        return true;
    }

    void handleTransformation(Entity source, List<Entity> replacements) {
        if (replacements.isEmpty() || !isTrackedOrPendingIdentity(source)) {
            return;
        }

        EntityInteractionListener.flushPendingInteractions(source);
        UUID sourceUuid = source.getUniqueId();
        clearSecondaryReplacementMarkers(source, sourceUuid, replacements);

        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }
        scheduleTransformationCommit(plugin, source, sourceUuid, replacements.get(0));
    }

    private void clearSecondaryReplacementMarkers(Entity source, UUID sourceUuid, List<Entity> replacements) {
        for (Entity replacement : replacements) {
            if (replacement != source && !sourceUuid.equals(replacement.getUniqueId())) {
                replacement.getPersistentDataContainer().remove(keys().tracking());
                replacement.getPersistentDataContainer().remove(keys().pending());
                replacement.getPersistentDataContainer().remove(keys().origin());
            }
        }
    }

    private void scheduleTransformationCommit(CoreProtect plugin, Entity source, UUID sourceUuid, Entity primary) {
        Runnable confirm = () -> EntitySpawnSession.applyCommit(session, () -> {
            if (primary == source || !primary.isValid() || primary.isDead()) return;
            boolean revived = trackRevivedEntity(primary, sourceUuid);
            if (revived && !sourceUuid.equals(primary.getUniqueId())) clearTracking(sourceUuid);
        });
        try {
            if (ConfigHandler.isFolia) {
                PaperAdapter.ADAPTER.executeEntityTask(plugin, primary, confirm, null, 1L);
            }
            else {
                Scheduler.scheduleSyncDelayedTask(plugin, confirm, primary, 1);
            }
        }
        catch (RuntimeException e) {
            ErrorReporter.report(e);
        }
    }

    void handleLoad(Entity entity) {
        if (CoreProtect.getInstance() == null) return;
        if (clearPendingTracking(entity)) {
            consumeHiveIdentity(entity);
            return;
        }
        UUID hiveUuid = consumeHiveIdentity(entity);
        if (hiveUuid != null && isTrackedOrPendingIdentity(entity)) {
            rebindHiveIdentity(hiveUuid, entity);
        }
        PendingIdentity confirmation = pendingIdentityConfirmations.get(entity.getUniqueId());
        if (confirmation != null && !confirmation.isExpired(System.currentTimeMillis())) {
            applyIdentityConfirmation(entity, confirmation);
        }
        if (isTracked(entity)) {
            observe(entity, true);
        }
        else if (entity.getPersistentDataContainer().has(keys().pending(), PersistentDataType.BYTE)) {
            verifyPendingDatabaseIdentity(entity.getUniqueId(), entity.getLocation());
        }
    }

    void handleUnload(Entity entity) {
        if (clearPendingTracking(entity)) {
            return;
        }
        if (isTracked(entity)) {
            observe(entity, false);
        }
    }

    void handleTeleport(Entity entity, Location destination) {
        if (entity == null || !isTracked(entity)) {
            return;
        }
        observe(entity.getUniqueId(), destination, true);
    }

    void handleSectionChange(Entity entity) {
        if (entity == null) {
            return;
        }
        handleSectionChange(entity, entity.getLocation());
    }

    void handleSectionChange(Entity entity, Location location) {
        if (entity == null || location == null || !isTracked(entity)) {
            return;
        }
        UUID uuid = entity.getUniqueId();
        TrackedLocation previous = trackedLocations.get(uuid);
        if (previous != null && previous.matches(location)) {
            return;
        }
        observe(uuid, location, true);
    }

    void checkpoint(Entity entity, Location location) {
        if (entity != null && isTracked(entity)) {
            observe(entity.getUniqueId(), location, true);
        }
    }

    void initializeLoadedEntities() {
        if (ConfigHandler.isFolia) {
            return;
        }

        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                handleLoad(entity);
            }
        }
    }

    Location getCachedLocation(UUID uuid) {
        scheduleCleanup();
        TrackedLocation tracked = trackedLocations.get(uuid);
        if (tracked != null && tracked.isExpired(System.currentTimeMillis())) {
            trackedLocations.remove(uuid, tracked);
            return null;
        }
        return tracked == null ? null : tracked.getLocation();
    }

    void forget(UUID uuid) {
        if (uuid != null) {
            trackedLocations.remove(uuid);
        }
    }

    void removeWithoutRemovalLog(Entity entity) {
        UUID uuid = entity.getUniqueId();
        VehicleDestroyListener.cancelTntRemoval(entity);
        coreProtectRemovals.add(uuid);
        try {
            entity.remove();
        }
        finally {
            coreProtectRemovals.remove(uuid);
        }
    }

    boolean isCoreProtectRemoval(UUID uuid) {
        return coreProtectRemovals.contains(uuid);
    }

    void clearTracking(UUID uuid) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return;
        }
        scheduleCleanup();
        PendingClear request = installTerminalClear(targetUuid, true);
        schedulePendingClear(targetUuid, request);
    }

    void recordRemoval(Entity entity) {
        if (!isTrackedOrPendingIdentity(entity)) {
            return;
        }
        scheduleCleanup();
        UUID uuid = entity.getUniqueId();
        PendingClear request = installTerminalClear(uuid, false);
        if (request != null) {
            try {
                Queue.queueEntitySpawnRemoved(entity);
            }
            finally {
                schedulePendingClear(uuid, request);
            }
        }
    }

    private void schedulePendingClear(UUID uuid, PendingClear request) {
        Location location = getCachedLocation(uuid);
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            applyPendingClear(uuid, request, () -> forget(uuid), false);
            return;
        }

        try {
            Scheduler.runTask(CoreProtect.getInstance(), () -> {
                if (!isCurrent() || (location != null && !activeLocation(location))) {
                    return;
                }
                try {
                    Entity entity = Bukkit.getEntity(uuid);
                    if (entity == null) {
                        applyPendingClear(uuid, request, () -> forget(uuid), false);
                        return;
                    }

                    Runnable clear = () -> {
                        applyPendingClear(uuid, request, () -> {
                            entity.getPersistentDataContainer().remove(keys().tracking());
                            entity.getPersistentDataContainer().remove(keys().pending());
                            forget(uuid);
                        }, true);
                    };
                    if (ConfigHandler.isFolia && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(entity)) {
                        Runnable retired = () -> applyPendingClear(uuid, request, () -> forget(uuid), false);
                        if (!PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), entity, clear, retired)) {
                            retired.run();
                        }
                    }
                    else {
                        clear.run();
                    }
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }, location);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    void invalidateDatabaseVerification() {
        long epoch = verificationEpoch.incrementAndGet();
        long previousEpoch = epoch - 1L;
        for (UUID uuid : trackedLocations.keySet()) {
            Location[] location = new Location[1];
            boolean[] verify = new boolean[1];
            boolean[] current = new boolean[1];
            trackedLocations.computeIfPresent(uuid, (key, tracked) -> {
                if (epoch != verificationEpoch.get()) {
                    return tracked;
                }
                current[0] = true;
                if (tracked.isVerified(epoch)) {
                    return tracked;
                }
                verify[0] = tracked.isVerified(previousEpoch);
                if (verify[0]) {
                    return tracked.withPendingVerification(epoch);
                }
                location[0] = tracked.getLocation();
                return tracked.withVerifiedEpoch(-1L);
            });
            if (!current[0]) {
                continue;
            }
            if (verify[0]) {
                Queue.queueEntitySpawnUpdate(EntitySpawnData.verify(uuid, epoch));
            }
            else if (location[0] != null) {
                Queue.queueEntitySpawnLocation(uuid, location[0], epoch);
            }
        }
    }

    void reverifyDatabaseRow(UUID uuid, Location loggedLocation) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null || !activeLocation(loggedLocation)) {
            return;
        }

        runIdentityUpdate(targetUuid, true, () -> {
            long[] epoch = new long[1];
            Location[] verificationLocation = new Location[1];
            boolean[] verify = new boolean[1];
            trackedLocations.compute(targetUuid, (key, tracked) -> {
                epoch[0] = verificationEpoch.get();
                if (tracked == null) {
                    verificationLocation[0] = loggedLocation;
                    return TrackedLocation.from(loggedLocation, true, -1L);
                }
                verify[0] = tracked.isVerified(epoch[0]);
                if (verify[0]) {
                    return tracked.withPendingVerification(epoch[0]);
                }
                verificationLocation[0] = tracked.getLocation();
                return tracked.withVerifiedEpoch(-1L);
            });
            if (verify[0]) {
                Queue.queueEntitySpawnUpdate(EntitySpawnData.verify(targetUuid, epoch[0]));
            }
            else if (verificationLocation[0] != null) {
                Queue.queueEntitySpawnLocation(targetUuid, verificationLocation[0], epoch[0]);
            }
            return true;
        });
    }

    void verifyPendingDatabaseIdentity(UUID uuid, Location location) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null || !activeLocation(location)) {
            return;
        }

        scheduleCleanup();
        long now = System.currentTimeMillis();
        PendingIdentity verification = new PendingIdentity(location, verificationEpoch.get(), now + PENDING_CLEAR_TTL_MILLIS);
        PendingIdentity registered = pendingIdentityVerifications.compute(targetUuid, (key, current) -> current == null || current.expiry < now || current.epoch != verification.epoch ? verification : current);
        if (registered != verification) {
            return;
        }
        queuePendingDatabaseIdentityVerification(targetUuid, verification);
    }

    private void queuePendingDatabaseIdentityVerification(UUID uuid, PendingIdentity verification) {
        try {
            if (!Queue.queueEntitySpawnUpdate(EntitySpawnData.verify(uuid, verification.epoch))) {
                pendingIdentityVerifications.remove(uuid, verification);
            }
        }
        catch (RuntimeException exception) {
            pendingIdentityVerifications.remove(uuid, verification);
            throw exception;
        }
    }

    void confirmDatabaseIdentityMissing(UUID uuid) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return;
        }
        pendingIdentityVerifications.remove(targetUuid);
        clearTracking(targetUuid);
    }

    void confirmDatabaseIdentityMissing(UUID uuid, long epoch) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return;
        }
        scheduleCleanup();
        PendingClear request = installRecoveryClear(targetUuid, epoch);
        if (request != null) {
            schedulePendingClear(targetUuid, request);
        }
    }

    boolean retryPendingDatabaseIdentityVerification(UUID uuid) {
        return retryPendingDatabaseIdentityVerification(uuid, null);
    }

    boolean retryPendingDatabaseIdentityVerification(UUID uuid, EntitySpawnData data) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return false;
        }
        PendingIdentity verification = pendingIdentityVerifications.get(targetUuid);
        if (verification == null) {
            return false;
        }
        PendingIdentity retry = new PendingIdentity(verification.location, verificationEpoch.get(), System.currentTimeMillis() + PENDING_CLEAR_TTL_MILLIS);
        EntitySpawnData retryData = data == null ? EntitySpawnData.verify(targetUuid, retry.epoch) : data.retryVerification(targetUuid, retry.epoch);
        if (retryData == null) {
            return false;
        }
        if (!pendingIdentityVerifications.replace(targetUuid, verification, retry)) {
            return false;
        }
        try {
            if (!Queue.queueEntitySpawnUpdate(retryData)) {
                pendingIdentityVerifications.remove(targetUuid, retry);
                return false;
            }
        }
        catch (RuntimeException exception) {
            pendingIdentityVerifications.replace(targetUuid, retry, verification);
            throw exception;
        }
        return true;
    }

    void abandonDatabaseIdentityVerification(UUID uuid, long epoch) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return;
        }
        pendingClear.compute(targetUuid, (key, request) -> {
            pendingIdentityVerifications.computeIfPresent(targetUuid, (id, verification) -> verification.epoch == epoch ? null : verification);
            trackedLocations.computeIfPresent(targetUuid, (id, tracked) -> tracked.isPendingVerification(epoch) ? tracked.withVerifiedEpoch(-1L) : tracked);
            return request;
        });
    }

    void confirmDatabaseVerification(UUID uuid, long epoch) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null) {
            return;
        }
        runIdentityUpdate(targetUuid, true, () -> {
            boolean[] confirmed = new boolean[1];
            trackedLocations.computeIfPresent(targetUuid, (key, tracked) -> {
                if (epoch == verificationEpoch.get() && tracked.isPendingVerification(epoch)) {
                    confirmed[0] = true;
                    return tracked.withVerifiedEpoch(epoch);
                }
                return tracked;
            });
            return confirmed[0];
        });
        PendingIdentity verification = pendingIdentityVerifications.get(targetUuid);
        if (verification != null && verification.epoch == epoch) {
            confirmDatabaseIdentity(targetUuid, verification.location, verification);
        }
    }

    void confirmDatabaseLocation(UUID uuid, Location location, long epoch) {
        UUID targetUuid = currentTrackingUuid(uuid);
        if (targetUuid == null || !activeLocation(location)) {
            return;
        }
        Location[] retryLocation = new Location[1];
        runIdentityUpdate(targetUuid, true, () -> {
            boolean[] confirmed = new boolean[1];
            trackedLocations.computeIfPresent(targetUuid, (key, tracked) -> {
                if (epoch != verificationEpoch.get()) {
                    return tracked;
                }
                confirmed[0] = true;
                if (tracked.matches(location)) {
                    return tracked.withVerifiedEpoch(epoch);
                }
                retryLocation[0] = tracked.getLocation();
                return tracked.withVerifiedEpoch(-1L);
            });
            return confirmed[0];
        });
        if (retryLocation[0] != null) {
            Queue.queueEntitySpawnLocation(targetUuid, retryLocation[0], epoch);
        }
    }

    private UUID consumeHiveIdentity(Entity entity) {
        if (entity == null || CoreProtect.getInstance() == null) {
            return null;
        }
        NamespacedKey key = keys().hive();
        String rawUuid = entity.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (rawUuid == null) {
            return null;
        }
        entity.getPersistentDataContainer().remove(key);
        try {
            return UUID.fromString(rawUuid);
        }
        catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private void rebindHiveIdentity(UUID previousUuid, Entity current) {
        if (previousUuid == null || current == null) {
            return;
        }
        UUID currentUuid = current.getUniqueId();
        Location location = current.getLocation();
        if (previousUuid.equals(currentUuid) || !activeLocation(location)) {
            return;
        }

        scheduleCleanup();
        long now = System.currentTimeMillis();
        long retentionExpiry = now + TrackedLocation.UNLOADED_CACHE_RETENTION_MILLIS;
        boolean moved = runIdentityUpdate(currentUuid, true, () -> {
            transferHiveIdentityState(previousUuid, currentUuid, current, location, now, retentionExpiry);
            return true;
        });
        if (moved) {
            pendingClear.computeIfPresent(previousUuid, (key, request) -> request.reason == PendingClearReason.RECOVERY_MISSING ? null : request);
            Queue.queueEntitySpawnRevived(previousUuid, currentUuid, location);
        }
    }

    private void transferHiveIdentityState(UUID previousUuid, UUID currentUuid, Entity current, Location location, long now, long retentionExpiry) {
        TrackedLocation previousLocation = trackedLocations.remove(previousUuid);
        if (previousLocation != null || isTracked(current)) {
            trackedLocations.put(currentUuid, TrackedLocation.from(location, true, -1L));
        }
        PendingIdentity confirmation = pendingIdentityConfirmations.remove(previousUuid);
        if (confirmation != null && !confirmation.isExpired(now)) {
            pendingIdentityConfirmations.putIfAbsent(currentUuid, confirmation);
        }
        PendingIdentity verification = pendingIdentityVerifications.remove(previousUuid);
        if (verification != null && verification.expiry >= now) {
            pendingIdentityVerifications.putIfAbsent(currentUuid, verification);
        }
        PendingIdentityPromotion promotion = pendingIdentityPromotions.remove(previousUuid);
        if (promotion != null && promotion.expiry >= now) {
            pendingIdentityPromotions.putIfAbsent(currentUuid, promotion);
        }
        pendingTrackingMoves.put(previousUuid, new PendingTrackingMove(currentUuid, retentionExpiry));
    }

    UUID currentTrackingUuid(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        UUID current = uuid;
        long now = System.currentTimeMillis();
        Set<UUID> visited = null;
        while (true) {
            PendingTrackingMove move = pendingTrackingMoves.get(current);
            if (move == null) {
                return current;
            }
            if (move.expiry < now) {
                pendingTrackingMoves.remove(current, move);
                return current;
            }
            if (visited == null) {
                visited = new HashSet<>(4);
            }
            if (!visited.add(current)) {
                return current;
            }
            current = move.targetUuid;
        }
    }

    private void clearPendingIdentityMarker(UUID uuid, Location location, PendingIdentityPromotion promotion) {
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            pendingIdentityPromotions.remove(uuid, promotion);
            return;
        }

        try {
            Scheduler.runTask(plugin, () -> {
                if (location == null || activeLocation(location)) clearPendingIdentityMarker(plugin, uuid, promotion);
            }, location);
        }
        catch (Exception e) {
            pendingIdentityPromotions.remove(uuid, promotion);
            ErrorReporter.report(e);
        }
    }

    private void clearPendingIdentityMarker(CoreProtect plugin, UUID uuid, PendingIdentityPromotion promotion) {
        if (!isCurrent()) {
            return;
        }
        Runnable retired = () -> pendingIdentityPromotions.remove(uuid, promotion);
        try {
            Entity entity = Bukkit.getEntity(uuid);
            if (entity == null) {
                retired.run();
                return;
            }
            Runnable clear = () -> EntitySpawnSession.applyCommit(session, () -> {
                runIdentityUpdate(uuid, false, () -> {
                    if (!pendingIdentityPromotions.remove(uuid, promotion)) {
                        return false;
                    }
                    if (promotion.clearMarkerOnCancel
                            && !pendingIdentityConfirmations.containsKey(uuid)
                            && !pendingIdentityVerifications.containsKey(uuid)
                            && !isTracked(entity)) {
                        entity.getPersistentDataContainer().remove(keys().pending());
                    }
                    return true;
                });
            });
            if (ConfigHandler.isFolia && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(entity)) {
                if (!PaperAdapter.ADAPTER.executeEntityTask(plugin, entity, clear, retired)) {
                    retired.run();
                }
            }
            else {
                clear.run();
            }
        }
        catch (RuntimeException e) {
            retired.run();
            ErrorReporter.report(e);
        }
    }

    private void applyIdentityConfirmation(Entity entity, PendingIdentity confirmation) {
        UUID uuid = entity.getUniqueId();
        boolean[] reverify = new boolean[1];
        boolean applied = EntitySpawnSession.tryCommit(session, () -> runIdentityUpdate(uuid, true, () -> {
            if (!pendingIdentityConfirmations.remove(uuid, confirmation)) {
                return false;
            }

            long currentEpoch = verificationEpoch.get();
            if (confirmation.epoch != currentEpoch) {
                reverify[0] = !isTracked(entity) && entity.getPersistentDataContainer().has(keys().pending(), PersistentDataType.BYTE);
                return true;
            }

            pendingIdentityVerifications.remove(uuid);
            pendingIdentityPromotions.remove(uuid);
            entity.getPersistentDataContainer().set(keys().tracking(), PersistentDataType.BYTE, (byte) 1);
            entity.getPersistentDataContainer().remove(keys().pending());
            entity.getPersistentDataContainer().remove(keys().origin());
            Location location = entity.getLocation();
            boolean locationConfirmed = TrackedLocation.from(confirmation.location, true, currentEpoch).matches(location);
            trackedLocations.put(uuid, TrackedLocation.from(location, true, locationConfirmed ? currentEpoch : -1L));
            if (!locationConfirmed) {
                Queue.queueEntitySpawnLocation(uuid, location, currentEpoch);
            }
            return true;
        }));
        if (reverify[0]) {
            verifyPendingDatabaseIdentity(uuid, entity.getLocation());
            return;
        }
        if (!applied && isCurrent()) {
            pendingIdentityConfirmations.remove(uuid, confirmation);
        }
    }

    private boolean clearPendingTracking(Entity entity) {
        UUID uuid = entity.getUniqueId();
        while (true) {
            PendingClear request = pendingClear.get(uuid);
            if (request == null) {
                return false;
            }
            if (request.expiry < System.currentTimeMillis()) {
                expirePendingClear(uuid, request, System.currentTimeMillis());
                continue;
            }
            if (applyPendingClear(uuid, request, () -> {
                entity.getPersistentDataContainer().remove(keys().tracking());
                entity.getPersistentDataContainer().remove(keys().pending());
                forget(uuid);
            }, true)) {
                return true;
            }
            if (pendingClear.get(uuid) == request) {
                return false;
            }
        }
    }

    private PendingClear installTerminalClear(UUID uuid, boolean replaceExisting) {
        long now = System.currentTimeMillis();
        PendingClear request = new PendingClear(PendingClearReason.TERMINAL, now + PENDING_CLEAR_TTL_MILLIS);
        PendingClear installed = pendingClear.compute(uuid, (key, current) -> {
            if (!replaceExisting && current != null && current.reason == PendingClearReason.TERMINAL && current.expiry >= now) {
                return current;
            }
            pendingIdentityConfirmations.remove(uuid);
            pendingIdentityVerifications.remove(uuid);
            pendingIdentityPromotions.remove(uuid);
            return request;
        });
        return installed == request ? request : null;
    }

    private PendingClear installRecoveryClear(UUID uuid, long epoch) {
        PendingClear request = new PendingClear(PendingClearReason.RECOVERY_MISSING, System.currentTimeMillis() + PENDING_CLEAR_TTL_MILLIS);
        boolean[] installed = new boolean[1];
        pendingClear.compute(uuid, (key, current) -> {
            long now = System.currentTimeMillis();
            if (current != null && current.expiry < now) {
                current = null;
            }

            PendingIdentity confirmation = getPendingIdentityConfirmation(uuid, now);

            boolean[] pendingIdentity = new boolean[1];
            pendingIdentityVerifications.computeIfPresent(uuid, (verificationKey, verification) -> {
                if (verification.epoch != epoch) {
                    return verification;
                }
                pendingIdentity[0] = true;
                return null;
            });
            TrackedLocation tracked = trackedLocations.get(uuid);
            boolean unverified = tracked != null && epoch == verificationEpoch.get() && !tracked.isVerified(epoch);
            if ((!pendingIdentity[0] && !unverified) || confirmation != null) {
                return current;
            }
            if (current != null && current.reason == PendingClearReason.TERMINAL) {
                return current;
            }

            pendingIdentityConfirmations.remove(uuid);
            installed[0] = true;
            return request;
        });
        return installed[0] ? request : null;
    }

    private boolean runIdentityUpdate(UUID uuid, boolean supersedeRecovery, BooleanSupplier action) {
        boolean[] applied = new boolean[1];
        pendingClear.compute(uuid, (key, request) -> {
            if (request != null && request.expiry < System.currentTimeMillis()) {
                request = null;
            }
            if (request != null && request.reason == PendingClearReason.TERMINAL) {
                return request;
            }
            if (!action.getAsBoolean()) {
                return request;
            }
            applied[0] = true;
            return supersedeRecovery ? null : request;
        });
        return applied[0];
    }

    private boolean applyPendingClear(UUID uuid, PendingClear request, Runnable action, boolean completed) {
        boolean[] applied = new boolean[1];
        return EntitySpawnSession.tryCommit(session, () -> {
            pendingClear.compute(uuid, (key, current) -> {
                if (current != request) {
                    return current;
                }
                long now = System.currentTimeMillis();
                if (request.expiry < now) {
                    return null;
                }
                if (request.reason == PendingClearReason.RECOVERY_MISSING) {
                    PendingIdentityPromotion promotion = pendingIdentityPromotions.get(uuid);
                    if ((promotion != null && promotion.count > 0)
                            || getPendingIdentityConfirmation(uuid, now) != null
                            || pendingIdentityVerifications.containsKey(uuid)) {
                        return current;
                    }
                    if (promotion != null) {
                        pendingIdentityPromotions.remove(uuid, promotion);
                    }
                }
                action.run();
                applied[0] = true;
                return completed && request.reason == PendingClearReason.RECOVERY_MISSING ? null : current;
            });
            return applied[0];
        });
    }

    private PendingIdentity getPendingIdentityConfirmation(UUID uuid, long now) {
        PendingIdentity confirmation = pendingIdentityConfirmations.get(uuid);
        if (confirmation != null && confirmation.isExpired(now)) {
            pendingIdentityConfirmations.remove(uuid, confirmation);
            confirmation = pendingIdentityConfirmations.get(uuid);
        }
        return confirmation;
    }

    private void expirePendingClear(UUID uuid, PendingClear request, long now) {
        pendingClear.computeIfPresent(uuid, (key, current) -> current == request && current.expiry < now ? null : current);
    }

    private void observe(Entity entity, boolean loaded) {
        observe(entity.getUniqueId(), entity.getLocation(), loaded);
    }

    private void observe(UUID uuid, Location location, boolean loaded) {
        if (uuid == null || !activeLocation(location)) {
            return;
        }

        scheduleCleanup();
        long now = System.currentTimeMillis();
        long[] updateEpoch = { -1L };
        trackedLocations.compute(uuid, (key, previous) -> {
            long epoch = verificationEpoch.get();
            if (previous != null && previous.isExpired(now)) {
                previous = null;
            }

            boolean update = previous == null || !previous.matches(location) || (loaded && !previous.isLoaded() && !previous.isVerified(epoch));
            if (update) {
                updateEpoch[0] = epoch;
                return TrackedLocation.from(location, loaded, -1L);
            }
            return previous.withLoaded(loaded);
        });
        if (updateEpoch[0] >= 0L) {
            Queue.queueEntitySpawnLocation(uuid, location, updateEpoch[0]);
        }
    }

    void scheduleCleanup() {
        long now = System.currentTimeMillis();
        long scheduled = nextCleanup.get();
        if (now < scheduled || !nextCleanup.compareAndSet(scheduled, now + CLEANUP_INTERVAL_MILLIS)) {
            return;
        }

        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            nextCleanup.compareAndSet(now + CLEANUP_INTERVAL_MILLIS, 0L);
            return;
        }

        long next = now + CLEANUP_INTERVAL_MILLIS;
        try {
            Scheduler.runTaskAsynchronously(plugin, () -> cleanupExpiredEntries(System.currentTimeMillis()));
        }
        catch (Exception e) {
            nextCleanup.compareAndSet(next, 0L);
            ErrorReporter.report(e);
        }
    }

    void clearWorld(UUID worldId) {
        if (worldId == null) {
            return;
        }
        trackedLocations.values().removeIf(value -> worldId.equals(value.worldId));
        pendingIdentityConfirmations.values().removeIf(value -> value.inWorld(worldId));
        pendingIdentityVerifications.values().removeIf(value -> value.inWorld(worldId));
        pendingIdentityPromotions.values().removeIf(value -> worldId.equals(value.worldId));
    }

    void cleanupExpiredEntries(long now) {
        for (Map.Entry<UUID, PendingClear> entry : pendingClear.entrySet()) {
            expirePendingClear(entry.getKey(), entry.getValue(), now);
        }
        trackedLocations.values().removeIf(tracked -> tracked.isExpired(now));
        pendingIdentityConfirmations.values().removeIf(confirmation -> confirmation.isExpired(now));
        pendingIdentityVerifications.values().removeIf(value -> value.expiry < now);
        pendingIdentityPromotions.values().removeIf(value -> value.expiry < now);
        pendingTrackingMoves.values().removeIf(value -> value.expiry < now);
    }

    private static final class PendingIdentity {

        private final Location location;
        private final long expiry;
        private final long epoch;

        private PendingIdentity(Location location, long epoch, long expiry) {
            this.location = location.clone();
            this.expiry = expiry;
            this.epoch = epoch;
        }

        private boolean inWorld(UUID worldId) {
            World world = worldOf(location);
            return world == null || worldId.equals(world.getUID());
        }

        private boolean isExpired(long now) {
            return expiry < now;
        }
    }

    private static final class PendingIdentityPromotion {

        private final UUID worldId;
        private final int count;
        private final boolean clearMarkerOnCancel;
        private final long expiry;

        private PendingIdentityPromotion(UUID worldId, int count, boolean clearMarkerOnCancel) {
            this.worldId = worldId;
            this.count = count;
            this.clearMarkerOnCancel = clearMarkerOnCancel;
            this.expiry = System.currentTimeMillis() + PENDING_CLEAR_TTL_MILLIS;
        }

        private PendingIdentityPromotion withCount(int value) {
            return new PendingIdentityPromotion(worldId, value, clearMarkerOnCancel);
        }
    }

    private enum PendingClearReason {
        RECOVERY_MISSING,
        TERMINAL
    }

    private static final class PendingClear {

        private final PendingClearReason reason;
        private final long expiry;

        private PendingClear(PendingClearReason reason, long expiry) {
            this.reason = reason;
            this.expiry = expiry;
        }
    }

    private static final class PendingTrackingMove {

        private final UUID targetUuid;
        private final long expiry;

        private PendingTrackingMove(UUID targetUuid, long expiry) {
            this.targetUuid = targetUuid;
            this.expiry = expiry;
        }
    }
}
