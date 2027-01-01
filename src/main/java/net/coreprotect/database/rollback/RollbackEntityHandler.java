package net.coreprotect.database.rollback;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.Util;

public class RollbackEntityHandler {

    /**
     * Processes an entity-related rollback operation.
     *
     * @param bukkitWorld
     *            The world the entity change belongs to
     * @param rowTypeRaw
     *            The raw type value
     * @param rowData
     *            The data value
     * @param rowAction
     *            The action value
     * @param rowRolledBack
     *            Whether the entity was already rolled back
     * @param rowX
     *            The X coordinate
     * @param rowY
     *            The Y coordinate
     * @param rowZ
     *            The Z coordinate
     * @param rowWorldId
     *            The world ID
     * @param rowUser
     *            The username associated with this entity change
     * @return The number of entities affected (1 if successful, 0 otherwise)
     */
    public static int processEntity(World bukkitWorld, int oldTypeRaw, int rowTypeRaw, int rowData, int rowAction, int rowRolledBack, int rowX, int rowY, int rowZ, int rowWorldId, String rowUser) {
        return processEntity(bukkitWorld, oldTypeRaw, rowTypeRaw, rowData, rowAction, rowRolledBack, rowX, rowY, rowZ, rowWorldId, rowUser, null, null);
    }

    static int processEntity(World bukkitWorld, int oldTypeRaw, int rowTypeRaw, int rowData, int rowAction, int rowRolledBack, int rowX, int rowY, int rowZ, int rowWorldId, String rowUser,
            BooleanSupplier canRemove, Consumer<CompletableFuture<Boolean>> pendingRemoval) {
        if (rowAction != LookupActions.ENTITY_KILL) {
            return 0;
        }
        try {
            if (rowTypeRaw > 0) {
                Block block = loadTargetBlock(bukkitWorld, rowX, rowY, rowZ);
                return queueEntityKillRollbackSpawn(block, rowTypeRaw, rowData, rowRolledBack, rowUser);
            }
            return removeRestoredKillEntity(bukkitWorld, oldTypeRaw, rowRolledBack, rowX, rowY, rowZ, rowWorldId, canRemove, pendingRemoval);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return 0;
        }
    }

    private static Block loadTargetBlock(World bukkitWorld, int rowX, int rowY, int rowZ) {
        Block block = bukkitWorld.getBlockAt(rowX, rowY, rowZ);
        if (!bukkitWorld.isChunkLoaded(rowX >> 4, rowZ >> 4)) {
            bukkitWorld.getChunkAt(rowX >> 4, rowZ >> 4);
        }
        return block;
    }

    private static int queueEntityKillRollbackSpawn(Block block, int rowTypeRaw, int rowData, int rowRolledBack, String rowUser) {
        if (rowRolledBack != 0) {
            return 0;
        }
        EntityType entityType = EntityUtils.getEntityType(rowTypeRaw, null);
        if (entityType == null || entityType == EntityType.UNKNOWN) {
            return 0;
        }
        RollbackUtil.queueStoredEntitySpawn(rowUser, block.getState(), rowTypeRaw, rowData);
        return 1;
    }

    private static int removeRestoredKillEntity(World bukkitWorld, int oldTypeRaw, int rowRolledBack, int rowX, int rowY, int rowZ, int rowWorldId,
            BooleanSupplier canRemove, Consumer<CompletableFuture<Boolean>> pendingRemoval) {
        if (rowRolledBack != 1) {
            loadTargetBlock(bukkitWorld, rowX, rowY, rowZ);
            return 0;
        }

        Object[] cachedEntity = getCachedEntity(rowX, rowY, rowZ, rowWorldId, oldTypeRaw);
        int entityId = getCachedEntityId(cachedEntity);
        UUID entityUuid = getCachedEntityUuid(cachedEntity);
        EntityType targetType = getCachedEntityType(cachedEntity, oldTypeRaw);
        int removed = removeCachedEntity(entityUuid, targetType, canRemove, pendingRemoval);
        if (removed >= 0) {
            return removed;
        }

        Block block = loadTargetBlock(bukkitWorld, rowX, rowY, rowZ);
        return removeScannedEntity(block, entityId, targetType, rowX, rowY, rowZ) ? 1 : 0;
    }

    private static EntityType getCachedEntityType(Object[] cachedEntity, int oldTypeRaw) {
        if (cachedEntity != null && cachedEntity.length > 3 && cachedEntity[3] instanceof EntityType) {
            return (EntityType) cachedEntity[3];
        }
        return EntityUtils.getEntityType(oldTypeRaw);
    }

