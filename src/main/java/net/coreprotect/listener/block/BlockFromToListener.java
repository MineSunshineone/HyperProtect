package net.coreprotect.listener.block;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;

public final class BlockFromToListener extends Queue implements Listener {

    private record LiquidAttribution(String actor, long originTimestamp) {
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockFromTo(BlockFromToEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getBlock();
        Material type = block.getType();
        BlockData blockData = block.getBlockData();
        if (blockData instanceof Waterlogged waterlogged && waterlogged.isWaterlogged()) {
            type = Material.WATER;
            blockData = type.createBlockData();
        }

        World world = block.getWorld();
        Config config = Config.getConfig(world);
        if (isTrackedLiquidFlow(config, type)) {
            handleLiquidFlow(event, block, world, config, type, blockData);
        }
        else if (type == Material.DRAGON_EGG) {
            handleDragonEggFlow(event, block, world, config, type, blockData);
        }
    }

    private static boolean isTrackedLiquidFlow(Config config, Material type) {
        return (config.WATER_FLOW && type == Material.WATER) || (config.LAVA_FLOW && type == Material.LAVA);
    }

    private static void handleLiquidFlow(BlockFromToEvent event, Block block, World world, Config config, Material type, BlockData blockData) {
        Block toBlock = event.getToBlock();
        if (!WorldUtils.ownsBlock(world, toBlock.getX(), toBlock.getZ())) {
            return;
        }
        // Hot-path: inspect cheap target Material & lightweight dedup/farm-control BEFORE calling toBlock.getState() or getAsString()!
        Material toType = toBlock.getType();
        boolean targetIsAir = BlockUtils.isAir(toType);
        LiquidAttribution attribution = resolveFlowAttribution(config, world, block, type);

        if (shouldSuppressLiquidFlow(config, world, toBlock, type, toType, targetIsAir, attribution)) {
            // Still propagate degraded source so downstream cobble generators see #water/#lava
            CacheHandler.propagateBlockSource(world, toBlock.getX(), toBlock.getY(), toBlock.getZ(), attribution.actor(), type, attribution.originTimestamp());
            return;
        }

        updateFlowLevel(world, block, toBlock, type, blockData);

        BlockState before = toBlock.getState();
        BlockState toBlockState = processCustomReplacedBlock(config, toBlock, toType, targetIsAir, before, attribution.actor());
        recordLiquidFlowOutcome(toBlock, before, toBlockState, type, blockData, attribution);
    }

    private static LiquidAttribution resolveFlowAttribution(Config config, World world, Block block, Material type) {
        String actor = (type == Material.WATER) ? "#water" : "#lava";
        if (!config.LIQUID_TRACKING) {
            return new LiquidAttribution(actor, 0L);
        }
        long maxAgeMillis = FarmControlConfig.active().getLiquidTrackingMaxAgeMillis();
        CacheHandler.BlockSourceEntry src = CacheHandler.getBlockSourceEntry(world, block.getX(), block.getY(), block.getZ());
        actor = resolveLiquidActor(src, type, System.currentTimeMillis(), maxAgeMillis);
        long originTimestamp = (src != null && actor.equals(src.actor())) ? src.originTimestampMillis() : 0L;
        return new LiquidAttribution(actor, originTimestamp);
    }

    private static boolean shouldSuppressLiquidFlow(Config config, World world, Block toBlock, Material type, Material toType, boolean targetIsAir, LiquidAttribution attribution) {
        String actor = attribution.actor();
        if (!actor.startsWith("#")) {
            return false;
        }
        // Fix B6: evaluate lightweight FarmControlEngine POINT rule for BOTH air & non-air target blocks
        // BEFORE allocating BlockState snapshots or BlockData strings!
        Material checkMaterial = targetIsAir ? type : toType;
        String customBlockId = targetIsAir ? null : CraftEngineBridge.getCustomBlockStateString(toBlock);
        if (FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, actor, world.getName(),
                toBlock.getX(), toBlock.getY(), toBlock.getZ(), checkMaterial, customBlockId, null) != FarmControlEngine.Decision.ALLOW) {
            return true;
        }
        if (!config.DUPLICATE_SUPPRESSION || !targetIsAir) {
            return false;
        }
        return isDuplicateLiquidSpread(world, toBlock, type);
    }

    private static boolean isDuplicateLiquidSpread(World world, Block toBlock, Material type) {
        String cacheId = toBlock.getX() + "." + toBlock.getY() + "." + toBlock.getZ() + "." + WorldUtils.getWorldId(world.getName());
        int timestamp = (int) (System.currentTimeMillis() / 1000L);
        Object[] cacheData = CacheHandler.spreadCache.get(cacheId);
        CacheHandler.spreadCache.put(cacheId, new Object[] { timestamp, type });
        return cacheData != null && cacheData[1] == type;
    }

    private static void updateFlowLevel(World world, Block block, Block toBlock, Material type, BlockData blockData) {
        if (blockData instanceof Levelled levelled) {
            int spread = type == Material.LAVA && !BukkitAdapter.ADAPTER.isUltraWarm(world) ? 2 : 1;
            levelled.setLevel(flowLevel(levelled.getLevel(), toBlock.getY() < block.getY(), spread));
        }
    }

