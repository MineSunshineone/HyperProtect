package net.coreprotect.listener.entity;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.NamespacedKey;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Vehicle;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.BlockUtils;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;

public final class VehicleDestroyListener implements Listener {

    private static final Map<UUID, PendingTntRemoval> pendingTntRemovals = new ConcurrentHashMap<>();
    private static final Set<String> ENVIRONMENTAL_VEHICLE_HAZARD_ACTORS = Set.of(
            "#fire", "#fire_tick", "#soul_fire", "#campfire", "#soul_campfire",
            "#lava", "#cactus", "#contact", "#magma_block", "#hot_floor",
            "#sweet_berry_bush", "#suffocation", "#cramming",
            "#drowning", "#fall", "#void", "#freeze", "#dryout", "#melting",
            "#starvation", "#wither_rose", "#wither_effect", "#stalagmite",
            "#falling_stalactite", "#falling_block", "#fly_into_wall");

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent event) {
        Vehicle vehicle = event.getVehicle();
        if (EntitySpawnTracking.isCoreProtectRemoval(vehicle.getUniqueId())) {
            return;
        }

        String user = EntitySpawnTracking.isPlacedEntity(vehicle) && Config.getConfig(vehicle.getWorld()).ENTITY_KILLS ? getUser(event) : null;
        if (vehicle instanceof ExplosiveMinecart) {
            deferTntRemoval(vehicle, user);
            return;
        }

        logDestruction(vehicle, user);
    }

    private static void logDestruction(Vehicle vehicle, String user) {
        InventoryChangeListener.flushEntityContainer(vehicle);

        if (EntitySpawnTracking.isPlacedEntity(vehicle) && Config.getConfig(vehicle.getWorld()).ENTITY_KILLS) {
            if (user != null && !user.isEmpty()
                    && !shouldSuppressEnvironmentalVehicleDestroy(vehicle, user, FarmControlConfig.active())) {
                Queue.queueEntityKill(user, vehicle.getLocation(), EntitySpawnTracking.serializeKillData(vehicle), vehicle.getType());
            }
        }

        if (EntitySpawnTracking.isTrackedOrPendingIdentity(vehicle)) {
            EntityInteractionListener.flushPendingInteractions(vehicle);
            Queue.queueEntitySpawnRemoved(vehicle);
            EntitySpawnTracking.clearTracking(vehicle.getUniqueId());
        }
    }

    static boolean shouldSuppressEnvironmentalVehicleDestroy(Vehicle vehicle, String user, FarmControlConfig farmConfig) {
        if (vehicle == null || farmConfig == null || farmConfig.isVehicleDestroyEnvironmental()) {
            return false;
        }
        if (!isEnvironmentalVehicleHazardActor(user)) {
            return false;
        }
        return !hasCustomName(vehicle) && !hasPassengers(vehicle) && !hasInventoryItems(vehicle);
    }

    static boolean isEnvironmentalVehicleHazardActor(String user) {
        if (user == null || !user.startsWith("#")) {
            return false;
        }
        return ENVIRONMENTAL_VEHICLE_HAZARD_ACTORS.contains(user.toLowerCase(Locale.ROOT));
    }

    private static boolean hasCustomName(Vehicle vehicle) {
        try {
            String customName = vehicle.getCustomName();
            return customName != null && !customName.isEmpty();
        }
        catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    private static boolean hasPassengers(Vehicle vehicle) {
        try {
            List<Entity> passengers = vehicle.getPassengers();
            return passengers != null && !passengers.isEmpty();
        }
        catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    private static boolean hasInventoryItems(Vehicle vehicle) {
        if (!(vehicle instanceof InventoryHolder holder)) {
            return false;
        }
        try {
            Inventory inventory = holder.getInventory();
            if (inventory == null) {
                return true;
            }
            ItemStack[] contents = inventory.getContents();
            if (contents == null) {
                return true;
            }
            for (ItemStack item : contents) {
                if (item != null && item.getAmount() > 0 && !BlockUtils.isAir(item.getType())) {
                    return true;
                }
            }
            return false;
        }
        catch (RuntimeException | LinkageError ignored) {
            // Fail closed (keep audit log) if inventory state cannot be inspected safely
            return true;
        }
    }

    static String peekPendingUser(UUID uuid) {
        PendingTntRemoval pending = uuid == null ? null : pendingTntRemovals.get(uuid);
        return pending == null ? null : pending.user;
    }

    private static void deferTntRemoval(Vehicle vehicle, String user) {
        UUID uuid = vehicle.getUniqueId();
        PendingTntRemoval pending = pendingTntRemovals.get(uuid);
        if (pending != null) {
            if (!pending.completed) {
                // Preserve player attribution already captured by VehicleDestroyEvent over fallback "#tnt"
                if (pending.user == null || pending.user.isEmpty() || pending.user.startsWith("#")
                        || (user != null && !user.isEmpty() && !user.startsWith("#"))) {
                    pending.user = user;
                }
            }
            return;
        }

        PendingTntRemoval removal = new PendingTntRemoval(vehicle, user);
        pendingTntRemovals.put(uuid, removal);
        try {
            Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), removal::completeIfDead,
                    () -> pendingTntRemovals.remove(uuid, removal), vehicle, 0);
        }
        catch (RuntimeException e) {
            pendingTntRemovals.remove(uuid, removal);
            throw e;
        }
    }

    public static boolean completeTntRemoval(Vehicle vehicle) {
        PendingTntRemoval removal = pendingTntRemovals.get(vehicle.getUniqueId());
        if (removal == null) {
            return false;
        }
        if (!removal.completed) {
            removal.completed = true;
            logDestruction(vehicle, removal.user);
        }
        return true;
    }

    static void logTntExplosion(ExplosiveMinecart vehicle) {
        if (EntitySpawnTracking.isCoreProtectRemoval(vehicle.getUniqueId())) {
            return;
        }
        deferTntRemoval(vehicle, "#tnt");
        completeTntRemoval(vehicle);
    }

    public static void cancelTntRemoval(Entity entity) {
        pendingTntRemovals.remove(entity.getUniqueId());
    }

    public static void flushPendingRemovalsForShutdown() {
        if (!ConfigHandler.isFolia) {
            pendingTntRemovals.values().forEach(PendingTntRemoval::completeIfDead);
        }
    }

    private static final class PendingTntRemoval {
        private final Vehicle vehicle;
        private String user;
        private boolean completed;

        private PendingTntRemoval(Vehicle vehicle, String user) {
            this.vehicle = vehicle;
            this.user = user;
        }

        private void completeIfDead() {
            if (pendingTntRemovals.remove(vehicle.getUniqueId(), this) && !completed && vehicle.isDead()) {
                logDestruction(vehicle, user);
            }
        }
    }

    static String getUser(VehicleDestroyEvent event) {
        Entity attacker = event.getAttacker();
        if (attacker != null) {
            return EntityUtils.getBreakUser(attacker, "#environment");
        }
        // The vehicle's last damage can refer to a previous hit. Prefer the source of this
        // destruction and never infer a suppressible cause just from a nearby hazard.
        DamageSource source;
        try {
            source = event.getDamageSource();
        }
        catch (NoSuchMethodError | UnsupportedOperationException legacy) {
            return legacyDamageUser(event.getVehicle().getLastDamageCause());
        }
        if (source == null) {
            return "#environment";
        }
        Entity direct = source.getDirectEntity();
        if (direct == null && FarmControlConfig.active().isIndirectPlayerAttribution()) {
            direct = source.getCausingEntity();
        }
        if (direct != null) {
            return EntityUtils.getBreakUser(direct, "#environment");
        }
        var type = source.getDamageType();
        return type != null ? damageActor(type.getKey()) : "#environment";
    }

    static String damageActor(NamespacedKey type) {
        if (type == null || !NamespacedKey.MINECRAFT.equals(type.getNamespace())) {
            return "#environment";
        }
        return switch (type.getKey()) {
            case "explosion", "player_explosion", "bad_respawn_point" -> "#explosion";
            case "in_fire", "on_fire" -> "#fire";
            case "in_wall" -> "#suffocation";
            case "drown" -> "#drowning";
            case "out_of_world" -> "#void";
            case "dry_out" -> "#dryout";
            case "starve" -> "#starvation";
            case "wither" -> "#wither_effect";
            case "hot_floor" -> "#magma_block";
            case "cactus", "lava", "campfire", "sweet_berry_bush", "cramming", "fall", "freeze",
                    "stalagmite", "falling_stalactite", "falling_block", "fly_into_wall", "magic" -> "#" + type.getKey();
            default -> "#environment";
        };
    }

    private static String legacyDamageUser(EntityDamageEvent damage) {
        if (damage == null) {
            return "#environment";
        }
        String user = EntityUtils.getBreakUser(EntityUtils.getDamager(damage), null);
        if (user != null) {
            return user;
        }
        // A legacy last-hit hint is not sufficient evidence to discard a destruction.
        return switch (damage.getCause()) {
            case BLOCK_EXPLOSION, ENTITY_EXPLOSION -> "#explosion";
            case MAGIC -> "#magic";
            default -> "#environment";
        };
    }
}
