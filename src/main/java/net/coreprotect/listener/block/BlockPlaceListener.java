package net.coreprotect.listener.block;

import java.util.Collections;
import java.util.List;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.Bisected.Half;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Gate;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public final class BlockPlaceListener extends Queue implements Listener {

    private static final int PRECHECK_PROCEED = 0;
    private static final int PRECHECK_QUEUED_DELAYED = 1;
    private static final int PRECHECK_SKIP_ALL = 2;

    private record ResolvedPlacement(BlockState blockState, BlockData blockData, BlockState blockReplaced) {
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockPlace(BlockPlaceEvent event) {
        World world = event.getBlockPlaced().getWorld();
        if (event.isCancelled() || !Config.getConfig(world).BLOCK_PLACE) {
            return;
        }
        Player player = event.getPlayer();
        Block blockPlaced = event.getBlockPlaced();
        if (CraftEngineBridge.isCustomBlock(blockPlaced)) {
            CraftEngineBridge.recordReplacedBlockState(blockPlaced.getLocation(), event.getBlockReplacedState());
            return;
        }
        // Anti-pollution: player placing a block resets any farm suppression slot immediately
        FarmControlEngine.active().onPlayerBlockMutation(world, blockPlaced.getX(), blockPlaced.getY(), blockPlaced.getZ());
        BlockState blockReplaced = event.getBlockReplacedState();
        Material blockType = blockPlaced.getType();
        List<BlockState> replacedBlockStates = event instanceof BlockMultiPlaceEvent multiPlaceEvent ? multiPlaceEvent.getReplacedBlockStates() : null;

        int precheck = evaluatePrecheck(event, player, blockPlaced, blockType, blockReplaced);
        if (precheck == PRECHECK_SKIP_ALL) {
            return;
        }
        if (precheck == PRECHECK_PROCEED) {
            recordDirectPlacement(world, player, blockPlaced, blockType, blockReplaced, replacedBlockStates);
        }
        queueFarmlandOrPathConversion(event, world, player, blockPlaced, blockType, replacedBlockStates);
    }

    private static int evaluatePrecheck(BlockPlaceEvent event, Player player, Block blockPlaced, Material blockType, BlockState blockReplaced) {
        if (blockType == Material.LECTERN && blockReplaced.getType() == Material.LECTERN) {
            // Logged by PlayerInteractListener; prevent a false lectern block-place record.
            return PRECHECK_SKIP_ALL;
        }
        if (isDelayedPlaceBlock(blockType)) {
            queueDelayedPlacement(player, blockPlaced, blockReplaced);
            return PRECHECK_QUEUED_DELAYED;
        }
        if (BlockGroup.FIRE.contains(blockType)) {
            ItemStack item = event.getItemInHand();
            return BlockGroup.FIRE.contains(item.getType()) ? PRECHECK_PROCEED : PRECHECK_SKIP_ALL;
        }
        if (isLightableStateToggle(blockPlaced, blockType, blockReplaced)) {
            return PRECHECK_SKIP_ALL;
        }
        return PRECHECK_PROCEED;
    }

    private static boolean isDelayedPlaceBlock(Material blockType) {
        return BlockGroup.CONTAINERS.contains(blockType)
                || BlockGroup.DIRECTIONAL_BLOCKS.contains(blockType)
                || blockType.name().endsWith("_STAIRS");
    }

    private static void queueDelayedPlacement(Player player, Block blockPlaced, BlockState blockReplaced) {
        String bBlockData = null;
        BlockState effectiveReplaced = blockReplaced;
        Waterlogged waterlogged = BlockUtils.checkWaterlogged(blockPlaced.getBlockData(), effectiveReplaced);
        if (waterlogged != null) {
            bBlockData = waterlogged.getAsString();
            effectiveReplaced = null;
        }
        Queue.queueBlockPlaceDelayed(player.getName(), blockPlaced.getLocation(), blockPlaced.getType(), bBlockData, effectiveReplaced, 0);
    }

    private static boolean isLightableStateToggle(Block blockPlaced, Material blockType, BlockState blockReplaced) {
        // Lighting blocks is logged in BlockIgniteListener, extinguishing is logged in PlayerInteractListener
        if (!BlockGroup.LIGHTABLES.contains(blockType) || blockType != blockReplaced.getType()) {
            return false;
        }
        BlockData blockPlacedData = blockPlaced.getBlockData();
        BlockData blockReplacedData = blockReplaced.getBlockData();
        return blockPlacedData instanceof Lightable placedLit
                && blockReplacedData instanceof Lightable replacedLit
                && placedLit.isLit() != replacedLit.isLit();
    }

    private static void recordDirectPlacement(World world, Player player, Block blockPlaced, Material blockType, BlockState initialReplaced, List<BlockState> replacedBlockStates) {
        BlockState initialState = blockPlaced.getState();
        ResolvedPlacement resolved = resolveBisectedPlacement(world, blockPlaced, blockType, initialState, initialState.getBlockData(), initialReplaced, replacedBlockStates);
        BlockState blockState = resolved.blockState();
        BlockData blockData = resolved.blockData();
        BlockState blockReplaced = resolved.blockReplaced();
        String bBlockData = null;

        Waterlogged waterlogged = blockReplaced == null ? null : BlockUtils.checkWaterlogged(blockData, blockReplaced);
        if (waterlogged != null) {
            bBlockData = waterlogged.getAsString();
            blockReplaced = null;
        }

        if (blockType.hasGravity() || BlockUtil.isFloatingScaffolding(blockData)) {
            CacheHandler.recordBlockSource(world, blockState.getX(), blockState.getY(), blockState.getZ(), player.getName(), blockType);
        }

        queueBedSecondaryBreaks(player, blockState, blockData, replacedBlockStates);
        Queue.queueBlockPlace(player.getName(), blockState, blockPlaced.getType(), blockReplaced, null, -1, 0, bBlockData);
        queuePlacedSignText(world, player, blockState);
    }

    private static ResolvedPlacement resolveBisectedPlacement(World world, Block blockPlaced, Material blockType, BlockState blockState, BlockData blockData, BlockState blockReplaced, List<BlockState> replacedBlockStates) {
        if (!isUpperBisectedBlock(world, blockPlaced, blockData)) {
            return new ResolvedPlacement(blockState, blockData, blockReplaced);
        }
        BlockState lower = world.getBlockAt(blockPlaced.getX(), blockPlaced.getY() - 1, blockPlaced.getZ()).getState();
        BlockData lowerData = lower.getBlockData();
        if (lower.getType() == blockType && lowerData instanceof Bisected lowerBisected && lowerBisected.getHalf() == Half.BOTTOM) {
            BlockState lowerReplaced = findMatchingReplacedState(replacedBlockStates, lower.getX(), lower.getY(), lower.getZ());
            return new ResolvedPlacement(lower, lowerData, lowerReplaced);
        }
        return new ResolvedPlacement(blockState, blockData, blockReplaced);
    }

    private static boolean isUpperBisectedBlock(World world, Block blockPlaced, BlockData blockData) {
        if (!(blockData instanceof Bisected bisected) || blockData instanceof Stairs || blockData instanceof TrapDoor) {
            return false;
        }
        return bisected.getHalf() == Half.TOP && blockPlaced.getY() > BukkitAdapter.ADAPTER.getMinHeight(world);
    }

    private static BlockState findMatchingReplacedState(List<BlockState> replacedBlockStates, int x, int y, int z) {
        if (replacedBlockStates == null) {
            return null;
        }
        for (BlockState replaced : replacedBlockStates) {
            if (replaced.getX() == x && replaced.getY() == y && replaced.getZ() == z) {
                return replaced;
            }
        }
        return null;
    }

    private static void queueBedSecondaryBreaks(Player player, BlockState primaryState, BlockData blockData, List<BlockState> replacedBlockStates) {
        if (!(blockData instanceof Bed) || replacedBlockStates == null) {
            return;
        }
        for (BlockState replaced : replacedBlockStates) {
            if (isSameCoordinates(replaced, primaryState) || BlockUtils.isAir(replaced.getType())) {
                continue;
            }
            Queue.queueBlockBreak(player.getName(), replaced, replaced.getType(), replaced.getBlockData().getAsString(), 0);
        }
    }

    private static boolean isSameCoordinates(BlockState first, BlockState second) {
        return first.getX() == second.getX() && first.getY() == second.getY() && first.getZ() == second.getZ();
    }

    private static void queuePlacedSignText(World world, Player player, BlockState blockState) {
        if (!(blockState instanceof Sign signBlock) || !Config.getConfig(world).SIGN_TEXT) {
            return;
        }
        try {
            SignState sign = SignState.capture(signBlock);
            if (sign.hasText()) {
                Queue.queueSignText(player.getName(), blockState.getLocation(), SignActions.PLACE, sign, true, 0);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static void queueFarmlandOrPathConversion(BlockPlaceEvent event, World world, Player player, Block blockPlaced, Material blockType, List<BlockState> replacedBlockStates) {
        if (blockPlaced.getBlockData() instanceof Gate) {
            return;
        }
        List<BlockState> placedStates = replacedBlockStates != null
                ? replacedBlockStates
                : Collections.singletonList(event.getBlockReplacedState());
        if (placedStates == null || placedStates.isEmpty()) {
            return;
        }
        int minHeight = BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getMinHeight(world) : Integer.MIN_VALUE;
        Boolean solid = null;
        for (BlockState placedState : placedStates) {
            Block below = getBelowFarmlandOrPath(world, placedState, minHeight);
            if (below == null) {
                continue;
            }
            if (solid == null) {
                solid = isSolidMaterial(blockType);
            }
            if (!solid) {
                return;
            }
            BlockState belowState = below.getState();
            Queue.queueBlockPlaceValidate(player.getName(), belowState, below, belowState, Material.DIRT, -1, 0, null, 2);
        }
    }

    private static Block getBelowFarmlandOrPath(World world, BlockState placedState, int minHeight) {
        if (placedState == null || placedState.getY() <= minHeight || !WorldUtils.ownsBlock(world, placedState.getX(), placedState.getZ())) {
            return null;
        }
        Block below = world.getBlockAt(placedState.getX(), placedState.getY() - 1, placedState.getZ());
        if (below == null || !isFarmlandOrPath(below.getType())) {
            return null;
        }
        return below;
    }

    private static boolean isFarmlandOrPath(Material type) {
        if (type == null) {
            return false;
        }
        if (type == Material.FARMLAND) {
            return true;
        }
        String name = type.name();
        return "DIRT_PATH".equals(name) || "GRASS_PATH".equals(name);
    }

    private static boolean isSolidMaterial(Material type) {
        if (type == null) {
            return false;
        }
        if (Bukkit.getServer() == null) {
            return !BlockUtils.isAir(type);
        }
        return type.isSolid();
    }

}
