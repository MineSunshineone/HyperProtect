package net.coreprotect.utility;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.entity.EntityInteractionOrigin;
import net.coreprotect.model.entity.EntitySpawnData;

import top.minesunshineone.hyperprotect.entity.EntityStateCodec;

public final class EntitySpawnTracking {

    private EntitySpawnTracking() {
        throw new IllegalStateException("Utility class");
    }

    public static long trackingSession() {
        return EntitySpawnSession.current();
    }

    public static boolean trySessionCommit(long session, BooleanSupplier action) {
        return EntitySpawnSession.tryCommit(session, action);
    }

    public static void applySessionCommit(long session, Runnable action) {
        EntitySpawnSession.applyCommit(session, action);
    }

    public static void clearSession() {
        EntitySpawnSession.active().reset();
    }

    private static EntityTracker tracker() {
        return EntitySpawnSession.active().tracker;
    }

    public static boolean isPlacedEntity(Entity entity) {
        return entity instanceof Boat || entity instanceof Minecart || isCushion(entity);
    }

    public static boolean isCushion(Entity entity) {
        return entity != null && entity.getType() != null && entity.getType().name().equals("CUSHION");
    }

    public static boolean isPlacedEntityType(EntityType type) {
        if (type == null) {
            return false;
        }

        Class<? extends Entity> entityClass = type.getEntityClass();
        return type.name().equals("CUSHION") || (entityClass != null && (Boat.class.isAssignableFrom(entityClass) || Minecart.class.isAssignableFrom(entityClass)));
    }

