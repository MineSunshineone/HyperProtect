package net.coreprotect.listener.entity;

import java.util.UUID;

import org.bukkit.World;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.EnderDragonPart;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Wither;
import org.bukkit.entity.WitherSkull;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.projectiles.BlockProjectileSource;
import org.bukkit.projectiles.ProjectileSource;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.listener.block.BlockExplodeListener;
import net.coreprotect.utility.EntityUtils;

public final class EntityExplodeListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityExplode(EntityExplodeEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Entity entity = event.getEntity();

        // Fix B11: only log TNT minecart destruction AFTER verifying the explosion was not cancelled.
        if (entity instanceof ExplosiveMinecart) {
            VehicleDestroyListener.logTntExplosion((ExplosiveMinecart) entity);
        }

        if (!BukkitAdapter.ADAPTER.shouldLogExplosion(event)) {
            return;
        }

        World world = event.getLocation().getWorld();
        String user = getExplosionUser(entity);
        Config config = Config.getConfig(world);

        boolean log = config.EXPLOSIONS;
        if ((user.equals("#enderdragon") || user.equals("#wither"))
                && (!config.ENTITY_CHANGE || !FarmControlConfig.active().isEntityChangeAllowed(user))) {
            log = false;
        }

        if (log) {
            UUID witherUuid = resolveWitherUuid(entity);
            BlockExplodeListener.processBlockExplode(user, world, event.blockList(), witherUuid);
        }
    }

    private static UUID resolveWitherUuid(Entity entity) {
        if (entity instanceof Wither) {
            return entity.getUniqueId();
        }
        if (entity instanceof WitherSkull) {
            ProjectileSource shooter = ((WitherSkull) entity).getShooter();
            if (shooter instanceof Wither) {
                return ((Wither) shooter).getUniqueId();
            }
        }
        return null;
    }

    static String getExplosionUser(Entity entity) {
        FarmControlConfig farmConfig = FarmControlConfig.active();
        boolean indirect = farmConfig.isIndirectPlayerAttribution() && farmConfig.isExplosionPlayerAttribution();
        if (entity instanceof TNTPrimed) {
            return resolveTntExplosionUser(entity, indirect);
        }
        if (entity instanceof ExplosiveMinecart minecart) {
            return resolveMinecartExplosionUser(minecart, indirect);
        }
        if (entity instanceof Fireball fireball) {
            return resolveFireballExplosionUser(fireball);
        }
        if (entity instanceof EnderDragon || entity instanceof EnderDragonPart) {
            return "#enderdragon";
        }
        if (entity instanceof EnderCrystal crystal) {
            return resolveEndCrystalExplosionUser(crystal, indirect);
        }
        if (entity instanceof Creeper creeper) {
            return indirect ? EntityUtils.getBreakUser(creeper.getIgniter(), "#creeper") : "#creeper";
        }

        String user = EntityUtils.getEntityTypeUser(entity);
        return user == null ? "#explosion" : user;
    }

    private static String resolveTntExplosionUser(Entity entity, boolean indirect) {
        if (indirect) {
            Entity source = EntityUtils.getEntitySource(entity);
            if (source instanceof Player) {
                return source.getName();
            }
        }
        return "#tnt";
    }

    private static String resolveMinecartExplosionUser(ExplosiveMinecart minecart, boolean indirect) {
        if (indirect) {
            String pending = VehicleDestroyListener.peekPendingUser(minecart.getUniqueId());
            if (pending != null && !pending.isEmpty() && !pending.startsWith("#")) {
                return pending;
            }
        }
        return "#tnt";
    }

    private static String resolveFireballExplosionUser(Fireball fireball) {
        String user = EntityUtils.getLivingProjectileShooterUser(fireball);
        if (user != null) {
            return user;
        }
        if (fireball.getShooter() instanceof BlockProjectileSource) {
            return "#dispenser";
        }
        return fireball instanceof WitherSkull ? "#wither" : "#explosion";
    }

    private static String resolveEndCrystalExplosionUser(EnderCrystal crystal, boolean indirect) {
        if (!indirect) {
            return "#end_crystal";
        }
        String user = EntityUtils.getBreakUser(crystal, "#end_crystal");
        return (user == null || user.isEmpty() || "#ender_crystal".equals(user)) ? "#end_crystal" : user;
    }
}
