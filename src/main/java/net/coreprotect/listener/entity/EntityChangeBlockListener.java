package net.coreprotect.listener.entity;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Boat;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Fox;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Rabbit;
import org.bukkit.entity.Ravager;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Silverfish;
import org.bukkit.entity.Turtle;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Vindicator;
import org.bukkit.entity.Wither;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.listener.block.BlockFadeListener;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;

public final class EntityChangeBlockListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityChangeBlock(EntityChangeBlockEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Entity entity = event.getEntity();
        Block block = event.getBlock();
        Material type = block.getType();
        Material newType = event.getTo();
        Config config = Config.getConfig(block.getWorld());
        if (handleSpecialEntityBlockChange(event, entity, block, type, newType, config)) {
            return;
        }

        String user = getBlockChangeActor(entity, type, newType);
        if (user == null || (!config.ENTITY_CHANGE && user.startsWith("#"))) {
            return;
        }
        if (isSuppressedPlayerBlockChange(event, entity, block, type, newType) || !isAllowedByFarmSwitches(entity, type, user)) {
            return;
        }

        String customBlockState = CraftEngineBridge.getCustomBlockStateString(block);
        if (!isAllowedByFarmEngine(entity, block, type, user, customBlockState)) {
            return;
        }

        BlockState before = block.getState();
        logChangedBlockContainers(entity, block, before, type, newType, user, customBlockState, config);
        queueEntityBlockMutation(event, block, before, type, newType, user, customBlockState, config);
    }

    private static boolean handleSpecialEntityBlockChange(EntityChangeBlockEvent event, Entity entity, Block block,
            Material type, Material newType, Config config) {
        if (entity instanceof Player player && BukkitAdapter.ADAPTER.isSuspiciousBlock(type)) {
            logBrushCompletion(player, block, block.getState(), newType, config);
            return true;
        }
        if (isFarmlandTrample(entity, type, newType, config)) {
            logTrample(EntityUtils.getBreakUser(entity, "#entity"), block, newType, config);
            return true;
        }
        if (BlockFadeListener.isBrittleIce(type) && handleBrittleIceChange(entity, block, type, newType, config)) {
            return true;
        }
        if (isIgnoredSameTypeChange(type, newType)) {
            return true;
        }
        // Falling blocks are governed by block-movement, never gated on entity-change
        if (entity instanceof FallingBlock fallingBlock) {
            handleFallingBlockChange(event, fallingBlock, block, newType, type, config);
            return true;
        }
        return false;
    }

    private static boolean isFarmlandTrample(Entity entity, Material type, Material newType, Config config) {
        return type == Material.FARMLAND && newType == Material.DIRT && (entity instanceof Player || config.ENTITY_CHANGE);
    }

    private static boolean handleBrittleIceChange(Entity entity, Block block, Material type, Material newType, Config config) {
        if (newType == type) {
            BlockFadeListener.recordBrittleIceActor(block, EntityUtils.getBreakUser(entity, "#entity"), entity instanceof Player);
            return true;
        }
        if (BlockUtils.isAir(newType)) {
            String directActor = config.ENTITY_CHANGE ? getBlockChangeActor(entity, type, newType) : null;
            if (directActor == null) {
                BlockFadeListener.recordBrittleIceActor(block, EntityUtils.getBreakUser(entity, "#entity"), entity instanceof Player);
                return true;
            }
            // Let the regular break path enforce farm and custom-block policies.
            // A directly attributed event owns this break even if a policy suppresses it.
            BlockFadeListener.markBrittleIceBreakLogged(block);
        }
        return false;
    }

    private static boolean isIgnoredSameTypeChange(Material type, Material newType) {
        return type == newType
                && (type == Material.REDSTONE_ORE || type.name().equals("DEEPSLATE_REDSTONE_ORE") || type.name().equals("BIG_DRIPLEAF"));
    }

    private static void handleFallingBlockChange(EntityChangeBlockEvent event, FallingBlock fallingBlock, Block block,
            Material newType, Material type, Config config) {
        if (!config.BLOCK_MOVEMENT) {
            CacheHandler.fallingBlockSpawnCache.remove(fallingBlock.getUniqueId().toString());
            return;
        }
        handleFallingBlock(event, fallingBlock, block, newType, type, config);
    }

    private static boolean isSuppressedPlayerBlockChange(EntityChangeBlockEvent event, Entity entity, Block block,
            Material type, Material newType) {
        if (!(entity instanceof Player)) {
            return false;
        }
        // Avoid double-logging turtle eggs already handled by PlayerInteractListener
        if (type == Material.TURTLE_EGG) {
            return true;
        }
        // Skip no-op state updates for player-triggered events
        return type == newType && block.getBlockData().equals(event.getBlockData());
    }

    private static boolean isAllowedByFarmSwitches(Entity entity, Material type, String user) {
        // Fix B7: fine-grained entity-change switches & zero-false-positive hotspot governance
        FarmControlConfig farmConfig = FarmControlConfig.active();
        if (entity instanceof Player && !farmConfig.isPlayerBlockModify() && !type.name().equals("POWDER_SNOW")) {
            return false;
        }
        if (entity instanceof Boat && !farmConfig.isBoatLilyPad()) {
            return false;
        }
        return farmConfig.isEntityChangeAllowed(user);
    }

    private static boolean isAllowedByFarmEngine(Entity entity, Block block, Material type, String user, String customBlockState) {
        World world = block.getWorld();
        if ("#wither".equals(user)) {
            return FarmControlEngine.active().evaluateBlockEvent(
                    FarmControlConfig.RuleId.WITHER_CAGE, user, world.getName(),
                    block.getX(), block.getY(), block.getZ(), type,
                    customBlockState, entity.getUniqueId()) == FarmControlEngine.Decision.ALLOW;
        }
        if ("#villager".equals(user) || "#sheep".equals(user) || "#fox".equals(user)) {
            return FarmControlEngine.active().evaluateBlockEvent(
                    FarmControlConfig.RuleId.MOB_FARMING, user, world.getName(),
                    block.getX(), block.getY(), block.getZ(), type,
                    customBlockState, null) == FarmControlEngine.Decision.ALLOW;
        }
        return true;
    }

    private static void logChangedBlockContainers(Entity entity, Block block, BlockState before,
            Material type, Material newType, String user, String customBlockState, Config config) {
        if (type == newType || !config.CONTAINER_TRANSACTIONS) {
            return;
        }
        if (entity instanceof Projectile && BukkitAdapter.ADAPTER.isDecoratedPot(type)) {
            Database.containerBreakCheck(user, type, block, null, before.getLocation());
        }
        if (customBlockState != null) {
            ItemStack[] customStorage = CraftEngineBridge.getCustomBlockStorageContents(block);
            if (customStorage != null) {
                InventoryChangeListener.queueContainerBreak(user, before.getLocation(), type, customStorage);
            }
        }
    }

    private static void queueEntityBlockMutation(EntityChangeBlockEvent event, Block block, BlockState before,
            Material type, Material newType, String user, String customBlockState, Config config) {
        if (BlockUtils.isAir(newType)) {
            if (config.BLOCK_BREAK) {
                if (customBlockState != null) {
                    Queue.queueBlockBreak(user, before, null, customBlockState, 0);
                }
                else {
                    Queue.queueBlockBreak(user, before, type, block.getBlockData().getAsString(), 0);
                }
            }
        }
        else if (config.BLOCK_PLACE) {
            String newBlockData = event.getBlockData().getAsString();
            if (customBlockState != null) {
                Queue.queueBlockBreak(user, before, null, customBlockState, 0);
                Queue.queueBlockPlace(user, before, type, null, newType, -1, 0, newBlockData);
            }
            else {
                Queue.queueBlockPlace(user, before, type, before, newType, -1, 0, newBlockData);
            }
        }
    }

    private static String getBlockChangeActor(Entity entity, Material type, Material newType) {
        if (entity instanceof Player) {
            return entity.getName();
        }
        String directActor = getDirectMobActor(entity);
        if (directActor != null) {
            return directActor;
        }
        if (entity instanceof Boat boat) {
            return getBoatActor(boat);
        }
        if (isFallbackBreakEntity(entity, type, newType)) {
            return EntityUtils.getBreakUser(entity, "#entity");
        }
        return null;
    }

    private static String getDirectMobActor(Entity entity) {
        String primary = getPrimaryMobActor(entity);
        return primary != null ? primary : getSecondaryMobActor(entity);
    }

    private static String getPrimaryMobActor(Entity entity) {
        if (entity instanceof Enderman) {
            return "#enderman";
        }
        if (entity instanceof EnderDragon) {
            return "#enderdragon";
        }
        if (entity instanceof Fox) {
            return "#fox";
        }
        if (entity instanceof Wither) {
            return "#wither";
        }
        if (entity instanceof Turtle) {
            return "#turtle";
        }
        return null;
    }

    private static String getSecondaryMobActor(Entity entity) {
        if (entity instanceof Ravager) {
            return "#ravager";
        }
        if (entity instanceof Zombie) {
            return "#zombie";
        }
        if (entity instanceof Vindicator) {
            return "#vindicator";
        }
        if (entity instanceof Silverfish) {
            return "#silverfish";
        }
        return null;
    }

    private static String getBoatActor(Boat boat) {
        for (Entity passenger : boat.getPassengers()) {
            if (passenger instanceof Player) {
                return passenger.getName();
            }
        }
        return "#boat";
    }

    private static boolean isFallbackBreakEntity(Entity entity, Material type, Material newType) {
        if (entity instanceof Projectile || entity instanceof Sheep || entity instanceof Rabbit || entity instanceof Villager) {
            return true;
        }
        return entity instanceof LivingEntity && (type.name().equals("POWDER_SNOW") || newType == Material.COBWEB);
    }

    private static void logTrample(String user, Block block, Material expected, Config config) {
        if (!config.BLOCK_BREAK && !config.BLOCK_PLACE) {
            return;
        }
        BlockState before = block.getState();
        Block above = block.getY() + 1 < block.getWorld().getMaxHeight() ? block.getRelative(BlockFace.UP) : null;
        BlockState crop = above != null && !BlockUtils.isAir(above.getType()) ? above.getState() : null;
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = block.getState();
            if (after.getType() == expected) {
                if (config.BLOCK_BREAK) {
                    if (crop != null && BlockUtils.isAir(above.getType())) {
                        Queue.queueBlockBreak(user, crop, crop.getType(), crop.getBlockData().getAsString(), 0);
                    }
                    Queue.queueBlockBreak(user, before, before.getType(), before.getBlockData().getAsString(), 0);
                }
                if (config.BLOCK_PLACE && !BlockUtils.isAir(expected)) {
                    Queue.queueBlockPlace(user, after, expected, null, null, -1, 0, after.getBlockData().getAsString());
                }
            }
        }, before.getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBrushItemDrop(BlockDropItemEvent event) {
        BlockState before = event.getBlockState();
        if (ConfigHandler.isPaper || !BukkitAdapter.ADAPTER.isSuspiciousBlock(before.getType())) {
            return;
        }
        Material expected = before.getType().name().equals("SUSPICIOUS_SAND") ? Material.SAND : Material.GRAVEL;
        logBrushCompletion(event.getPlayer(), event.getBlock(), before, expected, Config.getConfig(before.getWorld()));
    }

    private static void logBrushCompletion(Player player, Block block, BlockState before, Material expected, Config config) {
        if (!config.BLOCK_PLACE || (expected != Material.SAND && expected != Material.GRAVEL)) {
            return;
        }
        String user = player.getName();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = block.getState();
            if (after.getType() == expected) {
                Queue.queueBlockPlace(user, before, before.getType(), before, expected, -1, 0, after.getBlockData().getAsString());
            }
        }, before.getLocation());
    }

    private static void handleFallingBlock(EntityChangeBlockEvent event, FallingBlock fallingBlock, Block block, Material newType, Material type, Config config) {
        if (BlockUtils.isAir(newType)) {
            if (!config.BLOCK_BREAK) {
                return;
            }

            String user = lookupCachedUser(block.getWorld(), block.getX(), block.getY(), block.getZ(), type);
            if (user == null) {
                if (isTrackedFallingAttachment(type)) {
                    return;
                }
                user = "#gravity";
            }

            Queue.queueBlockBreak(user, block.getState(), type, block.getBlockData().getAsString(), 0);
            return;
        }

        Object[] originData = CacheHandler.fallingBlockSpawnCache.remove(fallingBlock.getUniqueId().toString());
        if (!config.BLOCK_PLACE) {
            return;
        }

        String user = "#gravity";
        if (originData != null && originData.length > 1 && originData[1] instanceof Location) {
            Location origin = (Location) originData[1];
            if (origin.getWorld() != null) {
                Object[] source = CacheHandler.getBlockSource(origin.getWorld(), origin.getBlockX(), origin.getBlockY(), origin.getBlockZ());
                String lookupUser = landingActor(source, newType);
                if (lookupUser != null) {
                    user = lookupUser;
                }
            }
        }

        BlockState before = block.getState();
        Queue.queueBlockPlace(user, before, type, before, newType, -1, 0, event.getBlockData().getAsString());
    }

    private static String landingActor(Object[] source, Material landed) {
        if (source == null || source.length < 3 || !(source[1] instanceof String actor) || !(source[2] instanceof Material original)) {
            return null;
        }
        if (original == landed || (isAnvil(original) && isAnvil(landed))) {
            return actor;
        }
        // A falling powder can harden on landing, but never into another colour.
        return landed.name().endsWith("_CONCRETE") && original.name().equals(landed.name() + "_POWDER") ? actor : null;
    }

    private static boolean isAnvil(Material type) {
        return type == Material.ANVIL || type == Material.CHIPPED_ANVIL || type == Material.DAMAGED_ANVIL;
    }

    private static String lookupCachedUser(World world, int x, int y, int z, Material expectedType) {
        Object[] data = CacheHandler.getBlockSource(world, x, y, z);
        if (data == null) {
            return null;
        }
        if (expectedType != null && data[2] instanceof Material) {
            Material cachedType = (Material) data[2];
            boolean sameAnvilFamily = Tag.ANVIL.isTagged(cachedType) && Tag.ANVIL.isTagged(expectedType);
            if (!cachedType.equals(expectedType) && !sameAnvilFamily) {
                return null;
            }
        }
        return (String) data[1];
    }

    private static boolean isTrackedFallingAttachment(Material type) {
        String name = type.name();
        return name.equals("POINTED_DRIPSTONE") || name.equals("SULFUR_SPIKE") || name.equals("ICICLE");
    }

}
