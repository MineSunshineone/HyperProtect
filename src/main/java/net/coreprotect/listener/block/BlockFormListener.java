package net.coreprotect.listener.block;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.EntityBlockFormEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.thread.CacheHandler;

public final class BlockFormListener extends Queue implements Listener {

    private static final BlockFace[] ADJACENT_LIQUID_FACES = { BlockFace.EAST, BlockFace.WEST, BlockFace.SOUTH, BlockFace.NORTH, BlockFace.UP, BlockFace.DOWN };

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockForm(BlockFormEvent event) {
        if (event.isCancelled() || event instanceof EntityBlockFormEvent) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        // Fix B4: respect block-place: false
        if (!config.BLOCK_PLACE) {
            return;
        }

        BlockState newState = event.getNewState();
        Material newType = newState.getType();
        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();
        boolean isLiquidForm = isLiquidFormation(block, newType);
        FarmControlConfig farmConfig = FarmControlConfig.active();
        // Disabling attribution must not turn unknown logging into an alternate generator log.
        if (isLiquidForm && isLiquidFormationDisabled(config, farmConfig)) {
            return;
        }
        if (config.LIQUID_TRACKING && isLiquidForm && tryHandleTrackedLiquidForm(world, block, newState, newType, farmConfig, x, y, z)) {
            return;
        }
        if (config.UNKNOWN_LOGGING && CacheHandler.getBlockSourceActor(world, x, y, z).isEmpty()) {
            queueAllowedFormation("#unknown", world, block, newState, newType, x, y, z);
        }
    }

    private static boolean isLiquidFormation(Block block, Material newType) {
        return newType == Material.OBSIDIAN
                || newType == Material.COBBLESTONE
                || newType == Material.STONE
                || newType == Material.BASALT
                || "BRITTLE_ICE".equals(newType.name())
                || block.getType().name().endsWith("_CONCRETE_POWDER")
                || newType.name().endsWith("_CONCRETE");
    }

    private static boolean isLiquidFormationDisabled(Config config, FarmControlConfig farmConfig) {
        boolean noLiquidFlow = !config.WATER_FLOW && !config.LAVA_FLOW;
        boolean noGeneratorLogging = !config.LIQUID_TRACKING && !farmConfig.isCobbleGenerator();
        return noLiquidFlow || noGeneratorLogging;
    }

    private static boolean tryHandleTrackedLiquidForm(World world, Block block, BlockState newState, Material newType, FarmControlConfig farmConfig, int x, int y, int z) {
        long now = System.currentTimeMillis();
        long maxAge = farmConfig.getLiquidTrackingMaxAgeMillis();
        String actor = findLiquidFormationActor(world, x, y, z, newType, now, maxAge);
        if (!shouldLogFormation(farmConfig.isCobbleGenerator(), actor)) {
            return true;
        }
        if (actor.isEmpty()) {
            return false;
        }
        // Fix B4: POINT revisit hotspot control — griefer cobble mountains (new coords) are 100% logged;
        // cobble/basalt/obsidian generators repeating on the same coordinate are suppressed.
        queueAllowedFormation(actor, world, block, newState, newType, x, y, z);
        return true;
    }

    private static String findLiquidFormationActor(World world, int x, int y, int z, Material newType, long now, long maxAge) {
        String actor = resolveSourceActor(CacheHandler.getBlockSourceEntry(world, x, y, z), newType, now, maxAge);
        if (isPlayerActor(actor)) {
            return actor;
        }
        for (BlockFace face : ADJACENT_LIQUID_FACES) {
            String candidate = resolveSourceActor(CacheHandler.getBlockSourceEntry(world,
                    x + face.getModX(), y + face.getModY(), z + face.getModZ()), now, maxAge);
            if (isPlayerActor(candidate)) {
                return candidate;
            }
            if (actor.isEmpty() && !candidate.isEmpty()) {
                actor = candidate;
            }
        }
        return actor;
    }

    private static boolean isPlayerActor(String actor) {
        return !actor.isEmpty() && !actor.startsWith("#");
    }

    private static void queueAllowedFormation(String actor, World world, Block block, BlockState newState, Material newType, int x, int y, int z) {
        if (FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, actor, world, x, y, z, newType) != FarmControlEngine.Decision.ALLOW) {
            return;
        }
        BlockState before = block.getState();
        Queue.queueBlockPlace(actor, before, block.getType(), before, newType, -1, 0, newState.getBlockData().getAsString());
    }

    static boolean shouldLogFormation(boolean logGenerators, String actor) {
        return logGenerators || (!actor.isEmpty() && !actor.startsWith("#"));
    }

    static String resolveSourceActor(CacheHandler.BlockSourceEntry entry, long now, long maxAge) {
        return resolveSourceActor(entry, null, now, maxAge);
    }

    static String resolveSourceActor(CacheHandler.BlockSourceEntry entry, Material newType, long now, long maxAge) {
        if (entry == null || entry.material() == null) {
            return "";
        }
        Material mat = entry.material();
        if (mat == Material.WATER || mat == Material.LAVA) {
            return BlockFromToListener.resolveLiquidActor(entry, mat, now, maxAge);
        }
        // Concrete powder placed by a player into natural water keeps player attribution
        if (newType != null && newType.name().endsWith("_CONCRETE") && mat.name().endsWith("_CONCRETE_POWDER")
                && mat.name().equals(newType.name() + "_POWDER") && entry.hasFreshPlayer(now, maxAge)) {
            return entry.actor();
        }
        return "";
    }
}
