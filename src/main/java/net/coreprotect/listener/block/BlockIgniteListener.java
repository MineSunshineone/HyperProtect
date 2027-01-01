package net.coreprotect.listener.block;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockIgniteEvent.IgniteCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.projectiles.BlockProjectileSource;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.logger.ItemLogger;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.listener.player.ProjectileLaunchListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.WorldUtils;

public final class BlockIgniteListener extends Queue implements Listener {

    private static final BlockFace[] NEIGHBORS = { BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN };

    private record NonPlayerIgnitionSource(String actor, long originTimestamp) {
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockIgnite(BlockIgniteEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        Player player = event.getPlayer();
        boolean dispenser = isDispenserCandidate(config, player, event);
        if (isIgnitionLoggingDisabled(config, dispenser)) {
            CacheHandler.clearFireSource(world, block.getX(), block.getY(), block.getZ());
            return;
        }

        Material blockType = block.getType();
        boolean lightable = BlockGroup.LIGHTABLES.contains(blockType);
        IgniteCause cause = event.getCause();
        Material blockIgnited = resolveIgnitedTarget(event, world, player, block, blockType, lightable, cause, dispenser);
        if (blockIgnited == null) {
            return;
        }

        BlockState before = block.getState();
        BlockState replacedBlock = lightable ? before : null;
        String blockDataString = resolveIgnitedBlockData(block, blockIgnited, lightable);

        if (player == null) {
            recordNonPlayerIgnition(event, world, block, before, blockType, replacedBlock, blockIgnited, blockDataString, cause, dispenser);
        }
        else {
            recordPlayerIgnition(world, player, cause, before, blockType, replacedBlock, blockIgnited, blockDataString, block.getX(), block.getY(), block.getZ());
        }
    }

    private static boolean isDispenserCandidate(Config config, Player player, BlockIgniteEvent event) {
        return config.BLOCK_IGNITE && player == null && isDispenserIgnition(event);
    }

    private static boolean isIgnitionLoggingDisabled(Config config, boolean dispenser) {
        return !config.BLOCK_IGNITE || (!config.DISPENSERS && dispenser);
    }

    private static Material resolveIgnitedTarget(BlockIgniteEvent event, World world, Player player, Block block, Material blockType, boolean lightable, IgniteCause cause, boolean dispenser) {
        // The dispense listener already logs this exact action. No world scan or snapshot needed.
        if (dispenser && lightable && cause == IgniteCause.FLINT_AND_STEEL) {
            return null;
        }
        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();
        int minY = world.getMinHeight();
        Material below = y > minY ? world.getBlockAt(x, y - 1, z).getType() : Material.AIR;
        if (isAirBelowEnderCrystal(y, minY, cause, below)) {
            return null;
        }
        Material blockIgnited = resolveIgnitedMaterial(blockType, below, lightable);
        if (shouldIgnoreNonPlayerIgnition(event, world, player, cause, blockType, below, blockIgnited, x, y, z, minY)) {
            return null;
        }
        return blockIgnited;
    }

    private static boolean isAirBelowEnderCrystal(int y, int minY, IgniteCause cause, Material below) {
        return y > minY && cause == IgniteCause.ENDER_CRYSTAL && below == Material.AIR;
    }

    private static Material resolveIgnitedMaterial(Material blockType, Material below, boolean lightable) {
        if (lightable) {
            return blockType;
        }
        return BlockGroup.SOUL_BLOCKS.contains(below) ? Material.SOUL_FIRE : Material.FIRE;
    }

    private static boolean shouldIgnoreNonPlayerIgnition(BlockIgniteEvent event, World world, Player player, IgniteCause cause, Material blockType, Material below, Material blockIgnited, int x, int y, int z, int minY) {
        if (player != null) {
            return false;
        }
        if (cause == IgniteCause.FIREBALL && isAirOrCaveAir(blockType) && BlockGroup.LIGHTABLES.contains(below)) {
            return true;
        }
        return blockIgnited == Material.FIRE
                && cause == IgniteCause.LAVA
                && event.getIgnitingBlock() != null
                && !hasPotentialFuel(world, x, y, z, minY, world.getMaxHeight());
    }

    private static boolean isAirOrCaveAir(Material type) {
        return type == Material.AIR || type == Material.CAVE_AIR;
    }

    private static String resolveIgnitedBlockData(Block block, Material blockIgnited, boolean lightable) {
        if (!lightable) {
            return blockIgnited.createBlockData().getAsString();
        }
        BlockData data = block.getBlockData();
        if (data instanceof Lightable lit) {
            lit.setLit(true);
        }
        return data.getAsString();
    }