    private static BlockState processCustomReplacedBlock(Config config, Block toBlock, Material toType, boolean targetIsAir, BlockState before, String actor) {
        if (targetIsAir) {
            return null;
        }
        String customReplacedState = CraftEngineBridge.getCustomBlockStateString(toBlock);
        if (customReplacedState == null) {
            return before;
        }
        if (config.CONTAINER_TRANSACTIONS) {
            ItemStack[] customStorage = CraftEngineBridge.getCustomBlockStorageContents(toBlock);
            if (customStorage != null) {
                InventoryChangeListener.queueContainerBreak(actor, toBlock.getLocation(), toType, customStorage);
            }
        }
        Queue.queueBlockBreak(actor, before, null, customReplacedState, 0);
        return null;
    }

    private static void recordLiquidFlowOutcome(Block toBlock, BlockState before, BlockState toBlockState, Material type, BlockData blockData, LiquidAttribution attribution) {
        String actor = attribution.actor();
        long originTimestamp = attribution.originTimestamp();
        if (toBlockState != null && before.getBlockData() instanceof Waterlogged waterloggedBefore) {
            boolean wasWaterlogged = waterloggedBefore.isWaterlogged();
            String flowData = blockData.getAsString();
            var owner = CoreProtectRuntime.active().caches();
            Scheduler.runTask(CoreProtect.getInstance(), () -> {
                if (owner == CoreProtectRuntime.active().caches() && owner.isWorldActive(before.getWorld())) {
                    applyDeferredWaterlogFlow(toBlock, before, type, wasWaterlogged, flowData, actor, originTimestamp);
                }
            }, before.getLocation());
            return;
        }
        queueFlow(actor, before, toBlockState, type, blockData.getAsString(), originTimestamp);
    }

    private static void applyDeferredWaterlogFlow(Block toBlock, BlockState before, Material liquid, boolean wasWaterlogged, String flowData, String user, long propagatedOrigin) {
        BlockData after = toBlock.getBlockData();
        if (after.getMaterial() == liquid) {
            queueFlow(user, before, before, liquid, after.getAsString(), propagatedOrigin);
        }
        else if (liquid == Material.WATER && !wasWaterlogged && after.getMaterial() == before.getType()
                && after instanceof Waterlogged waterloggedAfter && waterloggedAfter.isWaterlogged()) {
            queueFlow(user, before, null, liquid, flowData, propagatedOrigin);
        }
    }

    private static void handleDragonEggFlow(BlockFromToEvent event, Block block, World world, Config config, Material type, BlockData blockData) {
        String user = resolveDragonEggActor(block, type);
        if (config.BLOCK_BREAK) {
            Queue.queueBlockBreak(user, block.getState(), block.getType(), block.getBlockData().getAsString(), 0);
        }
        if (!config.BLOCK_PLACE) {
            return;
        }
        Block toBlock = event.getToBlock();
        if (!WorldUtils.ownsBlock(world, toBlock.getX(), toBlock.getZ())) {
            return;
        }
        BlockState toBlockState = toBlock.getState();
        if (config.BLOCK_MOVEMENT) {
            toBlockState = BlockUtil.gravityScan(toBlock.getLocation(), type, user).getState();
        }
        Queue.queueBlockPlace(user, toBlockState, block.getType(), toBlockState, type, -1, 0, blockData.getAsString());
    }

    private static String resolveDragonEggActor(Block block, Material type) {
        Location location = block.getLocation();
        int worldId = WorldUtils.getWorldId(location.getWorld().getName());
        String coordinates = location.getBlockX() + "." + location.getBlockY() + "." + location.getBlockZ() + "." + worldId + "." + type.name();
        Object[] data = CacheHandler.interactCache.get(coordinates);
        if (data == null || data[1] != Material.DRAGON_EGG) {
            return "#entity";
        }
        long delta = System.currentTimeMillis() - (long) data[0];
        String user = (delta >= 0 && delta <= 50) ? (String) data[2] : "#entity";
        CacheHandler.interactCache.remove(coordinates);
        return user;
    }

    static int flowLevel(int sourceLevel, boolean falling, int spread) {
        return falling ? 8 : Math.min(7, (sourceLevel & 7) + spread);
    }

    /**
     * Resolves liquid attribution respecting the non-renewable {@code originTimestamp} hard cap (B6).
     */
    public static String resolveLiquidActor(CacheHandler.BlockSourceEntry src, Material liquidType, long nowMillis, long maxAgeMillis) {
        String fallback = liquidType == Material.LAVA ? "#lava" : "#water";
        if (src == null || src.material() != liquidType || src.actor() == null || src.actor().isEmpty()) {
            return fallback;
        }
        if (src.actor().startsWith("#")) {
            return src.actor();
        }
        long ageMillis = nowMillis - src.originTimestampMillis();
        return (ageMillis >= 0L && ageMillis <= maxAgeMillis) ? src.actor() : fallback;
    }

    private static void queueFlow(String user, BlockState target, BlockState replaced, Material liquid, String data, long originTimestamp) {
        CacheHandler.propagateBlockSource(target.getWorld(), target.getX(), target.getY(), target.getZ(), user, liquid, originTimestamp);
        Queue.queueBlockPlace(user, target, liquid, replaced, liquid, -1, 0, data);
    }
}
