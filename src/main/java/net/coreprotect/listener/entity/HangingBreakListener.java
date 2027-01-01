package net.coreprotect.listener.entity;

import org.bukkit.block.Block;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Painting;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingBreakEvent.RemoveCause;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Lookup;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.entity.HangingUtil;

public final class HangingBreakListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onHangingBreak(HangingBreakEvent event) {
        if (event instanceof HangingBreakByEntityEvent || event.isCancelled()) {
            return;
        }
        Hanging entity = event.getEntity();
        RemoveCause cause = event.getCause();
        if (!HangingUtil.isSupportedDecoration(entity) || !isSupportedRemoveCause(cause)) {
            return;
        }

        Block block = entity.getLocation().getBlock();
        BreakAttribution attribution = resolveBreakAttribution(entity, block, cause);

        Config entityWorldConfig = Config.getConfig(entity.getWorld());
        if (entity instanceof ItemFrame && entityWorldConfig.ITEM_TRANSACTIONS && entityWorldConfig.CONTAINER_TRANSACTIONS) {
            HangingUtil.logFrameItemRemoval((ItemFrame) entity, attribution.user(), attribution.logDrops());
        }
        if (Config.getConfig(block.getWorld()).NATURAL_BREAK) {
            logNaturalHangingBreak(entity, block, attribution.attachedBlock(), attribution.user());
        }
    }

    private static boolean isSupportedRemoveCause(RemoveCause cause) {
        return cause == RemoveCause.EXPLOSION || cause == RemoveCause.PHYSICS || cause == RemoveCause.OBSTRUCTION;
    }

    private static BreakAttribution resolveBreakAttribution(Hanging entity, Block block, RemoveCause cause) {
        if (cause == RemoveCause.EXPLOSION) {
            return new BreakAttribution(null, "#explosion", false);
        }
        Block attachedBlock = block.getRelative(entity.getAttachedFace());
        String removed = Lookup.whoRemovedCache(attachedBlock.getState());
        if (!removed.isEmpty()) {
            return new BreakAttribution(attachedBlock, removed, true);
        }
        String fallbackUser = cause == RemoveCause.PHYSICS ? "#physics" : "#obstruction";
        return new BreakAttribution(attachedBlock, fallbackUser, false);
    }

    private static void logNaturalHangingBreak(Hanging entity, Block block, Block attachedBlock, String user) {
        int artId = HangingUtil.getArtId(entity);
        if (artId < 0 && entity instanceof Painting) {
            String artName = MaterialUtils.getPaintingArtName((Painting) entity);
            if (artName != null && !artName.isEmpty()) {
                Queue.queueNaturalBlockBreak(user, block.getState(), attachedBlock, HangingUtil.getMaterial(entity), HangingUtil.getFacingData(entity), -1, artName);
                return;
            }
            Queue.queueNaturalBlockBreak(user, block.getState(), attachedBlock, HangingUtil.getMaterial(entity), HangingUtil.getFacingData(entity), 0);
            return;
        }
        Queue.queueNaturalBlockBreak(user, block.getState(), attachedBlock, HangingUtil.getMaterial(entity), HangingUtil.getFacingData(entity), artId);
    }

    private record BreakAttribution(Block attachedBlock, String user, boolean logDrops) {
    }
}
