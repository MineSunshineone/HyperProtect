package net.coreprotect.database.rollback;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Banner;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.CommandBlock;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.Bisected.Half;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Bed.Part;
import org.bukkit.block.data.type.Chest;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Door.Hinge;
import org.bukkit.block.data.type.Piston;
import org.bukkit.block.data.type.PistonHead;
import org.bukkit.block.data.type.RedstoneWire;
import org.bukkit.block.data.type.Snow;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.TechnicalPiston;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.PendingBlockChange;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ChestTool;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.entity.HangingUtil;
import net.coreprotect.utility.ErrorReporter;

public class RollbackBlockHandler extends Queue {

    private static final Set<Material> DIRECT_PHYSICS_MATERIALS = EnumSet.of(
            Material.WATER,
            Material.LAVA,
            Material.FIRE,
            Material.TNT,
            Material.NETHER_PORTAL,
            Material.MOVING_PISTON,
            Material.SCAFFOLDING,
            Material.PAINTING,
            Material.ARMOR_STAND,
            Material.END_CRYSTAL
    );

    private static final Set<String> EXACT_PHYSICS_NAMES = Set.of(
            "BEEHIVE",
            "BEE_NEST",
            "STRUCTURE_BLOCK",
            "JIGSAW",
            "DECORATED_POT",
            "CHISELED_BOOKSHELF",
            "CRAFTER"
    );

    private static final String[] PHYSICS_NAME_SUFFIXES = {
            "_SIGN",
            "_BANNER",
            "_SKULL",
            "_HEAD",
            "_BED",
            "_DOOR",
            "_TRAPDOOR",
            "_RAIL",
            "_CANDLE",
            "_CANDLE_CAKE",
            "_FENCE_GATE",
            "_PISTON",
            "_CAULDRON",
            "CAMPFIRE",
            "COMMAND_BLOCK"
    };

    public static boolean processBlockChange(World bukkitWorld, Block block, Object[] row, int rollbackType, boolean clearInventories, Map<Block, PendingBlockChange> chunkChanges, boolean countBlock, Material oldTypeMaterial, Material pendingChangeType, BlockData pendingChangeData, RollbackCounters counters, BlockData rawBlockData, Material changeType, boolean changeBlock, BlockData changeBlockData, ArrayList<Object> meta, BlockData blockData, String rowUser, Material rowType, int rowX, int rowY, int rowZ, int rowTypeRaw, int rowData, int rowAction, int rowWorldId, String blockDataString) {
        return processBlockChange(bukkitWorld, block, row, rollbackType, clearInventories, chunkChanges, countBlock, oldTypeMaterial, pendingChangeType, pendingChangeData, counters, rawBlockData,
                changeType, changeBlock, changeBlockData, meta, blockData, rowUser, rowType, rowX, rowY, rowZ, rowTypeRaw, rowData, rowAction, rowWorldId, blockDataString, null).counted();
    }

    static BlockReplayResult processBlockChange(World bukkitWorld, Block block, Object[] row, int rollbackType, boolean clearInventories, Map<Block, PendingBlockChange> chunkChanges, boolean countBlock, Material oldTypeMaterial, Material pendingChangeType, BlockData pendingChangeData, RollbackCounters counters, BlockData rawBlockData, Material changeType, boolean changeBlock, BlockData changeBlockData, ArrayList<Object> meta, BlockData blockData, String rowUser, Material rowType, int rowX, int rowY, int rowZ, int rowTypeRaw, int rowData, int rowAction, int rowWorldId, String blockDataString, EntitySpawnRollbackHandler.Context context) {
        int unixtimestamp = (int) (System.currentTimeMillis() / 1000L);

        try {
            if (!changeBlock) {
                return isCommandBlock(rowType) ? replayCommandMetadata(block, meta, countBlock) : BlockReplayResult.applied(countBlock);
            }
            BlockChangeContext ctx = new BlockChangeContext(
                    unixtimestamp, bukkitWorld, block, row, rollbackType, clearInventories, chunkChanges, countBlock,
                    oldTypeMaterial, pendingChangeType, pendingChangeData, counters, rawBlockData, changeType,
                    changeBlockData, meta, blockData, rowUser, rowType, rowX, rowY, rowZ, rowTypeRaw, rowData,
                    rowAction, rowWorldId, blockDataString, context
            );
            return executeBlockChange(ctx);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return BlockReplayResult.REJECTED;
        }
    }

    private static BlockReplayResult executeBlockChange(BlockChangeContext ctx) {
        if (ctx.rowType == Material.AIR && ctx.oldTypeMaterial == Material.ARMOR_STAND) {
            return removeArmorStandsAtBlock(ctx);
        }

        reconcilePistonState(ctx);
        if (ctx.rowType == null) {
            return replayUnmappedBlock(ctx);
        }

        BlockReplayResult customCleanup = cleanupExistingCustomBlock(ctx);
        if (customCleanup != null) {
            return customCleanup;
        }

        BlockReplayResult entityResult = tryEntityLikeBlockChange(ctx);
        if (entityResult != null) {
            return entityResult;
        }

        if (ctx.rowType == Material.AIR || ctx.rowType == Material.TNT) {
            return replayAirOrTntChange(ctx);
        }

        BlockReplayResult tileResult = tryTileOrFluidBlockChange(ctx);
        if (tileResult != null) {
            return tileResult;
        }

        BlockReplayResult statefulResult = tryLegacyOrStatefulBlockChange(ctx);
        if (statefulResult != null) {
            return statefulResult;
        }

        return replayMultiPartOrStandardBlock(ctx);
    }

