package net.coreprotect.listener.entity;

import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.listener.block.BlockUtil;
import net.coreprotect.listener.player.SpawnEggUseListener;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;

public final class CreatureSpawnListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCreatureSpawn(CreatureSpawnEvent event) {
        LivingEntity entity = event.getEntity();
        World world = entity.getWorld();
        Config config = Config.getConfig(world);
        SpawnReason reason = event.getSpawnReason();
        if (reason == SpawnReason.BEEHIVE) {
            EntitySpawnTracking.handleLoad(entity);
        }
        boolean skipMobFarmSpawn = shouldSkipMobFarmSpawn(entity, reason, FarmControlConfig.active());
        if (!skipMobFarmSpawn && config.ENTITY_SPAWNS) {
            logEggSpawnIfApplicable(event, reason, config);
        }
        // Fix B12: lazy PDC origin seeding — do NOT write 28B PDC onto every natural/mob-farm spawn;
        // Queue.queueEntityInteraction lazily seeds origin on first interaction. Only seed explicitly
        // player-created / persistent spawns here.
        if (!skipMobFarmSpawn && config.PLAYER_INTERACTIONS && isPlayerRelevantSpawnReason(reason)) {
            EntitySpawnTracking.seedOrigin(entity);
        }

        if (event.getEntityType().equals(EntityType.ARMOR_STAND) && Config.getConfig(world).BLOCK_PLACE) {
            logArmorStandPlacement(event, world);
        }
    }

    private static void logEggSpawnIfApplicable(CreatureSpawnEvent event, SpawnReason reason, Config config) {
        LivingEntity entity = event.getEntity();
        String user = resolveEggSpawnUser(entity, reason, config);
        if (user != null && !EntitySpawnTracking.isTracked(entity)) {
            EntitySpawnTracking.track(entity);
            Queue.queueEntitySpawnLog(user, entity.getUniqueId(), event.getEntityType(), entity.getLocation());
        }
    }

    private static String resolveEggSpawnUser(LivingEntity entity, SpawnReason reason, Config config) {
        if (reason == SpawnReason.SPAWNER_EGG) {
            return SpawnEggUseListener.consumeUser(entity);
        }
        // Fix B8: dispensed spawn eggs must respect dispensers: false
        if (reason == SpawnReason.DISPENSE_EGG && config.DISPENSERS) {
            return "#dispenser";
        }
        return null;
    }

    private static void logArmorStandPlacement(CreatureSpawnEvent event, World world) {
        Location location = event.getEntity().getLocation();
        String key = world.getName() + "-" + location.getBlockX() + "-" + location.getBlockY() + "-" + location.getBlockZ();
        long nowMillis = System.currentTimeMillis();
        for (Map.Entry<String, Object[]> pair : ConfigHandler.entityBlockMapper.entrySet()) {
            String name = pair.getKey();
            Object[] data = pair.getValue();
            if (!isValidArmorStandData(data)) {
                continue;
            }
            if (isExpiredPlacementEntry(((Number) data[0]).longValue(), nowMillis)) {
                ConfigHandler.entityBlockMapper.remove(name, data);
                continue;
            }
            if (matchesArmorStandPlacement(data, key, event.getEntityType())) {
                if (ConfigHandler.entityBlockMapper.remove(name, data)) {
                    Block gravityLocation = BlockUtil.gravityScan(location, Material.ARMOR_STAND, name);
                    Material itemType = ((ItemStack) data[3]).getType();
                    int yaw = (int) event.getEntity().getLocation().getYaw();
                    Queue.queueBlockPlace(name, gravityLocation.getState(), location.getBlock().getType(), location.getBlock().getState(), itemType, yaw, 1, null);
                }
                break;
            }
        }
    }

    private static boolean isValidArmorStandData(Object[] data) {
        return data != null && data.length >= 4 && data[0] instanceof Number && data[3] instanceof ItemStack;
    }

    private static boolean isExpiredPlacementEntry(long recordedAt, long nowMillis) {
        long ageMillis = recordedAt > 100_000_000_000L
                ? (nowMillis - recordedAt)
                : ((nowMillis / 1000L - recordedAt) * 1000L);
        return ageMillis > 5_000L;
    }

    private static boolean matchesArmorStandPlacement(Object[] data, String key, EntityType entityType) {
        return (key.equals(data[1]) || key.equals(data[2]))
                && EntityUtils.getEntityMaterial(entityType) == ((ItemStack) data[3]).getType();
    }

    public static boolean shouldSkipMobFarmSpawn(LivingEntity entity, SpawnReason reason, FarmControlConfig farmConfig) {
        if (entity == null || farmConfig == null || farmConfig.isMobFarmSpawns()) {
            return false;
        }
        if (!isMobFarmSpawnReason(reason)) {
            return false;
        }
        return !FarmControlEngine.isProtectedEntity(entity, farmConfig);
    }

    public static boolean isMobFarmSpawnReason(SpawnReason reason) {
        return reason != null && isMobFarmSpawnReasonName(reason.name());
    }

    public static boolean isMobFarmSpawnReasonName(String reasonName) {
        if (reasonName == null || reasonName.isEmpty()) {
            return false;
        }
        switch (reasonName) {
            case "NETHER_PORTAL":
            case "SPAWNER":
            case "TRIAL_SPAWNER":
            case "VILLAGE_DEFENSE":
            case "RAID":
            case "SLIME_SPLIT":
            case "DROWNED":
            case "REINFORCEMENTS":
                return true;
            default:
                return false;
        }
    }

    static boolean isPlayerRelevantSpawnReason(SpawnReason reason) {
        if (reason == null) {
            return false;
        }
        switch (reason.name()) {
            case "SPAWNER_EGG":
            case "DISPENSE_EGG":
            case "BREEDING":
            case "BUILD_SNOWMAN":
            case "BUILD_IRONGOLEM":
            case "BUILD_COPPERGOLEM":
            case "BUILD_WITHER":
            case "CURED":
            case "SHOULDER_ENTITY":
            case "BUCKET":
            case "CUSTOM":
                return true;
            default:
                return false;
        }
    }

}
