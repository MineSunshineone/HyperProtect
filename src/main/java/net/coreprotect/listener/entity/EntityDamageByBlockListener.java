package net.coreprotect.listener.entity;

import java.util.Locale;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.entity.HangingUtil;

public final class EntityDamageByBlockListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityDamageByBlock(EntityDamageByBlockEvent event) {
        Entity entity = event.getEntity();
        if (!isSupportedEntity(entity)) {
            return;
        }

        Block damager = event.getDamager();
        if (damager == null || damager.getType() == Material.MAGMA_BLOCK) {
            return;
        }

        if (event.isCancelled() || entity.isInvulnerable() || entity.isDead()) {
            return;
        }

        Block block = entity.getLocation().getBlock();
        String user = "#" + damager.getType().name().toLowerCase(Locale.ROOT);
        if (user.contains("tnt")) {
            user = "#tnt";
        }

        handleDamagedEntity(event, entity, block, user);
    }

    private static boolean isSupportedEntity(Entity entity) {
        return entity instanceof ItemFrame || entity instanceof ArmorStand || entity instanceof EnderCrystal;
    }

    private static void handleDamagedEntity(EntityDamageByBlockEvent event, Entity entity, Block block, String user) {
        Config worldConfig = Config.getConfig(entity.getWorld());
        if (entity instanceof ItemFrame frame) {
            handleItemFrameDamage(event, frame, user, worldConfig);
        }
        else if (entity instanceof ArmorStand armorStand) {
            handleArmorStandDamage(event, armorStand, block, user, worldConfig);
        }
        else if (entity instanceof EnderCrystal crystal && Config.getConfig(entity.getWorld()).BLOCK_BREAK) {
            Queue.queueBlockBreak(user, block.getState(), Material.END_CRYSTAL, null, crystal.isShowingBottom() ? 1 : 0);
        }
    }

    private static void handleItemFrameDamage(EntityDamageByBlockEvent event, ItemFrame frame, String user, Config worldConfig) {
        if (!worldConfig.ITEM_TRANSACTIONS || !worldConfig.CONTAINER_TRANSACTIONS) {
            return;
        }
        DamageCause cause = event.getCause();
        if (!frame.isFixed() && cause != DamageCause.BLOCK_EXPLOSION && cause != DamageCause.ENTITY_EXPLOSION) {
            HangingUtil.logFrameItemRemoval(frame, user, false);
        }
    }

    private static void handleArmorStandDamage(EntityDamageByBlockEvent event, ArmorStand armorStand, Block block, String user, Config worldConfig) {
        if (!worldConfig.ITEM_TRANSACTIONS || !worldConfig.CONTAINER_TRANSACTIONS) {
            return;
        }
        double finalDamage = event.getFinalDamage();
        if (finalDamage > 0.0D && finalDamage >= armorStand.getHealth()) {
            ItemStack[] contents = ItemUtils.getContainerContents(Material.ARMOR_STAND, armorStand, block.getLocation());
            EntityDeathListener.trackArmorStandBreak(armorStand, event, user, contents);
        }
    }

}