    private static BlockReplayResult removeArmorStandsAtBlock(BlockChangeContext ctx) {
        boolean clearEquipment = ctx.clearInventories && BlockGroup.CONTAINERS.contains(Material.ARMOR_STAND);
        for (Entity entity : ctx.block.getChunk().getEntities()) {
            if (entity instanceof ArmorStand armorStand && isEntityAtBlock(entity, ctx.rowX, ctx.rowY, ctx.rowZ)) {
                clearArmorStandEquipmentIfNeeded(armorStand, clearEquipment);
                entity.remove();
            }
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static void clearArmorStandEquipmentIfNeeded(ArmorStand armorStand, boolean clearEquipment) {
        if (!clearEquipment) {
            return;
        }
        EntityEquipment equipment = ItemUtils.getEntityEquipment(armorStand);
        if (equipment != null) {
            equipment.clear();
        }
    }

    private static boolean isEntityAtBlock(Entity entity, int blockX, int blockY, int blockZ) {
        Location location = entity.getLocation();
        return location.getBlockX() == blockX && location.getBlockY() == blockY && location.getBlockZ() == blockZ;
    }

    private static void reconcilePistonState(BlockChangeContext ctx) {
        BlockData effectiveSourceData = ctx.effectiveSourceData();
        if (effectiveSourceData instanceof PistonHead pistonHead) {
            BlockFace facing = pistonHead.getFacing();
            Material pistonType = pistonHead.getType() == TechnicalPiston.Type.STICKY ? Material.STICKY_PISTON : Material.PISTON;
            updatePartner(ctx.bukkitWorld, ctx.rowX, ctx.rowY, ctx.rowZ, facing.getOppositeFace(), ctx.chunkChanges,
                    current -> retractMatchingPiston(current, pistonType, facing), false, ctx.counters, ctx.entityContext);
        }
        else if (ctx.rowType == Material.MOVING_PISTON && ctx.blockData instanceof TechnicalPiston technicalPiston && !(ctx.blockData instanceof PistonHead)) {
            ctx.rowType = technicalPiston.getType() == TechnicalPiston.Type.STICKY ? Material.STICKY_PISTON : Material.PISTON;
            ctx.blockData = ctx.rowType.createBlockData();
            ((Piston) ctx.blockData).setFacing(technicalPiston.getFacing());
        }
    }

    private static BlockReplayResult replayUnmappedBlock(BlockChangeContext ctx) {
        String customBlockKey = MaterialUtils.getBlockName(ctx.rowTypeRaw);
        if (customBlockKey != null && CraftEngineBridge.isCustomBlockId(customBlockKey)) {
            ctx.chunkChanges.remove(ctx.block);
            if (CraftEngineBridge.isCustomBlock(ctx.block)) {
                CraftEngineBridge.removeCustomBlock(ctx.block, ctx.clearInventories);
            }
            if (CraftEngineBridge.placeCustomBlock(ctx.block.getLocation(), ctx.blockDataString, customBlockKey)) {
                return BlockReplayResult.applied(ctx.countBlock);
            }
            return BlockReplayResult.REJECTED;
        }

        BlockData customBlockData = ctx.blockData != null ? ctx.blockData : ctx.rawBlockData;
        if (customBlockData != null) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, null, customBlockData, true);
            return BlockReplayResult.applied(ctx.countBlock);
        }
        return BlockReplayResult.REJECTED;
    }

    private static BlockReplayResult cleanupExistingCustomBlock(BlockChangeContext ctx) {
        if (!CraftEngineBridge.isCustomBlock(ctx.block)) {
            return null;
        }
        if (ctx.rowType == Material.AIR) {
            ctx.chunkChanges.remove(ctx.block);
            if (CraftEngineBridge.removeCustomBlock(ctx.block, ctx.clearInventories)) {
                return BlockReplayResult.applied(ctx.countBlock);
            }
            return null;
        }
        CraftEngineBridge.removeCustomBlock(ctx.block, ctx.clearInventories);
        return null;
    }

    private static boolean isHangingMaterial(Material type) {
        return BukkitAdapter.ADAPTER.isItemFrame(type) || type == Material.PAINTING;
    }

