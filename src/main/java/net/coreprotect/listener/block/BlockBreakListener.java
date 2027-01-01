package net.coreprotect.listener.block;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.FaceAttachable;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Rail.Shape;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Bell;
import org.bukkit.block.data.type.Lantern;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;

public final class BlockBreakListener extends Queue implements Listener {

    static boolean isAttached(Block block, Block scanBlock, int scanMin) {
        return isAttached(block, scanBlock, scanBlock.getBlockData(), scanMin, null, false);
    }

    static boolean isAttached(Block block, Block scanBlock, int scanMin, Set<Block> recordedBlocks, boolean confirmMultiface) {
        return isAttached(block, scanBlock, scanBlock.getBlockData(), scanMin, recordedBlocks, confirmMultiface);
    }

    static boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin) {
        return isAttached(block, scanBlock, blockData, scanMin, null, false);
    }

    static boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin, Set<Block> recordedBlocks, boolean confirmMultiface) {
        if (blockData instanceof Bell bell) {
            return isBellAttached(block, scanBlock, bell, scanMin);
        }
        if (blockData instanceof Rail rail && scanMin < BlockUtil.TOP) {
            return isAscendingRailAttached(rail.getShape(), scanMin);
        }
        if (isDirectionalAttachmentCandidate(blockData, scanMin)) {
            return isDirectionalAttached(block, scanBlock, (Directional) blockData);
        }
        if (blockData instanceof MultipleFacing multipleFacing) {
            return isMultipleFacingAttached(block, scanBlock, multipleFacing, recordedBlocks, confirmMultiface);
        }
        if (blockData instanceof Lantern lantern) {
            return isLanternAttached(lantern, scanMin);
        }
        return BukkitAdapter.ADAPTER.isAttached(block, scanBlock, blockData, scanMin)
                && PaperAdapter.ADAPTER.isAttached(block, scanBlock, blockData, scanMin);
    }

    private static boolean isBellAttached(Block block, Block scanBlock, Bell bell, int scanMin) {
        switch (bell.getAttachment()) {
            case SINGLE_WALL:
                return scanMin < BlockUtil.TOP && scanBlock.getRelative(bell.getFacing()).getLocation().equals(block.getLocation());
            case FLOOR:
                return scanMin == BlockUtil.TOP;
            case CEILING:
                return scanMin == BlockUtil.BOTTOM;
            default:
                return false;
        }
    }

    private static boolean isAscendingRailAttached(Shape shape, int scanMin) {
        switch (scanMin) {
            case 1:
                return shape == Shape.ASCENDING_WEST;
            case 2:
                return shape == Shape.ASCENDING_EAST;
            case 3:
                return shape == Shape.ASCENDING_NORTH;
            case 4:
                return shape == Shape.ASCENDING_SOUTH;
            default:
                return false;
        }
    }

    private static boolean isDirectionalAttachmentCandidate(BlockData blockData, int scanMin) {
        return scanMin < BlockUtil.TOP
                && blockData instanceof Directional
                && !(blockData instanceof Bisected || blockData instanceof FaceAttachable);
    }

    private static boolean isDirectionalAttached(Block block, Block scanBlock, Directional directional) {
        BlockFace blockFace = directional.getFacing();
        if (directional instanceof Bed bed) {
            if (block.getType() != scanBlock.getType()) {
                return false;
            }
            blockFace = bed.getPart() == Bed.Part.FOOT ? blockFace.getOppositeFace() : blockFace;
        }
        return scanBlock.getRelative(blockFace.getOppositeFace()).getLocation().equals(block.getLocation());
    }

    private static boolean isMultipleFacingAttached(Block block, Block scanBlock, MultipleFacing multipleFacing, Set<Block> recordedBlocks, boolean confirmMultiface) {
        Set<BlockFace> faces = multipleFacing.getFaces();
        if (confirmMultiface && BlockGroup.MULTIFACE.contains(scanBlock.getType())) {
            return allMultifaceSupportsBroken(block, scanBlock, faces, recordedBlocks);
        }
        for (BlockFace blockFace : faces) {
            if (scanBlock.getRelative(blockFace).getLocation().equals(block.getLocation())) {
                return true;
            }
        }
        return false;
    }

    private static boolean allMultifaceSupportsBroken(Block block, Block scanBlock, Set<BlockFace> faces, Set<Block> recordedBlocks) {
        if (faces.isEmpty()) {
            return false;
        }
        for (BlockFace blockFace : faces) {
            Block attachedTo = scanBlock.getRelative(blockFace);
            if (!attachedTo.getLocation().equals(block.getLocation())
                    && (recordedBlocks == null || !recordedBlocks.contains(attachedTo))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLanternAttached(Lantern lantern, int scanMin) {
        if (scanMin == BlockUtil.TOP) {
            return !lantern.isHanging();
        }
        if (scanMin == BlockUtil.BOTTOM) {
            return lantern.isHanging();
        }
        return false;
    }

    private static boolean isPiston(Material type) {
        return type == Material.PISTON || type == Material.STICKY_PISTON;
    }

    public static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan) {
        processBlockBreak(player, user, block, logBreak, skipScan, null);
    }

    static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan, Set<Block> recordedBlocks) {
        CoreProtect plugin = CoreProtect.getInstance();
        List<PendingAdjacentBreak> pendingAdjacent = plugin != null ? new ArrayList<>() : null;
        processBlockBreak(player, user, block, logBreak, skipScan, recordedBlocks, pendingAdjacent, true);
        if (pendingAdjacent != null && !pendingAdjacent.isEmpty()) {
            scheduleAdjacentBreakVerification(plugin, pendingAdjacent);
        }
    }

    private static final int[] SCAN_DX = { 1, -1, 0, 0, 0, 0 };
    private static final int[] SCAN_DY = { 0, 0, 0, 0, 1, -1 };
    private static final int[] SCAN_DZ = { 0, 0, 1, -1, 0, 0 };

    static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan, Set<Block> recordedBlocks, List<PendingAdjacentBreak> pendingAdjacent, boolean isRoot) {
        Material type = block.getType();
        World world = block.getWorld();

        int scanMin = Config.getConfig(world).NATURAL_BREAK ? 1 : 7;
        int scanMax = logBreak ? 8 : 7;
        while (scanMin < scanMax) {
            if (scanMin != skipScan) {
                Block blockLog = scanMin < 7
                        ? resolveAdjacentBreakTarget(player, user, world, block, type, scanMin, recordedBlocks, pendingAdjacent)
                        : block;
                if (blockLog != null) {
                    recordOrDeferBlockBreak(player, user, world, blockLog, type, scanMin, pendingAdjacent, isRoot);
                }
            }
            scanMin++;
        }
    }

    private static Block resolveAdjacentBreakTarget(Player player, String user, World world, Block block, Material type,
            int scanMin, Set<Block> recordedBlocks, List<PendingAdjacentBreak> pendingAdjacent) {
        int idx = scanMin - 1;
        int sx = block.getX() + SCAN_DX[idx];
        int sy = block.getY() + SCAN_DY[idx];
        int sz = block.getZ() + SCAN_DZ[idx];
        if (!isValidScanCoordinate(world, sx, sy, sz)) {
            return null;
        }
        Block scanBlock = world.getBlockAt(sx, sy, sz);
        if (recordedBlocks != null && recordedBlocks.contains(scanBlock)) {
            return null;
        }
        Material scanType = scanBlock.getType();
        if (scanType == Material.SCAFFOLDING) {
            trackScaffoldingIfSupported(user, world, type, scanMin, sx, sy, sz);
            return null;
        }
        maybeSeedGravityAttribution(user, world, block.getX(), block.getY() + 1, block.getZ(), scanMin, scanType);
        if (!shouldLogAdjacentBreak(player, user, block, type, scanBlock, scanType, scanMin, recordedBlocks, pendingAdjacent)) {
            return null;
        }
        if (recordedBlocks != null) {
            recordedBlocks.add(scanBlock);
        }
        return scanBlock;
    }

    private static boolean isValidScanCoordinate(World world, int x, int y, int z) {
        return y >= world.getMinHeight() && y < world.getMaxHeight() && WorldUtils.ownsBlock(world, x, z);
    }

    private static void trackScaffoldingIfSupported(String user, World world, Material brokenType, int scanMin, int sx, int sy, int sz) {
        if (scanMin == BlockUtil.TOP || (brokenType == Material.SCAFFOLDING && scanMin < BlockUtil.TOP)) {
            BlockFadeListener.trackScaffoldingBreak(user, world, sx, sy, sz);
        }
    }

    private static void maybeSeedGravityAttribution(String user, World world, int x, int startY, int z, int scanMin, Material scanType) {
        if (scanMin == BlockUtil.TOP
                && (scanType.hasGravity() || BukkitAdapter.ADAPTER.isSuspiciousBlock(scanType))
                && Config.getConfig(world).BLOCK_MOVEMENT) {
            seedGravityFallAttribution(user, world, x, z, startY, scanType);
        }
    }

    private static boolean shouldLogAdjacentBreak(Player player, String user, Block block, Material type, Block scanBlock,
            Material scanType, int scanMin, Set<Block> recordedBlocks, List<PendingAdjacentBreak> pendingAdjacent) {
        boolean log;
        if (BlockGroup.TRACK_ANY.contains(scanType)) {
            log = scanType == Material.PISTON_HEAD ? isPiston(type) : isAttached(block, scanBlock, scanMin, recordedBlocks, true);
        }
        else if (scanMin < BlockUtil.TOP) {
            log = BlockGroup.TRACK_SIDE.contains(scanType) && isAttached(block, scanBlock, scanMin, recordedBlocks, true);
        }
        else if (BlockUtil.verticalBreakScan(player, user, block, scanBlock, scanType, scanMin, recordedBlocks, pendingAdjacent)) {
            log = false;
        }
        else {
            log = isVerticallyTrackedAttachment(block, scanBlock, scanType, scanMin, recordedBlocks);
        }
        return log || (type == Material.PISTON_HEAD && isPiston(scanType));
    }

    private static boolean isVerticallyTrackedAttachment(Block block, Block scanBlock, Material scanType, int scanMin, Set<Block> recordedBlocks) {
        Set<Material> tracked = scanMin == BlockUtil.TOP ? BlockGroup.TRACK_TOP : BlockGroup.TRACK_BOTTOM;
        return (tracked.contains(scanType) || BlockGroup.TRACK_TOP_BOTTOM.contains(scanType))
                && isAttached(block, scanBlock, scanMin, recordedBlocks, true);
    }

    private static void recordOrDeferBlockBreak(Player player, String user, World world, Block blockLog, Material breakType,
            int scanMin, List<PendingAdjacentBreak> pendingAdjacent, boolean isRoot) {
        Material blockType = blockLog.getType();
        BlockState blockState = blockLog.getState();
        SignState signState = captureSignStateIfEnabled(blockState, world);
        boolean iceBreak = shouldCreateWaterFromIceBreak(player, user, blockState, blockType);
        BlockData blockDataB1 = blockState.getBlockData();
        boolean waterlogged = blockDataB1 instanceof Waterlogged wl && wl.isWaterlogged();
        String customBlockState = CraftEngineBridge.getCustomBlockStateString(blockLog);
        boolean customBlock = customBlockState != null;
        String blockDataString = customBlock ? customBlockState : blockDataB1.getAsString();
        Material logBlockType = customBlock ? null : blockType;

        if (pendingAdjacent != null && (!isRoot || scanMin < 7)) {
            ItemStack[] containerContents = capturePendingContainerContents(blockLog, blockType, customBlock);
            pendingAdjacent.add(new PendingAdjacentBreak(user, blockLog, blockState, logBlockType, blockDataString,
                    breakType, scanMin, signState, containerContents, iceBreak, waterlogged, customBlock));
            return;
        }

        logImmediateContainerAndSign(user, world, blockLog, blockState, blockType, signState, customBlock);
        Queue.queueBlockBreak(user, blockState, logBlockType, blockDataString, breakType, 0, scanMin);
        if (iceBreak) {
            Queue.queueBlockPlaceValidate(user, blockState, blockLog, null, Material.WATER, -1, 0, null, 0);
        }
        if (waterlogged) {
            Queue.queueBlockPlace(user, blockState, blockType, null, Material.WATER, -1, 0, null);
        }
    }

    private static SignState captureSignStateIfEnabled(BlockState blockState, World world) {
        if (!(blockState instanceof Sign sign) || !Config.getConfig(world).SIGN_TEXT) {
            return null;
        }
        try {
            return SignState.capture(sign);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return null;
        }
    }

    private static boolean shouldCreateWaterFromIceBreak(Player player, String user, BlockState blockState, Material blockType) {
        if (player == null || !BlockUtils.iceBreakCheck(blockState, user, blockType)) {
            return false;
        }
        ItemStack handItem = player.getInventory().getItemInMainHand();
        boolean silkTouch = handItem != null && handItem.containsEnchantment(Enchantment.SILK_TOUCH);
        return !player.getGameMode().equals(GameMode.CREATIVE) && !silkTouch;
    }

    private static ItemStack[] capturePendingContainerContents(Block blockLog, Material blockType, boolean customBlock) {
        if (customBlock) {
            return CraftEngineBridge.getCustomBlockStorageContents(blockLog);
        }
        return BlockGroup.CONTAINERS.contains(blockType)
                ? ItemUtils.getContainerContents(blockType, blockLog, blockLog.getLocation())
                : null;
    }

    private static void logImmediateContainerAndSign(String user, World world, Block blockLog, BlockState blockState,
            Material blockType, SignState signState, boolean customBlock) {
        if (signState != null) {
            Queue.queueSignText(user, blockState.getLocation(), SignActions.BREAK, signState, true, 5);
        }
        if (!customBlock) {
            Database.containerBreakCheck(user, blockType, blockLog, null, blockLog.getLocation());
            return;
        }
        if (Config.getConfig(world).CONTAINER_TRANSACTIONS) {
            ItemStack[] ceContents = CraftEngineBridge.getCustomBlockStorageContents(blockLog);
            if (hasNonEmptyItem(ceContents)) {
                InventoryChangeListener.queueContainerBreak(user, blockLog.getLocation(), Material.CHEST, ceContents);
            }
        }
    }

    private static void scheduleAdjacentBreakVerification(CoreProtect plugin, List<PendingAdjacentBreak> pendingAdjacent) {
        Map<Long, List<PendingAdjacentBreak>> byChunk = new LinkedHashMap<>();
        for (PendingAdjacentBreak candidate : pendingAdjacent) {
            long chunkKey = ((long) (candidate.block.getX() >> 4) << 32) | (candidate.block.getZ() >> 4 & 0xFFFFFFFFL);
            byChunk.computeIfAbsent(chunkKey, unused -> new ArrayList<>()).add(candidate);
        }
        for (List<PendingAdjacentBreak> group : byChunk.values()) {
            Location regionLocation = group.get(0).block.getLocation();
            Scheduler.runTask(plugin, () -> {
                for (PendingAdjacentBreak candidate : group) {
                    try {
                        boolean broken = candidate.customBlock
                                ? !Objects.equals(CraftEngineBridge.getCustomBlockStateString(candidate.block), candidate.blockData)
                                : !Objects.equals(candidate.block.getType(), candidate.type);
                        if (broken) {
                            logConfirmedBreak(candidate);
                        }
                    }
                    catch (Exception e) {
                        ErrorReporter.report(e);
                    }
                }
            }, regionLocation);
        }
    }

    private static void logConfirmedBreak(PendingAdjacentBreak candidate) {
        if (candidate.signState != null) {
            Queue.queueSignText(candidate.user, candidate.blockState.getLocation(), SignActions.BREAK, candidate.signState, true, 5);
        }
        if (candidate.containerContents != null) {
            if (candidate.type == null) {
                if (hasNonEmptyItem(candidate.containerContents)) {
                    InventoryChangeListener.queueContainerBreak(candidate.user, candidate.block.getLocation(), Material.CHEST, candidate.containerContents);
                }
            }
            else {
                Database.containerBreakCheck(candidate.user, candidate.type, candidate.block, candidate.containerContents, candidate.block.getLocation());
            }
        }
        Queue.queueBlockBreak(candidate.user, candidate.blockState, candidate.type, candidate.blockData, candidate.breakType, 0, candidate.scanMin);
        if (candidate.iceBreak) {
            Queue.queueBlockPlaceValidate(candidate.user, candidate.blockState, candidate.block, null, Material.WATER, -1, 0, null, 0);
        }
        if (candidate.waterlogged) {
            Queue.queueBlockPlace(candidate.user, candidate.blockState, candidate.type, null, Material.WATER, -1, 0, null);
        }
    }

    private static boolean hasNonEmptyItem(ItemStack[] items) {
        if (items == null) {
            return false;
        }
        for (ItemStack item : items) {
            if (item != null && !BlockUtils.isAir(item.getType()) && item.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    static final class PendingAdjacentBreak {
        final String user;
        final Block block;
        final BlockState blockState;
        final Material type;
        final String blockData;
        final Material breakType;
        final int scanMin;
        final SignState signState;
        final ItemStack[] containerContents;
        final boolean iceBreak;
        final boolean waterlogged;
        final boolean customBlock;

        PendingAdjacentBreak(String user, Block block, BlockState blockState, Material type, String blockData, Material breakType, int scanMin,
                SignState signState, ItemStack[] containerContents, boolean iceBreak, boolean waterlogged, boolean customBlock) {
            this.user = user;
            this.block = block;
            this.blockState = blockState;
            this.type = type;
            this.blockData = blockData;
            this.breakType = breakType;
            this.scanMin = scanMin;
            this.signState = signState;
            this.containerContents = containerContents;
            this.iceBreak = iceBreak;
            this.waterlogged = waterlogged;
            this.customBlock = customBlock;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockBreak(BlockBreakEvent event) {
        if (!event.isCancelled()) {
            Block block = event.getBlock();
            if (CraftEngineBridge.isCustomBlock(block)) {
                return;
            }
            String user = event.getPlayer().getName();
            // Anti-pollution: player modifying this coordinate resets any farm suppression slot immediately
            FarmControlEngine.active().onPlayerBlockMutation(block.getWorld(), block.getX(), block.getY(), block.getZ());
            processBlockBreak(event.getPlayer(), user, block, Config.getConfig(block.getWorld()).BLOCK_BREAK, BlockUtil.NONE);
        }
    }

    private static void seedGravityFallAttribution(String user, World world, int x, int z, int startY, Material startType) {
        int worldMax = world.getMaxHeight();
        Material currentType = startType;
        int scanY = startY;
        while (scanY < worldMax) {
            CacheHandler.recordBlockSource(world, x, scanY, z, user, currentType);
            scanY++;
            if (scanY >= worldMax) {
                break;
            }
            currentType = world.getBlockAt(x, scanY, z).getType();
            if (!currentType.hasGravity() && !BukkitAdapter.ADAPTER.isSuspiciousBlock(currentType)) {
                break;
            }
        }
    }

}
