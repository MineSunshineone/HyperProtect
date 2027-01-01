package net.coreprotect.listener.block;

import java.util.List;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Scaffolding;
import org.bukkit.entity.Player;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.thread.CacheHandler;

public class BlockUtil {

    public static final int NONE = 0;
    public static final int TOP = 5;
    public static final int BOTTOM = 6;

    static boolean isFloatingScaffolding(BlockData blockData) {
        if (!(blockData instanceof Scaffolding)) {
            return false;
        }
        Scaffolding scaffolding = (Scaffolding) blockData;
        int maxDistance = scaffolding.getMaximumDistance();
        return maxDistance > 0 && scaffolding.getDistance() >= maxDistance;
    }

    static boolean verticalBreakScan(Player player, String user, Block block, Block scanBlock, Material scanType, int scanMin, Set<Block> recordedBlocks) {
        return verticalBreakScan(player, user, block, scanBlock, scanType, scanMin, recordedBlocks, null);
    }

    static boolean verticalBreakScan(Player player, String user, Block block, Block scanBlock, Material scanType, int scanMin, Set<Block> recordedBlocks, List<BlockBreakListener.PendingAdjacentBreak> pendingAdjacent) {
        if (!BlockGroup.VERTICAL.contains(scanType)) {
            return false;
        }
        if (scanType != block.getType() && !isTrackedVerticalCrossType(scanType, scanMin)) {
            return false;
        }
        if (!matchesVerticalDirection(scanType, scanMin)
                || !BlockBreakListener.isAttached(block, scanBlock, scanMin, recordedBlocks, true)) {
            return false;
        }
        if (recordedBlocks != null) {
            recordedBlocks.add(scanBlock);
        }
        int oppositeScan = scanMin == BOTTOM ? TOP : BOTTOM;
        BlockBreakListener.processBlockBreak(player, user, scanBlock, true, oppositeScan, recordedBlocks, pendingAdjacent, false);
        return true;
    }

    private static boolean isTrackedVerticalCrossType(Material scanType, int scanMin) {
        if (scanMin == TOP) {
            return BlockGroup.TRACK_TOP_BOTTOM.contains(scanType) || BlockGroup.TRACK_TOP.contains(scanType);
        }
        if (scanMin == BOTTOM) {
            return BlockGroup.TRACK_TOP_BOTTOM.contains(scanType) || BlockGroup.TRACK_BOTTOM.contains(scanType);
        }
        return true;
    }

    private static boolean matchesVerticalDirection(Material scanType, int scanMin) {
        if (scanMin == TOP) {
            return BlockGroup.VERTICAL_TOP_BOTTOM.contains(scanType) || BlockGroup.VERTICAL_TOP.contains(scanType);
        }
        if (scanMin == BOTTOM) {
            return BlockGroup.VERTICAL_TOP_BOTTOM.contains(scanType) || BlockGroup.VERTICAL_BOTTOM.contains(scanType);
        }
        return false;
    }

    public static Block gravityScan(Location location, Material type, String player) {
        Block block = location.getBlock();
        if (!type.hasGravity() && type != Material.ARMOR_STAND) {
            return block;
        }
        int x = location.getBlockX();
        int z = location.getBlockZ();
        World world = location.getWorld();
        Block landingBlock = findGravityLandingBlock(world, x, location.getBlockY() - 1, z, type);
        CacheHandler.recordBlockSource(world, x, landingBlock.getY(), z, player, type);
        return landingBlock;
    }

    private static Block findGravityLandingBlock(World world, int x, int startY, int z, Material type) {
        int minHeight = BukkitAdapter.ADAPTER.getMinHeight(world);
        int yc = startY;
        // user placing sand/gravel. Find the bottom block
        while (yc >= minHeight) {
            Material down = world.getBlockAt(x, yc, z).getType();
            if (isSolidGravitySupport(down)) {
                return world.getBlockAt(x, yc + 1, z);
            }
            if (down == Material.WATER && type.name().endsWith("_CONCRETE_POWDER")) {
                return world.getBlockAt(x, yc, z);
            }
            if (matchesCachedFallingBlock(world, x, yc, z, type)) {
                return world.getBlockAt(x, yc + 1, z);
            }
            yc--;
        }
        return world.getBlockAt(x, yc + 1, z);
    }

    private static boolean isSolidGravitySupport(Material down) {
        return !BukkitAdapter.ADAPTER.isInvisible(down)
                && !down.equals(Material.WATER)
                && !down.equals(Material.LAVA)
                && !down.equals(Material.SNOW);
    }

    private static boolean matchesCachedFallingBlock(World world, int x, int yc, int z, Material type) {
        Object[] data = CacheHandler.getBlockSource(world, x, yc, z);
        if (data == null) {
            return false;
        }
        Material cachedType = (Material) data[2];
        return type.equals(cachedType) && type != Material.ARMOR_STAND;
    }

}