    private static void recordNonPlayerIgnition(BlockIgniteEvent event, World world, Block block, BlockState before, Material blockType, BlockState replacedBlock, Material blockIgnited, String blockDataString, IgniteCause cause, boolean dispenser) {
        NonPlayerIgnitionSource source = resolveNonPlayerSource(event, world, cause, dispenser);
        String actor = source.actor();
        Queue.queueBlockPlace(actor, before, blockType, replacedBlock, blockIgnited, -1, 0, blockDataString);
        if (actor.startsWith("#")) {
            CacheHandler.clearFireSource(world, block.getX(), block.getY(), block.getZ());
        }
        else {
            CacheHandler.propagateBlockSource(world, block.getX(), block.getY(), block.getZ(), actor, blockIgnited, source.originTimestamp());
        }
    }

    private static NonPlayerIgnitionSource resolveNonPlayerSource(BlockIgniteEvent event, World world, IgniteCause cause, boolean dispenser) {
        long originTimestamp = System.currentTimeMillis();
        FarmControlConfig farmConfig = FarmControlConfig.active();
        Entity ignitingEntity = event.getIgnitingEntity();
        if (dispenser) {
            return new NonPlayerIgnitionSource("#dispenser", originTimestamp);
        }
        if (ignitingEntity != null) {
            String entityActor = EntityUtils.getBreakUser(ignitingEntity, null);
            String actor = (entityActor != null && !entityActor.isEmpty()) ? entityActor : "#fire";
            return new NonPlayerIgnitionSource(actor, originTimestamp);
        }
        if (cause == IgniteCause.SPREAD || cause == IgniteCause.LAVA) {
            Block ignitingBlock = event.getIgnitingBlock();
            if (ignitingBlock != null && farmConfig.isIndirectPlayerAttribution()) {
                return resolvePropagatedFireSource(world, ignitingBlock, cause, originTimestamp, farmConfig.getFireTrackingMaxAgeMillis());
            }
        }
        return new NonPlayerIgnitionSource("#fire", originTimestamp);
    }

    private static NonPlayerIgnitionSource resolvePropagatedFireSource(World world, Block ignitingBlock, IgniteCause cause, long originTimestamp, long maxAge) {
        CacheHandler.BlockSourceEntry src = CacheHandler.getBlockSourceEntry(world, ignitingBlock.getX(), ignitingBlock.getY(), ignitingBlock.getZ());
        if (src != null && src.hasFreshPlayer(originTimestamp, maxAge) && isMatchingFireOrLavaSource(src, cause)) {
            return new NonPlayerIgnitionSource(src.actor(), src.originTimestampMillis());
        }
        return new NonPlayerIgnitionSource("#fire", originTimestamp);
    }

    private static boolean isMatchingFireOrLavaSource(CacheHandler.BlockSourceEntry src, IgniteCause cause) {
        return (cause == IgniteCause.SPREAD && src.isFire())
                || (cause == IgniteCause.LAVA && src.material() == Material.LAVA);
    }

    private static void recordPlayerIgnition(World world, Player player, IgniteCause cause, BlockState before, Material blockType, BlockState replacedBlock, Material blockIgnited, String blockDataString, int x, int y, int z) {
        if (cause == IgniteCause.FIREBALL) {
            ProjectileLaunchListener.playerLaunchProjectile(player.getLocation(), player.getName(), new ItemStack(Material.FIRE_CHARGE), 1, -1, 1, ItemLogger.ITEM_THROW);
        }
        Queue.queueBlockPlace(player.getName(), before, blockType, replacedBlock, blockIgnited, -1, 0, blockDataString);
        CacheHandler.recordBlockSource(world, x, y, z, player.getName(), blockIgnited);
    }

    static boolean hasPotentialFuel(World world, int x, int y, int z, int minY, int maxY) {
        for (BlockFace face : NEIGHBORS) {
            int ny = y + face.getModY();
            if (ny < minY || ny >= maxY) continue;
            int nx = x + face.getModX(), nz = z + face.getModZ();
            // Unknown across a region boundary: do not drop a legitimate ignition.
            if (!WorldUtils.ownsBlock(world, nx, nz) || world.getBlockAt(nx, ny, nz).getType().isBurnable()) return true;
        }
        return false;
    }

    private static boolean isDispenserIgnition(BlockIgniteEvent event) {
        Block ignitingBlock = event.getIgnitingBlock();
        if (ignitingBlock != null && WorldUtils.ownsBlock(ignitingBlock.getWorld(), ignitingBlock.getX(), ignitingBlock.getZ())
                && ignitingBlock.getType() == Material.DISPENSER) {
            return true;
        }

        // A dispensed fire charge becomes a fireball, and fireball ignitions report no igniting
        // block. Dispensers are the only blocks that launch projectiles, so the shooter still
        // identifies the dispenser after it has been broken and the block is gone.
        if (event.getIgnitingEntity() instanceof Fireball) {
            return ((Fireball) event.getIgnitingEntity()).getShooter() instanceof BlockProjectileSource;
        }

        return false;
    }

}
