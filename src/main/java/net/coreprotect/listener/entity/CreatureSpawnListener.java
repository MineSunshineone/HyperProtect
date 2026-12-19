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
        World world = event.getEntity().getWorld();
        Config config = Config.getConfig(world);
        SpawnReason reason = event.getSpawnReason();
        if (reason == SpawnReason.BEEHIVE) {
            EntitySpawnTracking.handleLoad(event.getEntity());
        }
        boolean skipMobFarmSpawn = shouldSkipMobFarmSpawn(event.getEntity(), reason, FarmControlConfig.active());
        if (!skipMobFarmSpawn && config.ENTITY_SPAWNS) {
            String user = null;
            if (reason == SpawnReason.SPAWNER_EGG) {
                user = SpawnEggUseListener.consumeUser(event.getEntity());
            }
            else if (reason == SpawnReason.DISPENSE_EGG) {
                // Fix B8: dispensed spawn eggs must respect dispensers: false
                if (config.DISPENSERS) {
                    user = "#dispenser";
                }
            }

            if (user != null && !EntitySpawnTracking.isTracked(event.getEntity())) {
                EntitySpawnTracking.track(event.getEntity());
                Queue.queueEntitySpawnLog(user, event.getEntity().getUniqueId(), event.getEntityType(), event.getEntity().getLocation());
            }
        }
        // Fix B12: lazy PDC origin seeding — do NOT write 28B PDC onto every natural/mob-farm spawn;
        // Queue.queueEntityInteraction lazily seeds origin on first interaction. Only seed explicitly
        // player-created / persistent spawns here.
        if (!skipMobFarmSpawn && config.PLAYER_INTERACTIONS && isPlayerRelevantSpawnReason(reason)) {
            EntitySpawnTracking.seedOrigin(event.getEntity());
        }

        if (!event.getEntityType().equals(EntityType.ARMOR_STAND)) {
            return;
        }

        if (!Config.getConfig(world).BLOCK_PLACE) {
            return;
        }

        Location location = event.getEntity().getLocation();
        String key = world.getName() + "-" + location.getBlockX() + "-" + location.getBlockY() + "-" + location.getBlockZ();
        long nowMillis = System.currentTimeMillis();
        for (Map.Entry<String, Object[]> pair : ConfigHandler.entityBlockMapper.entrySet()) {
            String name = pair.getKey();
            Object[] data = pair.getValue();
            if (data == null || data.length < 4 || !(data[0] instanceof Number) || !(data[3] instanceof ItemStack)) {
                continue;
            }
            long recordedAt = ((Number) data[0]).longValue();
            long ageMillis = recordedAt > 100_000_000_000L
                    ? (nowMillis - recordedAt)
                    : ((nowMillis / 1000L - recordedAt) * 1000L);
            if (ageMillis > 5_000L) {
                ConfigHandler.entityBlockMapper.remove(name, data);
                continue;
            }
            if ((key.equals(data[1]) || key.equals(data[2]))
                    && EntityUtils.getEntityMaterial(event.getEntityType()) == ((ItemStack) data[3]).getType()) {
                if (ConfigHandler.entityBlockMapper.remove(name, data)) {
                    Block gravityLocation = BlockUtil.gravityScan(location, Material.ARMOR_STAND, name);
                    Queue.queueBlockPlace(name, gravityLocation.getState(), location.getBlock().getType(), location.getBlock().getState(), ((ItemStack) data[3]).getType(), (int) event.getEntity().getLocation().getYaw(), 1, null);
                }
                break;
            }
        }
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
