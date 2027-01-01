package net.coreprotect.listener.world;

import java.util.Locale;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.PortalCreateEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.WorldUtils;

public final class PortalCreateListener extends Queue implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onPortalCreate(PortalCreateEvent event) {
        World world = event.getWorld();
        if (event.isCancelled() || !Config.getConfig(world).PORTALS) {
            return;
        }

        String user = resolveActor(event);
        for (BlockState blockState : event.getBlocks()) {
            if (!WorldUtils.ownsBlock(world, blockState.getX(), blockState.getZ())) continue;
            Material type = blockState.getType();
            BlockState oldBlock = blockState.getBlock().getState();
            if (oldBlock.getType() == type && oldBlock.getBlockData().equals(blockState.getBlockData())) {
                continue;
            }

            if (BlockUtils.isAir(type)) {
                Queue.queueBlockBreak(user, oldBlock, oldBlock.getType(), oldBlock.getBlockData().getAsString(), 0);
            }
            else {
                Queue.queueBlockPlace(user, blockState, oldBlock.getType(), oldBlock, type, -1, 0, blockState.getBlockData().getAsString());
            }
        }
    }

    private static String resolveActor(PortalCreateEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player) {
            return entity.getName();
        }
        if (entity != null) {
            String resolved = EntityUtils.getBreakUser(entity, null);
            return resolved != null ? resolved : "#" + entity.getType().name().toLowerCase(Locale.ROOT);
        }
        FarmControlConfig config = FarmControlConfig.active();
        if (event.getReason() != PortalCreateEvent.CreateReason.FIRE || !config.isIndirectPlayerAttribution()) {
            return "#portal";
        }
        return resolveFirePortalActor(event.getWorld(), event.getBlocks(), config.getFireTrackingMaxAgeMillis());
    }

    private static String resolveFirePortalActor(World world, Iterable<BlockState> blocks, long maxAgeMillis) {
        String candidate = null;
        long now = System.currentTimeMillis();
        for (BlockState block : blocks) {
            if (!isPortalFireCandidateType(block.getType())) {
                continue;
            }
            String fireActor = resolveLiveFireBlockActor(world, block, now, maxAgeMillis);
            if (fireActor == null) {
                continue;
            }
            if (fireActor.isEmpty() || (candidate != null && !candidate.equals(fireActor))) {
                return "#portal";
            }
            candidate = fireActor;
        }
        return candidate == null ? "#portal" : candidate;
    }

    private static boolean isPortalFireCandidateType(Material type) {
        return type == Material.NETHER_PORTAL || type == Material.FIRE || type == Material.SOUL_FIRE;
    }

    private static String resolveLiveFireBlockActor(World world, BlockState block, long now, long maxAgeMillis) {
        if (!WorldUtils.ownsBlock(world, block.getX(), block.getZ())) {
            return "";
        }
        Material live = block.getBlock().getType();
        if (live != Material.FIRE && live != Material.SOUL_FIRE) {
            return null;
        }
        var entry = CacheHandler.getBlockSourceEntry(world, block.getX(), block.getY(), block.getZ());
        if (entry == null || entry.material() != live || !entry.hasFreshPlayer(now, maxAgeMillis)) {
            return "";
        }
        return entry.actor() == null ? "" : entry.actor();
    }
}