    private static BlockReplayResult tryEntityLikeBlockChange(BlockChangeContext ctx) {
        if (ctx.rowType == Material.AIR && isHangingMaterial(ctx.oldTypeMaterial)) {
            if (!HangingUtil.removeHanging(ctx.block.getState(), ctx.oldTypeMaterial, ctx.blockDataString)) {
                return BlockReplayResult.REJECTED;
            }
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (isHangingMaterial(ctx.rowType)) {
            if (!restoreHanging(ctx.entityContext, ctx.block, ctx.row, ctx.rowType, ctx.blockDataString, ctx.rowData, ctx.rollbackType, ctx.countBlock)) {
                return BlockReplayResult.REJECTED;
            }
            return cacheAndApply(ctx);
        }
        if (ctx.rowType == Material.ARMOR_STAND) {
            spawnArmorStandIfAbsent(ctx);
            return cacheAndApply(ctx);
        }
        if (ctx.rowType == Material.END_CRYSTAL) {
            spawnEndCrystalIfAbsent(ctx);
            return cacheAndApply(ctx);
        }
        return null;
    }

    private static void spawnArmorStandIfAbsent(BlockChangeContext ctx) {
        Location spawnLocation = centeredBlockLocation(ctx.block);
        spawnLocation.setYaw(ctx.rowData);
        if (!hasChunkEntityAtBlock(ctx.block, ArmorStand.class, spawnLocation)) {
            Entity entity = ctx.block.getLocation().getWorld().spawnEntity(spawnLocation, EntityType.ARMOR_STAND);
            PaperAdapter.ADAPTER.teleportAsync(entity, spawnLocation);
        }
    }

    private static void spawnEndCrystalIfAbsent(BlockChangeContext ctx) {
        Location spawnLocation = centeredBlockLocation(ctx.block);
        if (!hasChunkEntityAtBlock(ctx.block, EnderCrystal.class, spawnLocation)) {
            Entity entity = ctx.block.getLocation().getWorld().spawnEntity(spawnLocation, BukkitAdapter.ADAPTER.getEntityType(Material.END_CRYSTAL));
            EnderCrystal enderCrystal = (EnderCrystal) entity;
            enderCrystal.setShowingBottom(ctx.rowData != 0);
            PaperAdapter.ADAPTER.teleportAsync(entity, spawnLocation);
        }
    }

    private static Location centeredBlockLocation(Block block) {
        Location location = block.getLocation();
        location.setX(location.getX() + 0.50);
        location.setZ(location.getZ() + 0.50);
        return location;
    }

    private static boolean hasChunkEntityAtBlock(Block block, Class<? extends Entity> type, Location targetLocation) {
        int targetX = targetLocation.getBlockX();
        int targetY = targetLocation.getBlockY();
        int targetZ = targetLocation.getBlockZ();
        for (Entity entity : block.getChunk().getEntities()) {
            if (type.isInstance(entity) && isEntityAtBlock(entity, targetX, targetY, targetZ)) {
                return true;
            }
        }
        return false;
    }

    private static BlockReplayResult replayAirOrTntChange(BlockChangeContext ctx) {
        if (ctx.rowType == Material.AIR) {
            BlockReplayResult specialAirResult = trySpecialAirRemoval(ctx);
            if (specialAirResult != null) {
                return specialAirResult;
            }
        }

        clearExistingContainerIfNeeded(ctx);
        if (shouldQueueRemovalChange(ctx)) {
            queueBlockRemovalWithPartners(ctx);
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static BlockReplayResult trySpecialAirRemoval(BlockChangeContext ctx) {
        if (ctx.oldTypeMaterial == Material.WATER) {
            if (ctx.pendingChangeData instanceof Waterlogged) {
                Waterlogged waterlogged = (Waterlogged) ctx.pendingChangeData.clone();
                waterlogged.setWaterlogged(false);
                BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, null, waterlogged, false);
            }
            else {
                BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, true);
            }
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (ctx.oldTypeMaterial == Material.SNOW) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, true);
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (ctx.oldTypeMaterial == Material.END_CRYSTAL) {
            removeEndCrystalsAtBlock(ctx);
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (ctx.rollbackType == 0 && ctx.rowAction == 0) {
            return BlockReplayResult.applied(ctx.countBlock);
        }
        return null;
    }

    private static void removeEndCrystalsAtBlock(BlockChangeContext ctx) {
        for (Entity entity : ctx.block.getChunk().getEntities()) {
            if (entity instanceof EnderCrystal && isEntityAtBlock(entity, ctx.rowX, ctx.rowY, ctx.rowZ)) {
                entity.remove();
            }
        }
    }

    private static void clearExistingContainerIfNeeded(BlockChangeContext ctx) {
        if (!ctx.clearInventories || !BlockGroup.CONTAINERS.contains(ctx.changeType)) {
            return;
        }
        Inventory inventory = BlockUtils.getContainerInventory(ctx.block.getState(), false);
        if (inventory != null) {
            InventoryChangeListener.flushPendingContainer(inventory, ctx.block.getLocation());
            inventory.clear();
        }
    }

    private static boolean shouldQueueRemovalChange(BlockChangeContext ctx) {
        if (ctx.rowType != Material.AIR) {
            return true;
        }
        if (ctx.pendingChangeData instanceof Waterlogged waterlogged) {
            if (waterlogged.isWaterlogged()) {
                BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, Material.WATER, Material.WATER.createBlockData(), true);
                return false;
            }
            return true;
        }
        if (ctx.pendingChangeType == Material.WATER && ctx.rawBlockData instanceof Waterlogged waterlogged) {
            return !waterlogged.isWaterlogged();
        }
        return true;
    }

    private static void queueBlockRemovalWithPartners(BlockChangeContext ctx) {
        BlockData removeBlockData = ctx.effectiveSourceData();
        boolean physics = requiresPhysics(removeBlockData) || requiresPhysics(ctx.changeType);
        if (forcesRemovalPhysics(ctx.changeType, removeBlockData)) {
            physics = true;
        }
        else if (ctx.rowType == Material.AIR) {
            clearRemovedMultiBlockPartner(ctx, removeBlockData);
        }
        BlockUtils.queueTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, null, physics);
    }

    private static boolean forcesRemovalPhysics(Material changeType, BlockData removeBlockData) {
        return changeType == Material.NETHER_PORTAL
                || removeBlockData instanceof MultipleFacing
                || removeBlockData instanceof Snow
                || removeBlockData instanceof Stairs
                || removeBlockData instanceof RedstoneWire
                || removeBlockData instanceof Chest;
    }