    private static boolean removeScannedEntity(Block block, int entityId, EntityType targetType, int rowX, int rowY, int rowZ) {
        int xmin = Util.clampCoordinate((long) rowX - 5);
        int xmax = Util.clampCoordinate((long) rowX + 5);
        int ymin = Util.clampCoordinate((long) rowY - 1);
        int ymax = Util.clampCoordinate((long) rowY + 1);
        int zmin = Util.clampCoordinate((long) rowZ - 5);
        int zmax = Util.clampCoordinate((long) rowZ + 5);

        boolean removed = removeMatchingEntity(Arrays.asList(block.getChunk().getEntities()), entityId, targetType, xmin, xmax, ymin, ymax, zmin, zmax, true);
        if (!removed && entityId > -1 && !ConfigHandler.isFolia) {
            // On non-Folia, keep world-wide fallback for moved entities.
            removed = removeMatchingEntity(block.getWorld().getEntities(), entityId, targetType, xmin, xmax, ymin, ymax, zmin, zmax, false);
        }
        return removed;
    }

    private static int getCachedEntityId(Object[] cachedEntity) {
        if (cachedEntity != null && cachedEntity.length > 1 && cachedEntity[1] instanceof Integer) {
            return (Integer) cachedEntity[1];
        }
        return -1;
    }

    private static UUID getCachedEntityUuid(Object[] cachedEntity) {
        if (cachedEntity != null && cachedEntity.length > 2 && cachedEntity[2] instanceof UUID) {
            return (UUID) cachedEntity[2];
        }
        return null;
    }

    private static Object[] getCachedEntity(int rowX, int rowY, int rowZ, int rowWorldId, int oldTypeRaw) {
        String prefix = rowX + "." + rowY + "." + rowZ + "." + rowWorldId + ".";
        Object[] cachedEntity = CacheHandler.entityCache.get(prefix + oldTypeRaw);
        if (cachedEntity != null) {
            return cachedEntity;
        }
        EntityType type = EntityUtils.getEntityType(oldTypeRaw, null);
        return type == null || type == EntityType.UNKNOWN ? null : CacheHandler.entityCache.get(prefix + type.name());
    }

    private static int removeCachedEntity(UUID uuid, EntityType targetType, BooleanSupplier canRemove, Consumer<CompletableFuture<Boolean>> pendingRemoval) {
        if (uuid == null) {
            return -1;
        }

        Entity entity = Bukkit.getEntity(uuid);
        if (entity == null || !entity.getType().equals(targetType)) {
            return -1;
        }
        if (ConfigHandler.isFolia && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(entity)) {
            if (pendingRemoval == null) {
                return PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), entity, () -> removeEntity(entity), null) ? 1 : -1;
            }
            CompletableFuture<Boolean> completion = new CompletableFuture<>();
            Runnable task = () -> {
                try {
                    if (completion.isDone() || !entity.isValid() || !canRemove.getAsBoolean()) {
                        completion.complete(false);
                        return;
                    }
                    removeEntity(entity);
                    completion.complete(true);
                }
                catch (Exception exception) {
                    completion.completeExceptionally(exception);
                }
            };
            if (!PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), entity, task, () -> completion.complete(false))) {
                completion.complete(false);
                return -1;
            }
            pendingRemoval.accept(completion);
            return 0;
        }

        removeEntity(entity);
        return 1;
    }

    private static boolean removeMatchingEntity(Iterable<? extends Entity> entities, int cachedEntityId, EntityType targetType, int xmin, int xmax, int ymin, int ymax, int zmin, int zmax, boolean useBounds) {
        for (Entity entity : entities) {
            if (cachedEntityId > -1) {
                if (entity.getEntityId() == cachedEntityId && entity.getType().equals(targetType)) {
                    removeEntity(entity);
                    return true;
                }
                continue;
            }

            if (!entity.getType().equals(targetType)) {
                continue;
            }
            if (useBounds && !isWithinBounds(entity.getLocation(), xmin, xmax, ymin, ymax, zmin, zmax)) {
                continue;
            }

            removeEntity(entity);
            return true;
        }
        return false;
    }

    private static void removeEntity(Entity entity) {
        if (EntitySpawnTracking.isTrackedOrPendingIdentity(entity)) {
            EntityInteractionListener.flushPendingInteractions(entity);
            Queue.queueEntitySpawnRemoved(entity);
            EntitySpawnTracking.clearTracking(entity.getUniqueId());
            EntitySpawnTracking.removeWithoutRemovalLog(entity);
        }
        else {
            entity.remove();
        }
    }

    private static boolean isWithinBounds(Location location, int xmin, int xmax, int ymin, int ymax, int zmin, int zmax) {
        int entityX = location.getBlockX();
        int entityY = location.getBlockY();
        int entityZ = location.getBlockZ();
        return entityX >= xmin && entityX <= xmax && entityY >= ymin && entityY <= ymax && entityZ >= zmin && entityZ <= zmax;
    }

}
