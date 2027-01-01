package net.coreprotect.listener.player;

import java.util.Objects;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Trident;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.projectiles.ProjectileSource;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.logger.ItemLogger;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;

public final class ProjectileLaunchListener implements Listener {

    public static void playerLaunchProjectile(Location location, String user, ItemStack itemStack, int amount, int delay, int offset, int action) {
        if (!Config.getConfig(location.getWorld()).ITEM_DROPS || itemStack == null) {
            return;
        }

        itemStack = itemStack.clone();
        if (amount > 0) {
            itemStack.setAmount(amount);
        }

        int time = (int) (System.currentTimeMillis() / 1000L) + delay;
        Queue.queuePendingItems(user, location, time, offset, action == ItemLogger.ITEM_SHOOT ? ItemLogger.ITEM_SHOOT : ItemLogger.ITEM_THROW, itemStack);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityShootBow(EntityShootBowEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        ItemStack bow = event.getBow();
        if (bow == null || bow.getType() != Material.BOW) {
            return;
        }

        Player player = (Player) event.getEntity();
        World world = player.getWorld();
        Location location = player.getLocation();
        String relativeBlockKey = world.getName() + "-" + location.getBlockX() + "-" + (location.getBlockY() + 1) + "-" + location.getBlockZ();
        String blockKey = world.getName() + "-" + location.getBlockX() + "-" + (location.getBlockY() + 2) + "-" + location.getBlockZ();
        Object[] keys = new Object[] { System.currentTimeMillis(), relativeBlockKey, blockKey, bow.clone(), world.getUID() };
        ConfigHandler.entityBlockMapper.put(player.getName(), keys);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onProjectileLaunch(ProjectileLaunchEvent event) {
        Projectile projectile = event.getEntity();
        Player player = resolveLaunchingPlayer(projectile);
        if (player == null) {
            return;
        }

        String name = player.getName();
        Object[] launch = ConfigHandler.entityBlockMapper.get(name);
        Location location = projectile.getLocation();
        if (!isValidLaunchMapping(launch, location)) {
            return;
        }

        ItemStack held = (ItemStack) launch[3];
        Material heldType = held.getType();
        boolean bow = heldType == Material.BOW || heldType == Material.CROSSBOW;
        boolean rocket = projectile instanceof Firework;
        if (!matchesHeldProjectile(projectile, heldType, bow, rocket)) {
            return;
        }
        if (!ConfigHandler.entityBlockMapper.remove(name, launch)) {
            return;
        }

        ItemStack item = bow ? getAmmunition(projectile, held) : held;
        int action = (bow || rocket) ? ItemLogger.ITEM_SHOOT : ItemLogger.ITEM_THROW;
        playerLaunchProjectile(location, name, item, 1, 1, 0, action);
    }

    private static Player resolveLaunchingPlayer(Projectile projectile) {
        ProjectileSource shooter = projectile.getShooter();
        if (shooter == null && projectile instanceof Firework firework) {
            shooter = PaperAdapter.ADAPTER.getFireworkRider(firework);
        }
        return shooter instanceof Player player ? player : null;
    }

    private static boolean isValidLaunchMapping(Object[] launch, Location location) {
        return launch != null
                && launch.length >= 5
                && location != null
                && location.getWorld() != null
                && Objects.equals(location.getWorld().getUID(), launch[4]);
    }

    private static boolean matchesHeldProjectile(Projectile projectile, Material heldType, boolean bow, boolean rocket) {
        if (bow) {
            boolean arrow = projectile instanceof AbstractArrow && !(projectile instanceof Trident);
            return arrow || (heldType == Material.CROSSBOW && rocket);
        }
        Material launchedType = EntityUtils.getEntityMaterial(projectile);
        return launchedType == heldType || (launchedType == Material.SPLASH_POTION && heldType == Material.LINGERING_POTION);
    }

    private static ItemStack getAmmunition(Projectile projectile, ItemStack bow) {
        AbstractArrow arrow = projectile instanceof AbstractArrow ? (AbstractArrow) projectile : null;
        if (arrow != null) {
            ItemStack nativeItem = BukkitAdapter.ADAPTER.getArrowItem(arrow);
            if (nativeItem != null && !BlockUtils.isAir(nativeItem.getType())) {
                return nativeItem;
            }
        }
        if (bow.getType() == Material.CROSSBOW) {
            ItemMeta meta = bow.getItemMeta();
            if (meta instanceof CrossbowMeta) {
                for (ItemStack charged : ((CrossbowMeta) meta).getChargedProjectiles()) {
                    if ((charged.getType() == Material.FIREWORK_ROCKET) == (arrow == null)) {
                        return charged;
                    }
                }
            }
        }
        return arrow == null ? null : PlayerPickupArrowListener.getArrowType(arrow);
    }

}
