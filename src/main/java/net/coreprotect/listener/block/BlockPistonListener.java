package net.coreprotect.listener.block;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.PistonMoveReaction;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.BlockUtils;

public final class BlockPistonListener extends Queue implements Listener {

    private record PistonSnapshot(Map<Block, BlockState> originals, Map<Block, String> customStates) {
    }

    protected void onBlockPiston(BlockPistonEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Block piston = event.getBlock();
        World world = piston.getWorld();
        Config config = Config.getConfig(world);
        // Fix B9: require PISTONS and at least one of BLOCK_BREAK/BLOCK_PLACE
        if (!isPistonLoggingEnabled(config)) {
            return;
        }

        boolean retracting = event instanceof BlockPistonRetractEvent;
        List<Block> blocks = retracting ? ((BlockPistonRetractEvent) event).getBlocks() : ((BlockPistonExtendEvent) event).getBlocks();
        if (blocks.isEmpty() || shouldSuppressPistonMovement(world, piston, blocks)) {
            return;
        }

        BlockFace movement = event.getDirection();
        Block head = resolvePistonHead(piston, movement, retracting);
        PistonSnapshot snapshot = captureMovedBlocks(blocks);

        Set<Block> recorded = new HashSet<>(snapshot.originals().keySet());
        recorded.add(head);
        if (config.BLOCK_BREAK) {
            for (Block block : snapshot.originals().keySet()) {
                BlockBreakListener.processBlockBreak(null, "#piston", block, true, BlockUtil.NONE, recorded);
            }
        }

        if (config.BLOCK_PLACE) {
            recordMovedBlockPlacements(snapshot, head, movement);
        }
    }

    private static boolean isPistonLoggingEnabled(Config config) {
        return config.PISTONS && (config.BLOCK_BREAK || config.BLOCK_PLACE);
    }

    private static boolean shouldSuppressPistonMovement(World world, Block piston, List<Block> blocks) {
        // Guardrail: never suppress if any moved block is a protected high-value block (container, sign, beacon, etc.)
        if (containsProtectedOrCustomBlock(blocks, FarmControlConfig.active())) {
            return false;
        }
        // Fix B9: route piston farm cycles through POINT governance BEFORE snapshotting all BlockStates!
        return FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.PISTON_FARM, "#piston", world,
                piston.getX(), piston.getY(), piston.getZ(), piston.getType()) != FarmControlEngine.Decision.ALLOW;
    }

    private static boolean containsProtectedOrCustomBlock(List<Block> blocks, FarmControlConfig farmConfig) {
        for (Block b : blocks) {
            if (farmConfig.isProtectedBlock(b.getType()) || CraftEngineBridge.isCustomBlock(b)) {
                return true;
            }
        }
        return false;
    }

    private static Block resolvePistonHead(Block piston, BlockFace movement, boolean retracting) {
        BlockData pistonData = piston.getBlockData();
        if (pistonData instanceof Directional directional) {
            return piston.getRelative(directional.getFacing());
        }
        BlockFace fallbackFacing = retracting ? movement.getOppositeFace() : movement;
        return piston.getRelative(fallbackFacing);
    }

    private static PistonSnapshot captureMovedBlocks(List<Block> blocks) {
        Map<Block, BlockState> originals = new LinkedHashMap<>();
        Map<Block, String> customStates = new HashMap<>();
        for (Block block : blocks) {
            originals.put(block, block.getState());
            String ceState = CraftEngineBridge.getCustomBlockStateString(block);
            if (ceState != null) {
                customStates.put(block, ceState);
            }
        }
        return new PistonSnapshot(originals, customStates);
    }

    private static void recordMovedBlockPlacements(PistonSnapshot snapshot, Block head, BlockFace movement) {
        Map<Block, BlockState> originals = snapshot.originals();
        Map<Block, String> customStates = snapshot.customStates();
        for (Map.Entry<Block, BlockState> entry : originals.entrySet()) {
            Block source = entry.getKey();
            if (source.getPistonMoveReaction() == PistonMoveReaction.BREAK) {
                continue;
            }
            Block destination = source.getRelative(movement);
            BlockState before = destination.getState();
            BlockState replaced = isClearedByPistonCycle(originals, head, destination, before) ? null : before;
            BlockState moved = entry.getValue();
            String customState = customStates.get(source);
            String movedData = customState != null ? customState : moved.getBlockData().getAsString();
            queueBlockPlaceValidate("#piston", before, destination, replaced, moved.getType(), -1, 0, movedData, 3);
        }
    }

    private static boolean isClearedByPistonCycle(Map<Block, BlockState> originals, Block head, Block destination, BlockState before) {
        return originals.containsKey(destination) || destination.equals(head) || BlockUtils.isAir(before.getType());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockPistonExtend(BlockPistonExtendEvent event) {
        onBlockPiston(event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockPistonRetract(BlockPistonRetractEvent event) {
        onBlockPiston(event);
    }
}
