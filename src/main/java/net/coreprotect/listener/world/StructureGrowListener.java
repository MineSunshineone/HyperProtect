package net.coreprotect.listener.world;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.TreeType;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.StructureGrowEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.BlockLookup;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;

public final class StructureGrowListener extends Queue implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onStructureGrow(StructureGrowEvent event) {
        // Event that is called when an organic structure attempts to grow (Sapling -> Tree), (Mushroom -> Huge Mushroom), naturally or using bonemeal.
        TreeType treeType = event.getSpecies();
        if (treeType == null || event.isFromBonemeal()) {
            return;
        }

        List<BlockState> blocks = event.getBlocks();
        if (isFailedSmallGrowth(blocks) || event.isCancelled()) {
            return;
        }

        boolean isMushroom = treeType.name().toLowerCase(Locale.ROOT).contains("mushroom");
        World world = event.getWorld();
        if (!isGrowthLoggingEnabled(world, isMushroom)) {
            return;
        }

        Location location = event.getLocation();
        if (!WorldUtils.ownsBlock(world, location.getBlockX(), location.getBlockZ())) {
            return;
        }

        BlockState originState = world.getBlockAt(location).getState();
        String defaultUser = isMushroom ? "#mushroom" : "#tree";
        String user = resolveStructureUser(event.getPlayer(), originState, defaultUser);
        List<BlockState> structureBlocks = collectReplacedBlocks(world, blocks);
        int replacedListSize = structureBlocks.size();
        structureBlocks.addAll(blocks);

        Queue.queueStructureGrow(user, originState, structureBlocks, replacedListSize);
    }

    private static boolean isFailedSmallGrowth(List<BlockState> blocks) {
        if (blocks.size() > 4) {
            return false;
        }
        for (BlockState block : blocks) {
            Material type = block.getType();
            if (Tag.SAPLINGS.isTagged(type) || type.equals(Material.BROWN_MUSHROOM) || type.equals(Material.RED_MUSHROOM)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGrowthLoggingEnabled(World world, boolean isMushroom) {
        Config config = Config.getConfig(world);
        return isMushroom ? config.MUSHROOM_GROWTH : config.TREE_GROWTH;
    }

    private static String resolveStructureUser(Player player, BlockState originState, String defaultUser) {
        if (player != null) {
            return player.getName();
        }
        String cachedUser = BlockLookup.whoPlacedCache(originState);
        return !cachedUser.isEmpty() ? cachedUser : defaultUser;
    }

    private static List<BlockState> collectReplacedBlocks(World world, List<BlockState> blocks) {
        List<BlockState> structureBlocks = new ArrayList<>(blocks.size());
        for (BlockState changedBlock : blocks) {
            if (!WorldUtils.ownsBlock(world, changedBlock.getX(), changedBlock.getZ())) {
                continue;
            }
            BlockState original = changedBlock.getBlock().getState();
            if (!BlockUtils.isAir(original.getType())) {
                structureBlocks.add(original);
            }
        }
        return structureBlocks;
    }
}
