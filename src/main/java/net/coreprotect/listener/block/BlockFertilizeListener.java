package net.coreprotect.listener.block;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFertilizeEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.thread.CacheHandler;

public final class BlockFertilizeListener extends Queue implements Listener {

    // Monotonic claim window (250ms) absorbs Folia region jitter / GC pauses without degrading #dispenser into #bonemeal (B3)
    private static final long DISPENSER_CLAIM_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(250L);
    private static final long DISPENSER_CLAIM_FALLBACK_MILLIS = 250L;

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockFertilize(BlockFertilizeEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Block block = event.getBlock();
        Config config = Config.getConfig(block.getWorld());
        if (!config.BLOCK_PLACE) {
            return;
        }

        Material blockType = block.getType();
        Location location = block.getLocation();
        List<BlockState> blocks = event.getBlocks();
        if (shouldSkipGrowthLogging(config, blockType, location, blocks)) {
            return;
        }

        Player player = event.getPlayer();
        String user = resolveFertilizeActor(player, location);
        if (isAutomatedFertilizeBlocked(config, block, blockType, player, user)) {
            return;
        }

        for (BlockState newBlock : blocks) {
            Queue.queueBlockPlace(user, newBlock, newBlock.getType(), newBlock.getBlock().getState(), newBlock.getType(), -1, 0, newBlock.getBlockData().getAsString());
        }
    }

    private static boolean shouldSkipGrowthLogging(Config config, Material blockType, Location location, List<BlockState> blocks) {
        boolean singleBlockGrowth = blocks.size() == 1 && blocks.get(0).getLocation().equals(location);
        if (isMushroomGrowthBlock(blockType)) {
            return !config.MUSHROOM_GROWTH || singleBlockGrowth;
        }
        if (Tag.SAPLINGS.isTagged(blockType)) {
            return !config.TREE_GROWTH || singleBlockGrowth;
        }
        return isPropaguleTreeGrowth(blockType, blocks) && !config.TREE_GROWTH;
    }

    private static boolean isPropaguleTreeGrowth(Material blockType, List<BlockState> blocks) {
        return blockType == Material.AIR && blocks.size() > 1 && Tag.LOGS.isTagged(blocks.get(1).getType());
    }

    private static String resolveFertilizeActor(Player player, Location location) {
        if (player != null) {
            return player.getName();
        }
        String key = CacheHandler.locationKey(location);
        Object[] data = CacheHandler.redstoneCache.remove(key);
        if (data != null && isWithinDispenserClaimWindow(data, System.nanoTime(), System.currentTimeMillis())) {
            return (String) data[1];
        }
        return "#bonemeal";
    }

    private static boolean isAutomatedFertilizeBlocked(Config config, Block block, Material blockType, Player player, String user) {
        // Fix B3: respect both dispensers and dispenser-bonemeal toggles
        FarmControlConfig farmConfig = FarmControlConfig.active();
        if ("#dispenser".equals(user) && (!config.DISPENSERS || !farmConfig.isDispenserBonemeal())) {
            return true;
        }
        // Fix B3: route automated bonemeal growth through 8x8x8 micro-region pulse governance
        // (players with event.getPlayer() != null NEVER enter suppression).
        return player == null && FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.DISPENSER_BONEMEAL, user, block.getWorld(),
                block.getX(), block.getY(), block.getZ(), blockType) != FarmControlEngine.Decision.ALLOW;
    }

    static boolean isWithinDispenserClaimWindow(Object[] data, long nowNanos, long nowMillis) {
        if (data == null || data.length < 2) {
            return false;
        }
        if (data.length >= 3 && data[2] instanceof Long recordedNanos) {
            long elapsedNanos = nowNanos - recordedNanos;
            return elapsedNanos >= 0L && elapsedNanos <= DISPENSER_CLAIM_WINDOW_NANOS;
        }
        if (data[0] instanceof Long recordedMillis) {
            long elapsedMillis = nowMillis - recordedMillis;
            return elapsedMillis >= 0L && elapsedMillis <= DISPENSER_CLAIM_FALLBACK_MILLIS;
        }
        return false;
    }

    private static boolean isMushroomGrowthBlock(Material blockType) {
        return blockType == Material.CRIMSON_FUNGUS || blockType == Material.WARPED_FUNGUS || blockType.name().toLowerCase(Locale.ROOT).contains("mushroom");
    }
}