    private static void clearRemovedMultiBlockPartner(BlockChangeContext ctx, BlockData removeBlockData) {
        if (removeBlockData instanceof Bisected bisected && !(removeBlockData instanceof TrapDoor)
                && !BukkitAdapter.ADAPTER.isSingleBlockPitcherCrop(removeBlockData)) {
            Material type = bisected.getMaterial();
            Half half = bisected.getHalf();
            BlockFace partnerOffset = half == Half.TOP ? BlockFace.DOWN : BlockFace.UP;
            updatePartner(ctx.bukkitWorld, ctx.rowX, ctx.rowY, ctx.rowZ, partnerOffset, ctx.chunkChanges,
                    current -> isMatchingOppositeBisectedHalf(current, type, half) ? BlockUtils.createBlockData(Material.AIR) : null,
                    ctx.countBlock, ctx.counters, ctx.entityContext);
        }
        else if (removeBlockData instanceof Bed bed && bed.getPart() == Part.FOOT) {
            Material type = bed.getMaterial();
            BlockFace facing = bed.getFacing();
            updatePartner(ctx.bukkitWorld, ctx.rowX, ctx.rowY, ctx.rowZ, facing, ctx.chunkChanges,
                    current -> isMatchingBedHead(current, type, facing) ? BlockUtils.createBlockData(Material.AIR) : null,
                    false, ctx.counters, ctx.entityContext);
        }
    }

    private static boolean isMatchingOppositeBisectedHalf(BlockData current, Material type, Half sourceHalf) {
        return current instanceof Bisected bisected && current.getMaterial() == type && bisected.getHalf() != sourceHalf;
    }

