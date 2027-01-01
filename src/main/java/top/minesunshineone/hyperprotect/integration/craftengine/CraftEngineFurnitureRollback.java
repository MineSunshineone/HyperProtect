package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.bukkit.Location;
import org.bukkit.World;

import net.coreprotect.CoreProtect;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.thread.Scheduler;

/**
 * Folia-safe rollback coordinator for CraftEngine custom furniture.
 *
 * <p>Verifies region ownership before mutating furniture entities; if a furniture's exact
 * coordinates cross into a neighboring chunk/region, dispatches cleanly via {@link Scheduler#runTask}.
 */
public final class CraftEngineFurnitureRollback {

    private CraftEngineFurnitureRollback() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Applies a furniture rollback or restore action.
     *
     * @param world            target Bukkit world
     * @param blockDataString  encoded 7-segment (or legacy 6-segment) furniture marker
     * @param meta             optional deserialized {@code co_block.meta} containing {@code ce_furniture_pdc}
     * @param remove           {@code true} to remove existing furniture; {@code false} to place/restore it
     * @param clearInventories when removing, clears virtual storage/display items before removal
     * @return true only for a confirmed mutation on the current owner; never fires and forgets
     */
    public static boolean apply(World world, String blockDataString, List<Object> meta, boolean remove, boolean clearInventories) {
        return applyAsync(world, blockDataString, meta, remove, clearInventories, null).getNow(false);
    }

    /** A null admission callback requests owned-only execution; that path never schedules or waits. */
    public static CompletableFuture<Boolean> applyAsync(World world, String blockDataString, List<Object> meta,
            boolean remove, boolean clearInventories, BooleanSupplier admission) {
        if (world == null || !CraftEngineBridge.isAvailable()) {
            return CompletableFuture.completedFuture(false);
        }
        var parsed = CraftEngineFurnitureData.parse(blockDataString);
        if (parsed == null) {
            return CompletableFuture.completedFuture(false);
        }
        Location target = new Location(world, parsed.x(), parsed.y(), parsed.z(), parsed.yaw(), parsed.pitch());
        byte[] pdc = remove ? null : CraftEngineFurnitureData.extractPdcMeta(meta);
        int x = target.getBlockX();
        int z = target.getBlockZ();
        boolean owned = WorldUtils.ownsBlock(world, x, z);
        if (!owned && admission == null) {
            return CompletableFuture.completedFuture(false);
        }
        var result = new CompletableFuture<Boolean>();
        Runnable mutate = () -> {
            try {
                boolean allowed = canExecuteMutation(world, x, z, owned, admission);
                result.complete(allowed && executeNow(target, parsed, pdc, remove, clearInventories));
            }
            catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        };
        if (owned) {
            mutate.run();
            return result;
        }
        return scheduleCrossRegionMutation(target, mutate, result);
    }

    private static boolean canExecuteMutation(World world, int x, int z, boolean ownedOnEntry, BooleanSupplier admission) {
        boolean readyOnThread = ownedOnEntry || (WorldUtils.ownsBlock(world, x, z) && world.isChunkLoaded(x >> 4, z >> 4));
        return readyOnThread && (admission == null || admission.getAsBoolean());
    }

    private static CompletableFuture<Boolean> scheduleCrossRegionMutation(
            Location target,
            Runnable mutate,
            CompletableFuture<Boolean> result) {
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null) {
            return CompletableFuture.completedFuture(false);
        }
        try {
            Scheduler.scheduleSyncDelayedTask(plugin, mutate, () -> result.complete(false), target, 0);
        }
        catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    private static boolean executeNow(Location target, CraftEngineFurnitureData.ParsedFurniture parsed, byte[] pdcBytes, boolean remove, boolean clearInventories) {
        if (remove) {
            return CraftEngineBridge.removeFurniture(target, parsed.id(), clearInventories);
        }
        return CraftEngineBridge.placeFurniture(target, parsed.id(), parsed.variant(), pdcBytes);
    }
}
