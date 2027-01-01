package net.coreprotect.worldedit;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;

import com.sk89q.jnbt.CompoundTag;
import com.sk89q.worldedit.MaxChangedBlocksException;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extension.platform.Actor;
import com.sk89q.worldedit.extent.AbstractDelegateExtent;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.function.RegionFunction;
import com.sk89q.worldedit.function.block.BlockReplace;
import com.sk89q.worldedit.function.mask.Mask;
import com.sk89q.worldedit.function.operation.Operations;
import com.sk89q.worldedit.function.pattern.Pattern;
import com.sk89q.worldedit.function.visitor.RegionVisitor;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockStateHolder;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.BlockGroup;

public class CoreProtectLogger extends AbstractDelegateExtent {
    private final Actor eventActor;
    private final org.bukkit.World world;
    private final Set<BlockVector3> pendingPrimarySkips = ConcurrentHashMap.newKeySet();

    protected CoreProtectLogger(Actor actor, World world, Extent extent) {
        super(extent);
        this.eventActor = actor;
        this.world = BukkitAdapter.adapt(world);
    }

    @Override
    public <T extends BlockStateHolder<T>> boolean setBlock(BlockVector3 position, T block) throws WorldEditException {
        Extent eventExtent = getExtent();
        Config config = Config.getConfig(world);
        if (!ConfigHandler.serverRunning || !config.WORLDEDIT) {
            return eventExtent.setBlock(position, block);
        }

        boolean skipBreak = pendingPrimarySkips.remove(position);
        BlockState oldBlock = eventExtent.getBlock(position);
        BlockState newBlock = block.toImmutableState();
        CompoundTag newTile = block instanceof BaseBlock ? WorldEditTileData.read((BaseBlock) block) : null;
        if (oldBlock == newBlock && newTile == null) {
            return eventExtent.setBlock(position, block);
        }

        BlockStateConversion oldConversion = BlockStateConversion.of(oldBlock);
        BlockStateConversion newConversion = BlockStateConversion.of(newBlock);
        Material oldType = oldConversion.getMaterial();
        BlockData oldBlockData = oldConversion.getBlockData();
        Location location = new Location(world, position.getBlockX(), position.getBlockY(), position.getBlockZ());
        CompoundTag oldTile = readOldTileIfNeeded(eventExtent, position, oldType, newTile, config);
        org.bukkit.block.BlockState otherHalf = resolveOtherHalfBeforeSet(
                eventExtent, position, location, oldType, oldBlockData, newConversion.getMaterial(), skipBreak);

        if (!eventExtent.setBlock(position, block)) {
            return false;
        }

        trackOtherHalfPrimarySkip(eventExtent, oldType, oldBlockData, newConversion, otherHalf, skipBreak);
        if (skipBreak) {
            WorldEditLogger.postProcess(eventActor, location, oldConversion, oldTile, newConversion, newTile, config, true, null, true);
        }
        else {
            WorldEditLogger.postProcess(eventActor, location, oldConversion, oldTile, newConversion, newTile, config, true, otherHalf);
        }
        return true;
    }

    private static CompoundTag readOldTileIfNeeded(Extent eventExtent, BlockVector3 position, Material oldType, CompoundTag newTile, Config config) {
        if (newTile != null || WorldEditLogger.needsBaseBlock(oldType, config)) {
            return WorldEditTileData.read(eventExtent.getFullBlock(position));
        }
        return null;
    }

    private static org.bukkit.block.BlockState resolveOtherHalfBeforeSet(Extent eventExtent, BlockVector3 position, Location location, Material oldType, BlockData oldBlockData, Material newType, boolean skipBreak) {
        if (skipBreak) {
            return null;
        }
        if (oldType != newType || oldBlockData instanceof Bed || WorldEditLogger.isLoggedTopHalf(oldType, oldBlockData)) {
            return WorldEditLogger.getOtherHalf(eventExtent, position, location, oldBlockData);
        }
        return null;
    }

    private void trackOtherHalfPrimarySkip(Extent eventExtent, Material oldType, BlockData oldBlockData, BlockStateConversion newConversion, org.bukkit.block.BlockState otherHalf, boolean skipBreak) {
        if (skipBreak || otherHalf == null || !willLogOtherHalfBreak(oldType, oldBlockData, newConversion.getMaterial(), newConversion.getBlockData())) {
            return;
        }
        BlockVector3 otherPos = BlockVector3.at(otherHalf.getX(), otherHalf.getY(), otherHalf.getZ());
        BlockState afterOther = eventExtent.getBlock(otherPos);
        if (afterOther != null && WorldEditLogger.isOtherHalf(oldBlockData, BlockStateConversion.of(afterOther).getBlockData())) {
            pendingPrimarySkips.add(otherPos);
        }
    }

    private static boolean willLogOtherHalfBreak(Material oldType, BlockData oldData, Material newType, BlockData newData) {
        if (oldData instanceof Bed) {
            return ((Bed) oldData).getPart() == Bed.Part.HEAD && (oldType != newType || !WorldEditLogger.isSameBedHalf(oldData, newData));
        }
        return WorldEditLogger.isLoggedTopHalf(oldType, oldData) || (oldType != newType && !BlockGroup.LOGGED_BY_LOWER_HALF.contains(oldType));
    }

    @Override
    public <T extends BlockStateHolder<T>> boolean setBlock(int x, int y, int z, T block) throws WorldEditException {
        return this.setBlock(BlockVector3.at(x, y, z), block);
    }

    @Override
    public int replaceBlocks(final Region region, final Mask mask, final Pattern pattern) throws MaxChangedBlocksException {
        Extent eventExtent = getExtent();
        if (!ConfigHandler.serverRunning || !Config.getConfig(world).WORLDEDIT) {
            return eventExtent.replaceBlocks(region, mask, pattern);
        }

        BlockReplace replace = new BlockReplace(this, pattern);
        Objects.requireNonNull(mask, "mask");
        return processBlocks(region, position -> mask.test(position) && replace.apply(position));
    }

    @Override
    public <B extends BlockStateHolder<B>> int setBlocks(Region region, B block) throws MaxChangedBlocksException {
        return this.setBlocks(region, (Pattern) block);
    }

    @Override
    public int setBlocks(Region region, Pattern pattern) throws MaxChangedBlocksException {
        Extent eventExtent = getExtent();
        if (!ConfigHandler.serverRunning || !Config.getConfig(world).WORLDEDIT) {
            return eventExtent.setBlocks(region, pattern);
        }

        return processBlocks(region, new BlockReplace(this, pattern));
    }

    @Override
    public int setBlocks(Set<BlockVector3> vset, Pattern pattern) {
        Extent eventExtent = getExtent();
        if (!ConfigHandler.serverRunning || !Config.getConfig(world).WORLDEDIT) {
            return eventExtent.setBlocks(vset, pattern);
        }

        int count = 0;
        for (BlockVector3 position : vset) {
            if (pattern.apply(this, position, position)) {
                count++;
            }
        }
        return count;
    }

    private int processBlocks(Region region, RegionFunction function) {
        RegionVisitor visitor = new RegionVisitor(region, function);
        Operations.completeLegacy(visitor);
        return visitor.getAffected();
    }
}