    private static BlockReplayResult tryTileOrFluidBlockChange(BlockChangeContext ctx) {
        if (ctx.rowType == Material.SPAWNER) {
            return replaySpawnerBlock(ctx);
        }
        if (BlockUtils.isSkull(ctx.rowType)) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
            if (ctx.rowData > 0) {
                Queue.queueSkullUpdate(ctx.rowUser, ctx.block.getState(), ctx.rowData);
            }
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (BukkitAdapter.ADAPTER.isSign(ctx.rowType)) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
            Queue.queueSignUpdate((Integer) ctx.row[2], ctx.block.getState(), ctx.rollbackType, (Integer) ctx.row[1]);
            return BlockReplayResult.applied(ctx.countBlock);
        }
        if (BlockGroup.SHULKER_BOXES.contains(ctx.rowType)) {
            return replayShulkerBox(ctx);
        }
        if (isCommandBlock(ctx.rowType)) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
            return replayCommandMetadata(ctx.block, ctx.meta, ctx.countBlock);
        }
        if (ctx.rowType == Material.WATER) {
            return replayWaterPlacement(ctx);
        }
        if (ctx.rowType == Material.NETHER_PORTAL && ctx.rowAction == 0) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, Material.FIRE, null, true);
            return cacheAndApply(ctx);
        }
        return null;
    }

    private static BlockReplayResult replaySpawnerBlock(BlockChangeContext ctx) {
        try {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
            CreatureSpawner mobSpawner = (CreatureSpawner) ctx.block.getState();
            mobSpawner.setSpawnedType(EntityUtils.getSpawnerType(ctx.rowData));
            mobSpawner.update();
            return BlockReplayResult.applied(ctx.countBlock);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return BlockReplayResult.REJECTED;
        }
    }

    private static BlockReplayResult replayShulkerBox(BlockChangeContext ctx) {
        BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
        if (ctx.countBlock) {
            ctx.counters.addBlocks(1);
        }
        if (ctx.meta != null) {
            Inventory inventory = BlockUtils.getContainerInventory(ctx.block.getState(), false);
            InventoryChangeListener.flushPendingContainer(inventory, ctx.block.getLocation());
            for (Object value : ctx.meta) {
                ItemStack item = ItemUtils.unserializeItemStackLegacy(value);
                if (item != null) {
                    RollbackUtil.modifyContainerItems(ctx.rowType, inventory, 0, item, 1);
                }
            }
        }
        return BlockReplayResult.APPLIED;
    }

    private static BlockReplayResult replayWaterPlacement(BlockChangeContext ctx) {
        if (ctx.bukkitWorld.getEnvironment() == World.Environment.NETHER) {
            return BlockReplayResult.REJECTED;
        }
        if (ctx.pendingChangeData instanceof Waterlogged) {
            Waterlogged waterlogged = (Waterlogged) ctx.pendingChangeData.clone();
            waterlogged.setWaterlogged(true);
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, null, waterlogged, false);
        }
        else {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static BlockReplayResult tryLegacyOrStatefulBlockChange(BlockChangeContext ctx) {
        if (isLegacyDoorData(ctx)) {
            return replayLegacyDoor(ctx);
        }
        if (ctx.blockData == null && ctx.rowData > 0 && ctx.rowType.name().endsWith("_BED")) {
            return replayLegacyBed(ctx);
        }
        if (ctx.rowType.name().endsWith("_BANNER")) {
            return replayBanner(ctx);
        }
        if (isContainerReplacement(ctx)) {
            return replayContainerReplacement(ctx);
        }
        if (BlockGroup.UPDATE_STATE.contains(ctx.rowType) || ctx.rowType.name().contains("CANDLE")) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, true);
            ChestTool.updateDoubleChest(ctx.block, ctx.blockData, true);
            return BlockReplayResult.applied(ctx.countBlock);
        }
        return null;
    }

    private static boolean isLegacyDoorData(BlockChangeContext ctx) {
        return ctx.blockData == null && ctx.rowData > 0 && (ctx.rowType == Material.IRON_DOOR || BlockGroup.DOORS.contains(ctx.rowType));
    }

    private static boolean isContainerReplacement(BlockChangeContext ctx) {
        return ctx.rowType != ctx.changeType && (BlockGroup.CONTAINERS.contains(ctx.rowType) || BlockGroup.CONTAINERS.contains(ctx.changeType));
    }

    private static BlockReplayResult replayLegacyDoor(BlockChangeContext ctx) {
        if (ctx.countBlock) {
            ctx.counters.addBlocks(1);
        }
        ctx.block.setType(ctx.rowType, false);
        Door door = (Door) ctx.block.getBlockData();
        int doorData = ctx.rowData;
        if (doorData >= 8) {
            door.setHalf(Half.TOP);
            doorData -= 8;
        }
        else {
            door.setHalf(Half.BOTTOM);
        }
        if (doorData >= 4) {
            door.setHinge(Hinge.RIGHT);
            doorData -= 4;
        }
        else {
            door.setHinge(Hinge.LEFT);
        }
        door.setFacing(resolveLegacyDoorFacing(doorData));
        door.setOpen(false);
        ctx.block.setBlockData(door, false);
        ctx.chunkChanges.remove(ctx.block);
        return BlockReplayResult.APPLIED;
    }

    private static BlockFace resolveLegacyDoorFacing(int doorData) {
        return switch (doorData) {
            case 0 -> BlockFace.EAST;
            case 1 -> BlockFace.SOUTH;
            case 2 -> BlockFace.WEST;
            default -> BlockFace.NORTH;
        };
    }

    private static BlockReplayResult replayLegacyBed(BlockChangeContext ctx) {
        if (ctx.countBlock) {
            ctx.counters.addBlocks(1);
        }
        ctx.block.setType(ctx.rowType, false);
        Bed bed = (Bed) ctx.block.getBlockData();
        int bedData = ctx.rowData;
        if (bedData > 4) {
            bed.setPart(Part.HEAD);
            bedData -= 4;
        }
        bed.setFacing(resolveLegacyBedFacing(bedData));
        ctx.block.setBlockData(bed, false);
        ctx.chunkChanges.remove(ctx.block);
        return BlockReplayResult.APPLIED;
    }

    private static BlockFace resolveLegacyBedFacing(int bedData) {
        return switch (bedData) {
            case 2 -> BlockFace.WEST;
            case 3 -> BlockFace.EAST;
            case 4 -> BlockFace.SOUTH;
            default -> BlockFace.NORTH;
        };
    }

    private static BlockReplayResult replayBanner(BlockChangeContext ctx) {
        BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
        if (ctx.countBlock) {
            ctx.counters.addBlocks(1);
        }
        if (ctx.meta != null) {
            Banner banner = (Banner) ctx.block.getState();
            for (Object value : ctx.meta) {
                applyBannerMetaEntry(banner, value);
            }
            banner.update();
        }
        return BlockReplayResult.APPLIED;
    }

    private static void applyBannerMetaEntry(Banner banner, Object value) {
        if (value instanceof DyeColor dyeColor) {
            banner.setBaseColor(dyeColor);
        }
        else if (value instanceof Map) {
            @SuppressWarnings("unchecked")
            Pattern pattern = new Pattern((Map<String, Object>) value);
            banner.addPattern(pattern);
        }
    }

    private static BlockReplayResult replayContainerReplacement(BlockChangeContext ctx) {
        ctx.block.setType(Material.AIR);
        boolean isChest = ctx.blockData instanceof Chest;
        BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, isChest);
        if (isChest) {
            ChestTool.updateDoubleChest(ctx.block, ctx.blockData, false);
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static BlockReplayResult replayMultiPartOrStandardBlock(BlockChangeContext ctx) {
        if (isRestorableBisected(ctx.rawBlockData)) {
            return replayBisectedBlock(ctx);
        }
        if (ctx.rawBlockData instanceof Bed bed) {
            return replayBedBlock(ctx, bed);
        }

        boolean physics = needsRollbackPhysics(ctx.rowType, ctx.oldTypeMaterial, ctx.changeType, ctx.pendingChangeType, ctx.blockData, ctx.rawBlockData, ctx.pendingChangeData, ctx.meta);
        if (physics) {
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, true);
        }
        else {
            BlockUtils.queueTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static boolean isRestorableBisected(BlockData rawBlockData) {
        return rawBlockData instanceof Bisected
                && !(rawBlockData instanceof Stairs || rawBlockData instanceof TrapDoor)
                && !BukkitAdapter.ADAPTER.isSingleBlockPitcherCrop(rawBlockData);
    }

    private static BlockReplayResult replayBisectedBlock(BlockChangeContext ctx) {
        Bisected bisected = (Bisected) ctx.rawBlockData;
        Bisected bisectData = (Bisected) ctx.rawBlockData.clone();
        Location bisectLocation = ctx.block.getLocation().clone();
        if (bisected.getHalf() == Half.TOP) {
            bisectData.setHalf(Half.BOTTOM);
            bisectLocation.setY(bisectLocation.getY() - 1);
        }
        else {
            bisectData.setHalf(Half.TOP);
            bisectLocation.setY(bisectLocation.getY() + 1);
        }

        int worldMaxHeight = ctx.bukkitWorld.getMaxHeight();
        int worldMinHeight = BukkitAdapter.ADAPTER.getMinHeight(ctx.bukkitWorld);
        if (bisectLocation.getBlockY() >= worldMinHeight && bisectLocation.getBlockY() < worldMaxHeight) {
            Block bisectBlock = ctx.block.getWorld().getBlockAt(bisectLocation);
            BlockUtils.prepareTypeAndData(ctx.chunkChanges, bisectBlock, ctx.rowType, bisectData, false);
        }

        BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, false);
        if (ctx.countBlock) {
            ctx.counters.addBlocks(2);
        }
        return BlockReplayResult.APPLIED;
    }

    private static BlockReplayResult replayBedBlock(BlockChangeContext ctx, Bed bed) {
        if (bed.getPart() == Part.FOOT) {
            Bed bedData = (Bed) ctx.rawBlockData.clone();
            bedData.setPart(Part.HEAD);
            updatePartner(ctx.bukkitWorld, ctx.rowX, ctx.rowY, ctx.rowZ, bed.getFacing(), ctx.chunkChanges,
                    current -> current != null && BlockUtils.isAir(current.getMaterial()) ? bedData : null,
                    ctx.countBlock, ctx.counters, ctx.entityContext);
        }
        BlockUtils.prepareTypeAndData(ctx.chunkChanges, ctx.block, ctx.rowType, ctx.blockData, true);
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static BlockReplayResult cacheAndApply(BlockChangeContext ctx) {
        if (ctx.rowType != Material.AIR && ctx.rowUser != null && !ctx.rowUser.isEmpty()) {
            CacheHandler.lookupCache.put(ctx.rowX + "." + ctx.rowY + "." + ctx.rowZ + "." + ctx.rowWorldId, new Object[] { ctx.unixtimestamp, ctx.rowUser, ctx.rowType });
        }
        return BlockReplayResult.applied(ctx.countBlock);
    }

    private static final class BlockChangeContext {
        private final int unixtimestamp;
        private final World bukkitWorld;
        private final Block block;
        private final Object[] row;
        private final int rollbackType;
        private final boolean clearInventories;
        private final Map<Block, PendingBlockChange> chunkChanges;
        private final boolean countBlock;
        private final Material oldTypeMaterial;
        private final Material pendingChangeType;
        private final BlockData pendingChangeData;
        private final RollbackCounters counters;
        private final BlockData rawBlockData;
        private final Material changeType;
        private final BlockData changeBlockData;
        private final ArrayList<Object> meta;
        private BlockData blockData;
        private final String rowUser;
        private Material rowType;
        private final int rowX;
        private final int rowY;
        private final int rowZ;
        private final int rowTypeRaw;
        private final int rowData;
        private final int rowAction;
        private final int rowWorldId;
        private final String blockDataString;
        private final EntitySpawnRollbackHandler.Context entityContext;

        private BlockChangeContext(
                int unixtimestamp, World bukkitWorld, Block block, Object[] row, int rollbackType,
                boolean clearInventories, Map<Block, PendingBlockChange> chunkChanges, boolean countBlock,
                Material oldTypeMaterial, Material pendingChangeType, BlockData pendingChangeData,
                RollbackCounters counters, BlockData rawBlockData, Material changeType, BlockData changeBlockData,
                ArrayList<Object> meta, BlockData blockData, String rowUser, Material rowType, int rowX, int rowY,
                int rowZ, int rowTypeRaw, int rowData, int rowAction, int rowWorldId, String blockDataString,
                EntitySpawnRollbackHandler.Context entityContext
        ) {
            this.unixtimestamp = unixtimestamp;
            this.bukkitWorld = bukkitWorld;
            this.block = block;
            this.row = row;
            this.rollbackType = rollbackType;
            this.clearInventories = clearInventories;
            this.chunkChanges = chunkChanges;
            this.countBlock = countBlock;
            this.oldTypeMaterial = oldTypeMaterial;
            this.pendingChangeType = pendingChangeType;
            this.pendingChangeData = pendingChangeData;
            this.counters = counters;
            this.rawBlockData = rawBlockData;
            this.changeType = changeType;
            this.changeBlockData = changeBlockData;
            this.meta = meta;
            this.blockData = blockData;
            this.rowUser = rowUser;
            this.rowType = rowType;
            this.rowX = rowX;
            this.rowY = rowY;
            this.rowZ = rowZ;
            this.rowTypeRaw = rowTypeRaw;
            this.rowData = rowData;
            this.rowAction = rowAction;
            this.rowWorldId = rowWorldId;
            this.blockDataString = blockDataString;
            this.entityContext = entityContext;
        }

        private BlockData effectiveSourceData() {
            return this.pendingChangeData != null ? this.pendingChangeData : this.changeBlockData;
        }
    }

    private static boolean isCommandBlock(Material type) {
        return type == Material.COMMAND_BLOCK || type == Material.REPEATING_COMMAND_BLOCK || type == Material.CHAIN_COMMAND_BLOCK;
    }

    private static BlockReplayResult replayCommandMetadata(Block block, List<Object> metadata, boolean countBlock) {
        if (metadata != null) {
            for (int index = metadata.size() - 1; index >= 0; index--) {
                Object value = metadata.get(index);
                if (value instanceof String) {
                    String command = (String) value;
                    BlockState state = block.getState();
                    if (!(state instanceof CommandBlock)) {
                        return BlockReplayResult.REJECTED;
                    }
                    CommandBlock commandBlock = (CommandBlock) state;
                    if (!command.equals(commandBlock.getCommand())) {
                        commandBlock.setCommand(command);
                        return commandBlock.update() ? BlockReplayResult.COUNTED : BlockReplayResult.REJECTED;
                    }
                    break;
                }
            }
        }
        return BlockReplayResult.applied(countBlock);
    }

    private static boolean restoreHanging(EntitySpawnRollbackHandler.Context context, Block block, Object[] row, Material type,
            String blockData, int rowData, int rollbackType, boolean countBlock) {
        if (context == null) {
            return HangingUtil.spawnHanging(block.getState(), type, blockData, rowData);
        }
        AtomicBoolean started = new AtomicBoolean();
        CompletableFuture<Boolean> placement = HangingUtil.restoreHanging(block.getState(), type, blockData, rowData,
                () -> RollbackProcessor.beginDeferredMutation(context, started));
        if (!placement.isDone()) {
            RollbackProcessor.publishDeferredChange(context, started, placement, row, rollbackType, countBlock, false);
            return false;
        }
        try {
            return placement.join();
        }
        finally {
            if (started.get()) {
                context.endMutation();
            }
        }
    }

    enum BlockReplayResult {
        REJECTED, APPLIED, COUNTED;

        static BlockReplayResult applied(boolean count) {
            return count ? COUNTED : APPLIED;
        }

        boolean applied() {
            return this != REJECTED;
        }

        boolean counted() {
            return this == COUNTED;
        }
    }

    private static boolean needsRollbackPhysics(Material rowType, Material oldTypeMaterial, Material changeType, Material pendingChangeType, BlockData blockData, BlockData rawBlockData, BlockData pendingChangeData, ArrayList<Object> meta) {
        if (meta != null) {
            return true;
        }

        BlockData targetData = blockData != null ? blockData : rawBlockData;
        if (requiresPhysics(rowType) || requiresPhysics(oldTypeMaterial) || requiresExistingBlockPhysics(changeType) || requiresExistingBlockPhysics(pendingChangeType)) {
            return true;
        }

        return requiresPhysics(targetData) || requiresPhysics(pendingChangeData);
    }

    private static boolean requiresExistingBlockPhysics(Material type) {
        return type != null && !BlockUtils.isAir(type) && requiresPhysics(type);
    }

    private static boolean requiresPhysics(Material type) {
        if (type == null || !type.isBlock() || BlockUtils.isAir(type) || !type.isSolid()) {
            return true;
        }
        if (DIRECT_PHYSICS_MATERIALS.contains(type) || BukkitAdapter.ADAPTER.isItemFrame(type)) {
            return true;
        }
        if (isInteractiveOrFunctionalGroup(type) || isAttachmentOrAmbientGroup(type)) {
            return true;
        }
        return hasPhysicsMaterialName(type.name());
    }

    private static boolean isInteractiveOrFunctionalGroup(Material type) {
        return BlockGroup.CONTAINERS.contains(type)
                || BlockGroup.SHULKER_BOXES.contains(type)
                || BlockGroup.UPDATE_STATE.contains(type)
                || BlockGroup.DOORS.contains(type)
                || BlockGroup.BUTTONS.contains(type)
                || BlockGroup.PRESSURE_PLATES.contains(type)
                || BlockGroup.DIRECTIONAL_BLOCKS.contains(type)
                || BlockGroup.INTERACT_BLOCKS.contains(type);
    }

    private static boolean isAttachmentOrAmbientGroup(Material type) {
        return BlockGroup.TRACK_ANY.contains(type)
                || BlockGroup.TRACK_TOP.contains(type)
                || BlockGroup.TRACK_TOP_BOTTOM.contains(type)
                || BlockGroup.TRACK_BOTTOM.contains(type)
                || BlockGroup.TRACK_SIDE.contains(type)
                || BlockGroup.VINES.contains(type)
                || BlockGroup.AMETHYST.contains(type)
                || BlockGroup.LIGHTABLES.contains(type)
                || BlockGroup.LANTERNS.contains(type)
                || BlockGroup.FIRE.contains(type);
    }

    private static boolean hasPhysicsMaterialName(String name) {
        if (EXACT_PHYSICS_NAMES.contains(name)) {
            return true;
        }
        for (String suffix : PHYSICS_NAME_SUFFIXES) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean requiresPhysics(BlockData blockData) {
        return blockData instanceof MultipleFacing
                || blockData instanceof Waterlogged
                || blockData instanceof Bisected
                || blockData instanceof Bed
                || blockData instanceof Chest
                || blockData instanceof RedstoneWire
                || blockData instanceof Snow
                || blockData instanceof Stairs
                || blockData instanceof TrapDoor
                || blockData instanceof org.bukkit.block.data.Rail
                || isPistonBlockData(blockData);
    }

    private static boolean isPistonBlockData(BlockData blockData) {
        return blockData instanceof Piston || blockData instanceof PistonHead || blockData instanceof TechnicalPiston;
    }

    /**
     * Apply all pending block changes to the world
     * 
     * @param chunkChanges
     *            Map of blocks to change
     * @param preview
     *            Whether this is a preview
     * @param user
     *            The user performing the rollback
     */
    public static void applyBlockChanges(Map<Block, PendingBlockChange> chunkChanges, int preview, Player user) {
        applyBlockChanges(chunkChanges, preview, user, block -> { });
    }

    static void applyBlockChanges(Map<Block, PendingBlockChange> chunkChanges, int preview, Player user, Consumer<Block> onApplied) {
        if (preview > 0) {
            if (user != null) {
                for (Entry<Block, PendingBlockChange> chunkChange : chunkChanges.entrySet()) {
                    Util.sendBlockChange(user, chunkChange.getKey().getLocation(), chunkChange.getValue().blockData());
                }
            }
        }
        else {
            applyBlockChanges(chunkChanges, true, true, onApplied);
            applyBlockChanges(chunkChanges, true, false, onApplied);
            applyBlockChanges(chunkChanges, false, false, onApplied);
            applyBlockChanges(chunkChanges, false, true, onApplied);
        }
        chunkChanges.clear();
    }

    private static void applyBlockChanges(Map<Block, PendingBlockChange> chunkChanges, boolean airChange, boolean applyPhysics, Consumer<Block> onApplied) {
        for (Entry<Block, PendingBlockChange> chunkChange : chunkChanges.entrySet()) {
            PendingBlockChange change = chunkChange.getValue();
            boolean changeToAir = isAirChange(change);
            if (changeToAir == airChange && change.applyPhysics() == applyPhysics) {
                BlockUtils.setTypeAndData(chunkChange.getKey(), null, change.blockData(), !changeToAir && applyPhysics);
                onApplied.accept(chunkChange.getKey());
            }
        }
    }

    private static BlockData retractMatchingPiston(BlockData current, Material type, BlockFace facing) {
        if (!(current instanceof Piston) || current.getMaterial() != type || ((Piston) current).getFacing() != facing || !((Piston) current).isExtended()) {
            return null;
        }
        Piston retracted = (Piston) current.clone();
        retracted.setExtended(false);
        return retracted;
    }

    private static boolean isMatchingBedHead(BlockData current, Material type, BlockFace facing) {
        return current instanceof Bed && current.getMaterial() == type && ((Bed) current).getPart() == Part.HEAD && ((Bed) current).getFacing() == facing;
    }

    private static void updatePartner(World world, int x, int y, int z, BlockFace offset, Map<Block, PendingBlockChange> chunkChanges,
            Function<BlockData, BlockData> transition, boolean countBlock, RollbackCounters counters, EntitySpawnRollbackHandler.Context context) {
        Location location = new Location(world, x + offset.getModX(), y + offset.getModY(), z + offset.getModZ());
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (location.getBlockY() < BukkitAdapter.ADAPTER.getMinHeight(world) || location.getBlockY() >= world.getMaxHeight()) {
            return;
        }
        if (ownsPartner(world, chunkX, chunkZ)) {
            applyOwnedPartnerUpdate(world, location, chunkChanges, transition, countBlock, counters);
            return;
        }
        if (context != null) {
            scheduleRemotePartnerUpdate(world, location, chunkX, chunkZ, transition, countBlock, context);
        }
    }

    private static void applyOwnedPartnerUpdate(World world, Location location, Map<Block, PendingBlockChange> chunkChanges,
            Function<BlockData, BlockData> transition, boolean countBlock, RollbackCounters counters) {
        Block partner = world.getBlockAt(location);
        PendingBlockChange pending = chunkChanges.get(partner);
        BlockData current = pending != null ? pending.blockData() : partner.getBlockData();
        BlockData updated = transition.apply(current);
        if (updated != null) {
            BlockUtils.prepareTypeAndData(chunkChanges, partner, null, updated, false);
            if (countBlock) {
                counters.addBlocks(1);
            }
        }
    }

    private static void scheduleRemotePartnerUpdate(World world, Location location, int chunkX, int chunkZ,
            Function<BlockData, BlockData> transition, boolean countBlock, EntitySpawnRollbackHandler.Context context) {
        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        context.addPending(completion);
        try {
            Scheduler.runTask(CoreProtect.getInstance(),
                    () -> runRemotePartnerUpdate(world, location, chunkX, chunkZ, transition, countBlock, context, completion),
                    location);
        }
        catch (RuntimeException e) {
            ErrorReporter.report(e);
            completion.complete(false);
        }
    }

    private static void runRemotePartnerUpdate(World world, Location location, int chunkX, int chunkZ,
            Function<BlockData, BlockData> transition, boolean countBlock, EntitySpawnRollbackHandler.Context context,
            CompletableFuture<Boolean> completion) {
        if (!context.beginMutation()) {
            completion.complete(false);
            return;
        }
        try {
            if (!ownsPartner(world, chunkX, chunkZ)) {
                completion.complete(false);
                return;
            }
            if (!world.isChunkLoaded(chunkX, chunkZ)) {
                world.getChunkAt(chunkX, chunkZ);
            }
            Block partner = world.getBlockAt(location);
            BlockData updated = transition.apply(partner.getBlockData());
            if (updated != null) {
                BlockUtils.setTypeAndData(partner, null, updated, false);
                if (countBlock) {
                    RollbackCounters completed = new RollbackCounters();
                    completed.addBlocks(1);
                    context.addChunkCounts(completed);
                }
            }
            completion.complete(true);
        }
        catch (RuntimeException e) {
            ErrorReporter.report(e);
            completion.complete(false);
        }
        finally {
            context.endMutation();
        }
    }

    private static boolean ownsPartner(World world, int chunkX, int chunkZ) {
        return PaperAdapter.ADAPTER == null || PaperAdapter.ADAPTER.isOwnedByCurrentRegion(world, chunkX, chunkZ);
    }

    private static boolean isAirChange(PendingBlockChange change) {
        BlockData blockData = change.blockData();
        return blockData != null && BlockUtils.isAir(blockData.getMaterial());
    }
}