    public static Set<Integer> getPlacedEntityTypeIds() {
        Set<Integer> ids = new LinkedHashSet<>();
        for (EntityType type : EntityType.values()) {
            if (!isPlacedEntityType(type)) {
                continue;
            }

            String name = type.name().toLowerCase(Locale.ROOT);
            Integer id = ConfigHandler.entities.get(name);
            if (id == null) {
                id = ConfigHandler.entities.get("minecraft:" + name);
            }
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    public static boolean changesSection(Location from, Location to) {
        if (from == null || to == null || from.getWorld() == null || to.getWorld() == null) {
            return false;
        }
        if (!from.getWorld().getUID().equals(to.getWorld().getUID())) {
            return true;
        }
        return (from.getBlockX() >> 4) != (to.getBlockX() >> 4)
                || (from.getBlockY() >> 4) != (to.getBlockY() >> 4)
                || (from.getBlockZ() >> 4) != (to.getBlockZ() >> 4);
    }

    public static boolean isEligibleInteractionEntity(Entity entity) {
        return (entity instanceof LivingEntity && !(entity instanceof Player) && !(entity instanceof ArmorStand)) || isCushion(entity);
    }

    public static boolean isTracked(Entity entity) {
        return tracker().isTracked(entity);
    }

    public static boolean isTrackedOrPendingIdentity(Entity entity) {
        return tracker().isTrackedOrPendingIdentity(entity);
    }

    public static boolean isTrackedCachedOrMarked(Entity entity) {
        return tracker().isTrackedCachedOrMarked(entity);
    }

    public static void preserveHiveOccupant(Entity entity) {
        tracker().preserveHiveOccupant(entity);
    }

    public static boolean beginDatabaseIdentityPromotion(Entity entity) {
        return tracker().beginDatabaseIdentityPromotion(entity);
    }

    public static void cancelDatabaseIdentityPromotion(UUID uuid, Location location) {
        tracker().cancelDatabaseIdentityPromotion(uuid, location);
    }

    public static void track(Entity entity) {
        tracker().track(entity);
    }

    public static void seedOrigin(Entity entity) {
        tracker().seedOrigin(entity);
    }

    public static EntityInteractionOrigin getOrCreateInteractionOrigin(Entity entity) {
        return tracker().getOrCreateInteractionOrigin(entity);
    }

    public static void confirmDatabaseIdentity(UUID uuid, Location location) {
        tracker().confirmDatabaseIdentity(uuid, location);
    }

    public static void trackRevivedEntity(Entity entity, UUID previousUuid) {
        tracker().trackRevivedEntity(entity, previousUuid);
    }

    public static void handleTransformation(Entity source, List<Entity> replacements) {
        tracker().handleTransformation(source, replacements);
    }

    public static void handleLoad(Entity entity) {
        tracker().handleLoad(entity);
    }

    public static void handleUnload(Entity entity) {
        tracker().handleUnload(entity);
    }

    public static void handleTeleport(Entity entity, Location destination) {
        tracker().handleTeleport(entity, destination);
    }

    public static void handleSectionChange(Entity entity) {
        tracker().handleSectionChange(entity);
    }

    public static void handleSectionChange(Entity entity, Location location) {
        tracker().handleSectionChange(entity, location);
    }

    public static void checkpoint(Entity entity, Location location) {
        tracker().checkpoint(entity, location);
    }

    public static void initializeLoadedEntities() {
        tracker().initializeLoadedEntities();
    }

    public static LoadedEntityRadius findLoadedEntities(Location location, Integer[] radius, Set<UUID> databaseCandidates) throws Exception {
        return tracker().scanner.findLoadedEntities(location, radius, databaseCandidates);
    }

    static void scanFoliaChunks(World world, long[] chunks, Integer[] radius, Set<UUID> inside, long deadline) throws Exception {
        tracker().scanner.scanFoliaChunks(world, chunks, radius, inside, deadline);
    }

    public static Map<UUID, Location> findLoadedLocations(Collection<UUID> uuids) throws Exception {
        return tracker().scanner.findLoadedLocations(uuids);
    }

    public static Location getCachedLocation(UUID uuid) {
        return tracker().getCachedLocation(uuid);
    }

    public static void forget(UUID uuid) {
        tracker().forget(uuid);
    }

    public static void removeWithoutRemovalLog(Entity entity) {
        tracker().removeWithoutRemovalLog(entity);
    }

    public static boolean isCoreProtectRemoval(UUID uuid) {
        return tracker().isCoreProtectRemoval(uuid);
    }

    public static void clearTracking(UUID uuid) {
        tracker().clearTracking(uuid);
    }

    public static void recordRemoval(Entity entity) {
        tracker().recordRemoval(entity);
    }

    public static void queueLoadedLocationsForShutdown() {
        tracker().checkpoints.queueLoadedLocationsForShutdown();
    }

    public static void invalidateDatabaseVerification() {
        tracker().invalidateDatabaseVerification();
    }

    public static void reverifyDatabaseRow(UUID uuid, Location loggedLocation) {
        tracker().reverifyDatabaseRow(uuid, loggedLocation);
    }

    public static void verifyPendingDatabaseIdentity(UUID uuid, Location location) {
        tracker().verifyPendingDatabaseIdentity(uuid, location);
    }

    public static void confirmDatabaseIdentityMissing(UUID uuid) {
        tracker().confirmDatabaseIdentityMissing(uuid);
    }

    public static void confirmDatabaseIdentityMissing(UUID uuid, long epoch) {
        tracker().confirmDatabaseIdentityMissing(uuid, epoch);
    }

    public static boolean retryPendingDatabaseIdentityVerification(UUID uuid) {
        return tracker().retryPendingDatabaseIdentityVerification(uuid);
    }

    public static boolean retryPendingDatabaseIdentityVerification(UUID uuid, EntitySpawnData data) {
        return tracker().retryPendingDatabaseIdentityVerification(uuid, data);
    }

    public static void abandonDatabaseIdentityVerification(UUID uuid, long epoch) {
        tracker().abandonDatabaseIdentityVerification(uuid, epoch);
    }

    public static void confirmDatabaseVerification(UUID uuid, long epoch) {
        tracker().confirmDatabaseVerification(uuid, epoch);
    }

    public static void confirmDatabaseLocation(UUID uuid, Location location, long epoch) {
        tracker().confirmDatabaseLocation(uuid, location, epoch);
    }

    public static UUID currentTrackingUuid(UUID uuid) {
        return tracker().currentTrackingUuid(uuid);
    }

    public static void checkpointTrackedEntitySections() {
        tracker().checkpoints.checkpointTrackedEntitySections();
    }

    public static void clearWorld(UUID worldId) {
        EntitySpawnSession owner = EntitySpawnSession.active();
        synchronized (owner) {
            owner.tracker.clearWorld(worldId);
        }
    }

    static void cleanupExpiredEntries(long now) {
        tracker().cleanupExpiredEntries(now);
    }

    public static List<Object> serializeState(Entity entity) {
        return EntityStateCodec.serializeState(entity);
    }

    public static List<Object> serializeKillData(Entity entity) {
        return EntityStateCodec.serializeKillData(entity);
    }

    public static EntityType resolveSpawnType(int typeId, List<?> state) {
        return EntityStateCodec.resolveSpawnType(typeId, state);
    }

    public static EntityType resolveKillType(int typeId, List<?> data) {
        return EntityStateCodec.resolveKillType(typeId, data);
    }

    public static Location getKillRestoreLocation(World world, List<Object> data) {
        return EntityStateCodec.getKillRestoreLocation(world, data);
    }

    public static void restoreKillState(Entity entity, List<Object> data) {
        EntityStateCodec.restoreKillState(entity, data);
    }

    public static ItemStack[] deserializeInventoryState(List<Object> state) {
        return EntityStateCodec.deserializeInventoryState(state);
    }

    public static void restoreState(Entity entity, List<Object> state) {
        EntityStateCodec.restoreState(entity, state);
    }

    public static final class LoadedEntityRadius {

        private final Set<UUID> inside;
        private final Set<UUID> loadedCandidates;

        LoadedEntityRadius(Set<UUID> inside, Set<UUID> loadedCandidates) {
            this.inside = inside;
            this.loadedCandidates = loadedCandidates;
        }

        public Set<UUID> getInside() {
            return inside;
        }

        public Set<UUID> getLoadedCandidates() {
            return loadedCandidates;
        }
    }
}
