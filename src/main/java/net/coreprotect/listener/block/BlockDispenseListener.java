package net.coreprotect.listener.block;

import java.util.Arrays;
import java.util.Objects;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Dispenser;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.vehicle.VehicleCreateEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.listener.entity.EntityPlaceListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.paper.listener.BlockPreDispenseListener;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public final class BlockDispenseListener extends Queue implements Listener {

    private static final int DISPENSER_LIQUID_DUPLICATE_THRESHOLD = 256;
    private static final int DISPENSER_LIQUID_DUPLICATE_WINDOW_SECONDS = 1200;
    private final ThreadLocal<VehicleDispense> pendingVehicles = new ThreadLocal<>();

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockDispense(BlockDispenseEvent event) {
        pendingVehicles.remove();
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        if (event.isCancelled()) {
            return;
        }

        BlockData blockData = block.getBlockData();
        ItemStack item = event.getItem();
        if (item == null || !(blockData instanceof Dispenser dispenser)) {
            return;
        }

        Material material = item.getType();
        boolean isDropper = block.getType() == Material.DROPPER;
        String user = isDropper ? "#dropper" : "#dispenser";
        Location target = block.getLocation().add(dispenser.getFacing().getModX(), dispenser.getFacing().getModY(), dispenser.getFacing().getModZ());
        Location velocityLocation = event.getVelocity().toLocation(world);
        boolean dispenseRelative = target.equals(velocityLocation);
        FarmControlConfig farmConfig = FarmControlConfig.active();

        maybeLogDispenserContainerTransaction(block, config, farmConfig, item, material, user, isDropper, dispenseRelative);

        // The source inventory still belongs to this event. Do not read a foreign target
        // (or manufacture a pre-event snapshot later on a different region).
        if (!isValidDispenseTarget(world, target)) {
            return;
        }
        if (isVehicleItem(material)) {
            recordPendingVehicleIfEligible(config, material, isDropper, target, velocityLocation, world);
            return;
        }

        processBlockTargetDispense(event, block, world, config, farmConfig, user, material, isDropper, dispenseRelative, target.getBlock());
    }

    private static void maybeLogDispenserContainerTransaction(Block block, Config config, FarmControlConfig farmConfig,
            ItemStack item, Material material, String user, boolean isDropper, boolean dispenseRelative) {
        if (!shouldLogDispenserContainer(config, farmConfig, isDropper)) {
            return;
        }
        boolean forceItem = isDropper || (!dispenseRelative && !material.equals(Material.FLINT_AND_STEEL) && !material.equals(Material.SHEARS));
        BlockState dispenserState = PaperAdapter.ADAPTER.getBlockState(block, false);
        ItemStack[] inventory = ((InventoryHolder) dispenserState).getInventory().getStorageContents();
        if (forceItem) {
            inventory = Arrays.copyOf(inventory, inventory.length + 1);
            inventory[inventory.length - 1] = item;
        }
        InventoryChangeListener.inventoryTransaction(user, dispenserState, inventory);
    }

    private static boolean shouldLogDispenserContainer(Config config, FarmControlConfig farmConfig, boolean isDropper) {
        if (!config.CONTAINER_TRANSACTIONS) {
            return false;
        }
        boolean preDispenseHandled = BlockPreDispenseListener.useBlockPreDispenseEvent
                && (!isDropper || BlockPreDispenseListener.useForDroppers);
        if (preDispenseHandled) {
            return false;
        }
        return isDropper
                ? (config.HOPPER_TRANSACTIONS && farmConfig.isHopperContainerTransfer())
                : (config.DISPENSERS && farmConfig.isDispenserContainer());
    }

    private static boolean isValidDispenseTarget(World world, Location target) {
        return WorldUtils.ownsBlock(world, target.getBlockX(), target.getBlockZ())
                && target.getBlockY() >= world.getMinHeight()
                && target.getBlockY() < world.getMaxHeight();
    }

    private void recordPendingVehicleIfEligible(Config config, Material material, boolean isDropper,
            Location target, Location velocityLocation, World world) {
        if (config.DISPENSERS && config.ENTITY_SPAWNS && !isDropper && isVehiclePosition(target, velocityLocation)) {
            pendingVehicles.set(new VehicleDispense(material, velocityLocation, world.getGameTime()));
        }
    }

    private static void processBlockTargetDispense(BlockDispenseEvent event, Block sourceBlock, World world,
            Config config, FarmControlConfig farmConfig, String baseUser, Material material,
            boolean isDropper, boolean dispenseRelative, Block newBlock) {
        BlockData newBlockData = newBlock.getBlockData();
        Material dispensedType = resolveDispensedBlockType(material);
        String user = material.equals(Material.FLINT_AND_STEEL) ? "#fire" : baseUser;

        // Bone meal is applied to the block a dispenser faces, so remember that block for
        // BlockFertilizeListener to attribute the growth to the dispenser. Droppers eject
        // the item as an entity instead, so they must not claim the block.
        // Fix B3: store monotonic nanoTime alongside wall-clock millis to eliminate 50ms drift bypasses.
        if (material == Material.BONE_MEAL && sourceBlock.getType() == Material.DISPENSER) {
            recordDispenserBoneMeal(newBlock, user);
        }

        if (!config.DISPENSERS || isDropper) {
            return;
        }

        handleDispenserTargetEffect(event, world, config, farmConfig, user, material, dispensedType, dispenseRelative, newBlock, newBlockData);
    }

    private static Material resolveDispensedBlockType(Material material) {
        if (material.equals(Material.WATER_BUCKET)) {
            return Material.WATER;
        }
        if (material.equals(Material.LAVA_BUCKET)) {
            return Material.LAVA;
        }
        if (material.equals(Material.FLINT_AND_STEEL)) {
            return Material.FIRE;
        }
        return BukkitAdapter.ADAPTER.getBucketContents(material);
    }

    private static void recordDispenserBoneMeal(Block targetBlock, String user) {
        String key = CacheHandler.locationKey(targetBlock.getLocation());
        if (!key.isEmpty()) {
            CacheHandler.redstoneCache.put(key, new Object[] { System.currentTimeMillis(), user, System.nanoTime() });
        }
    }

    private static void handleDispenserTargetEffect(BlockDispenseEvent event, World world, Config config,
            FarmControlConfig farmConfig, String user, Material material, Material dispensedType,
            boolean dispenseRelative, Block newBlock, BlockData newBlockData) {
        Material previousType = newBlock.getType();
        Material oldLiquid = targetLiquid(previousType, newBlockData);
        if (dispensedType == Material.FIRE) {
            handleLightableIgnite(user, config, newBlock, newBlockData);
        }
        else if (dispenseRelative && !dispensedType.equals(Material.AIR)) {
            handleDispenseLiquidPlace(user, world, config, farmConfig, newBlock, newBlockData, previousType, oldLiquid, dispensedType);
        }
        else if (dispenseRelative && material == Material.BUCKET && oldLiquid != Material.AIR) {
            handleDispenseLiquidDrain(user, world, config, farmConfig, newBlock, oldLiquid);
        }
        else if (dispenseRelative && canLogDispensedBlockPlacement(event, config, farmConfig, material, newBlock, previousType)) {
            queueBlockPlacementValidate(user, config, newBlock, newBlock.getState(), newBlockData.getAsString());
        }
    }

    private static void handleLightableIgnite(String user, Config config, Block newBlock, BlockData newBlockData) {
        if (!config.BLOCK_PLACE || !config.BLOCK_IGNITE || !(newBlockData instanceof Lightable lightable)) {
            return;
        }
        Material targetType = newBlock.getType();
        if (BlockGroup.LIGHTABLES.contains(targetType)) {
            lightable.setLit(true);
            queueBlockPlace(user, newBlock.getState(), newBlock.getType(), newBlock.getState(), targetType, -1, 0, newBlockData.getAsString());
        }
    }

    private static void handleDispenseLiquidPlace(String user, World world, Config config, FarmControlConfig farmConfig,
            Block newBlock, BlockData newBlockData, Material previousType, Material oldLiquid, Material liquidType) {
        // Bucket actions are explicit source changes, not natural water/lava flow.
        if (!config.BUCKETS || !config.BLOCK_PLACE || !farmConfig.isDispenserLiquid()) {
            return;
        }
        // Always record #dispenser liquid source synchronously to override any stale player attribution
        CacheHandler.recordBlockSource(world, newBlock.getX(), newBlock.getY(), newBlock.getZ(), user, liquidType);
        if (FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.DISPENSER_LIQUID, user, world,
                newBlock.getX(), newBlock.getY(), newBlock.getZ(), liquidType) != FarmControlEngine.Decision.ALLOW) {
            return;
        }
        BlockState blockState = newBlock.getState();
        Material previous = resolvePreviousLiquidMaterial(previousType, oldLiquid, liquidType, newBlockData);
        if (config.DUPLICATE_SUPPRESSION && shouldSuppressDispenseLiquidDuplicate(newBlock, previous, liquidType)) {
            return;
        }
        queueBlockPlaceValidate(user, blockState, newBlock, blockState, liquidType, 1, 1, null, 0);
    }

    private static Material resolvePreviousLiquidMaterial(Material previousType, Material oldLiquid,
            Material liquidType, BlockData newBlockData) {
        Material previous = oldLiquid != Material.AIR ? oldLiquid : previousType;
        if (BlockUtils.isAir(previous) || (liquidType == Material.WATER && newBlockData instanceof Waterlogged && oldLiquid == Material.AIR)) {
            return Material.AIR;
        }
        return previous;
    }

    private static void handleDispenseLiquidDrain(String user, World world, Config config, FarmControlConfig farmConfig,
            Block newBlock, Material oldLiquid) {
        if (!config.BUCKETS || !config.BLOCK_BREAK || !farmConfig.isDispenserLiquid()) {
            return;
        }
        CacheHandler.recordBlockSource(world, newBlock.getX(), newBlock.getY(), newBlock.getZ(), user, Material.AIR);
        if (FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.DISPENSER_LIQUID, user, world,
                newBlock.getX(), newBlock.getY(), newBlock.getZ(), oldLiquid) != FarmControlEngine.Decision.ALLOW) {
            return;
        }
        BlockState blockState = newBlock.getState();
        if (config.DUPLICATE_SUPPRESSION && shouldSuppressDispenseLiquidDuplicate(newBlock, oldLiquid, Material.AIR)) {
            return;
        }
        queueBucketRemovalValidate(user, newBlock, blockState);
    }

    private static boolean canLogDispensedBlockPlacement(BlockDispenseEvent event, Config config,
            FarmControlConfig farmConfig, Material material, Block newBlock, Material previousType) {
        if (!config.BLOCK_PLACE || !farmConfig.isDispenserBlockPlace() || event instanceof BlockDispenseArmorEvent || material == Material.TNT) {
            return false;
        }
        boolean replaceableTarget = BlockUtils.isAir(previousType) || newBlock.isLiquid() || BlockUtils.passableBlock(newBlock);
        return replaceableTarget && BlockUtils.isBlock(material);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onVehicleCreate(VehicleCreateEvent event) {
        VehicleDispense dispense = pendingVehicles.get();
        if (dispense == null) {
            return;
        }
        Vehicle vehicle = event.getVehicle();
        World world = vehicle.getWorld();
        if (world != dispense.position.getWorld()) {
            return;
        }
        if (world.getGameTime() != dispense.tick) {
            pendingVehicles.remove();
            return;
        }
        if (dispense.matchesItem(vehicle) && dispense.matchesPosition(vehicle)) {
            pendingVehicles.remove();
            if (!event.isCancelled()
                    && (vehicle instanceof InventoryHolder || FarmControlConfig.active().isVehicleDestroyEnvironmental())) {
                EntityPlaceListener.logPlacement(vehicle, null);
            }
        }
    }

    private static boolean isVehicleItem(Material item) {
        String name = item.name();
        return name.endsWith("MINECART") || name.endsWith("_BOAT") || name.endsWith("_RAFT");
    }

    private static boolean isVehiclePosition(Location target, Location position) {
        return position.getBlockX() == target.getBlockX() && position.getBlockZ() == target.getBlockZ()
                && Math.abs(position.getBlockY() - target.getBlockY()) <= 1;
    }

    private static final class VehicleDispense {
        private final Material item;
        private final Location position;
        private final long tick;

        private VehicleDispense(Material item, Location position, long tick) {
            this.item = item;
            this.position = position;
            this.tick = tick;
        }

        private boolean matchesPosition(Vehicle vehicle) {
            Location actual = vehicle.getLocation();
            if (position.distanceSquared(actual) <= 1.0E-8) {
                return true;
            }
            // New minecart physics snaps the cart to its rail before VehicleCreateEvent.
            // Never widen the match to another track, a boat, or an unrelated nearby spawn.
            if (!(vehicle instanceof Minecart) || actual.getBlockX() != position.getBlockX()
                    || actual.getBlockZ() != position.getBlockZ()) {
                return false;
            }
            double dx = actual.getX() - position.getX();
            double dz = actual.getZ() - position.getZ();
            return dx * dx + dz * dz <= 0.25 && Math.abs(actual.getY() - position.getY()) <= 0.5
                    && position.getBlock().getBlockData() instanceof Rail;
        }

        private boolean matchesItem(Vehicle vehicle) {
            if (item.getKey().equals(vehicle.getType().getKey())) {
                return true;
            }
            if (vehicle instanceof Boat) {
                String variant = BukkitAdapter.ADAPTER.getBoatVariant((Boat) vehicle);
                return item.name().equals(BukkitAdapter.boatTypeName("CHEST_BOAT".equals(vehicle.getType().name()), variant));
            }
            return false;
        }
    }

    private static void queueBlockPlacementValidate(String user, Config config, Block block, BlockState previousState, String previousDataString) {
        Material previousType = previousState.getType();
        BlockData previousBlockData = previousState.getBlockData();
        boolean wasWaterlogged = previousBlockData instanceof Waterlogged && ((Waterlogged) previousBlockData).isWaterlogged();

        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> {
            try {
                Material currentType = block.getType();
                if (BlockUtils.isAir(currentType)) {
                    return;
                }

                BlockData currentBlockData = block.getBlockData();
                String currentDataString = currentBlockData.getAsString();
                if (currentType == previousType && Objects.equals(previousDataString, currentDataString)) {
                    return;
                }

                BlockState replacedState = shouldOmitReplacedState(config, previousType, wasWaterlogged, currentBlockData)
                        ? null
                        : previousState;

                if (config.BLOCK_MOVEMENT) {
                    Block sourceBlock = BlockUtil.gravityScan(block.getLocation(), currentType, user);
                    if (!sourceBlock.equals(block)) {
                        CacheHandler.recordBlockSource(block.getWorld(), block.getX(), block.getY(), block.getZ(), user, currentType);
                    }
                }

                Queue.queueBlockPlace(user, block.getState(), currentType, replacedState, null, -1, 0, currentDataString);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }, block.getLocation(), 0);
    }

    private static boolean shouldOmitReplacedState(Config config, Material previousType, boolean wasWaterlogged, BlockData currentBlockData) {
        if (BlockUtils.isAir(previousType) || !config.BLOCK_BREAK) {
            return true;
        }
        return previousType == Material.WATER
                && !wasWaterlogged
                && currentBlockData instanceof Waterlogged waterlogged
                && waterlogged.isWaterlogged();
    }

    private static void queueBucketRemovalValidate(String user, Block block, BlockState blockState) {
        Material originalType = blockState.getType();
        BlockData originalBlockData = blockState.getBlockData();
        String blockData = originalBlockData.getAsString();
        boolean waterlogged = originalBlockData instanceof Waterlogged && ((Waterlogged) originalBlockData).isWaterlogged();

        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> {
            try {
                Material currentType = block.getType();
                Material removedType = originalType;
                boolean removed = !BlockUtils.isAir(originalType) && BlockUtils.isAir(currentType);

                if (waterlogged) {
                    BlockData currentBlockData = block.getBlockData();
                    removed = BlockUtils.isAir(currentType) || (currentType == originalType && currentBlockData instanceof Waterlogged && !((Waterlogged) currentBlockData).isWaterlogged());
                    removedType = Material.WATER;
                }

                if (removed) {
                    Queue.queueBlockBreak(user, blockState, removedType, waterlogged ? null : blockData, 0);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }, block.getLocation(), 0);
    }

    private static boolean shouldSuppressDispenseLiquidDuplicate(Block targetBlock, Material oldType, Material newType) {
        if (!isLiquidToggleType(oldType) || !isLiquidToggleType(newType) || oldType == newType) {
            return false;
        }

        String left = oldType.name();
        String right = newType.name();
        if (left.compareTo(right) > 0) {
            String swap = left;
            left = right;
            right = swap;
        }

        String signature = targetBlock.getWorld().getUID().toString() + "." + targetBlock.getX() + "." + targetBlock.getY() + "." + targetBlock.getZ() + ".#dispense-liquid." + left + "<>" + right;
        return CacheHandler.shouldSuppressRepeat(CacheHandler.flowDuplicateCache, signature, DISPENSER_LIQUID_DUPLICATE_THRESHOLD, DISPENSER_LIQUID_DUPLICATE_WINDOW_SECONDS);
    }

    private static Material targetLiquid(Material type, BlockData data) {
        if (data instanceof Waterlogged && ((Waterlogged) data).isWaterlogged()) {
            return Material.WATER;
        }
        return isLiquidToggleType(type) && !BlockUtils.isAir(type) ? type : Material.AIR;
    }

    private static boolean isLiquidToggleType(Material type) {
        return BlockUtils.isAir(type) || type == Material.WATER || type == Material.LAVA || (type != null && type.name().equals("POWDER_SNOW"));
    }

}
