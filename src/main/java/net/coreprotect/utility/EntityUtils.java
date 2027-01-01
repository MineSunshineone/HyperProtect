package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.Material;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.EvokerFangs;
import org.bukkit.entity.LightningStrike;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.ThrowableProjectile;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.projectiles.BlockProjectileSource;
import org.bukkit.projectiles.ProjectileSource;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;

public class EntityUtils {

    private static final String MINECRAFT_NAMESPACE = "minecraft:";
    private static final Map<String, EntityType> ENTITY_TYPES = entityTypes();

    private EntityUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static String getEntityUser(Entity entity) {
        if (FarmControlConfig.active().isIndirectPlayerAttribution() && entity instanceof Tameable) {
            Tameable tameable = (Tameable) entity;
            if (tameable.isTamed()) {
                AnimalTamer owner = tameable.getOwner();
                if (owner != null && owner.getName() != null && !owner.getName().isEmpty()) {
                    return owner.getName();
                }
            }
        }
        Entity source = getEntitySource(entity);
        if (isBlockProjectileSource(source)) {
            return "#dispenser";
        }
        return getDirectEntityUser(source);
    }

    private static boolean isBlockProjectileSource(Entity entity) {
        if (entity instanceof Projectile) {
            return ((Projectile) entity).getShooter() instanceof BlockProjectileSource;
        }
        if (entity instanceof AreaEffectCloud) {
            return ((AreaEffectCloud) entity).getSource() instanceof BlockProjectileSource;
        }
        return false;
    }

    public static String getDirectEntityUser(Entity entity) {
        if (entity instanceof Player) {
            return entity.getName();
        }
        return getEntityTypeUser(entity);
    }

    public static String getEntityTypeUser(Entity entity) {
        if (entity == null) {
            return null;
        }

        EntityType type = entity.getType();
        return type == null ? null : "#" + type.name().toLowerCase(Locale.ROOT);
    }

    public static String getLivingProjectileShooterUser(Projectile projectile) {
        ProjectileSource shooter = projectile.getShooter();
        return shooter instanceof LivingEntity ? getDirectEntityUser((LivingEntity) shooter) : null;
    }

    public static Entity getDamager(EntityDamageEvent damage) {
        if (!FarmControlConfig.active().isIndirectPlayerAttribution()) {
            return damage instanceof EntityDamageByEntityEvent hit ? hit.getDamager() : null;
        }
        if (damage != null) {
            try {
                org.bukkit.damage.DamageSource source = damage.getDamageSource();
                if (source != null) {
                    Entity direct = source.getDirectEntity();
                    if (direct instanceof TNTPrimed) {
                        return direct;
                    }
                    Entity causing = source.getCausingEntity();
                    if (causing != null) {
                        return causing;
                    }
                    if (direct != null) {
                        return direct;
                    }
                }
            }
            catch (NoSuchMethodError | UnsupportedOperationException ignored) {
            }
        }
        return damage instanceof EntityDamageByEntityEvent hit ? hit.getDamager() : null;
    }

    public static Entity getEntitySource(Entity entity) {
        boolean indirect = FarmControlConfig.active().isIndirectPlayerAttribution();
        Entity current = entity;
        Entity firstTnt = null;
        for (int depth = 0; depth < 4 && current != null; depth++) {
            if (indirect && current instanceof TNTPrimed && firstTnt == null) {
                firstTnt = current;
            }
            Entity next = resolveNextEntitySource(current, indirect);
            if (next == null || next == current) {
                break;
            }
            current = next;
        }
        // Preserve TNT as the cause unless the bounded chain actually reaches a player.
        return firstTnt != null && !(current instanceof Player) ? firstTnt : current;
    }

    private static Entity resolveNextEntitySource(Entity current, boolean indirect) {
        if (current instanceof Projectile) {
            ProjectileSource shooter = ((Projectile) current).getShooter();
            return shooter instanceof Entity ? (Entity) shooter : null;
        }
        return indirect ? resolveIndirectEntitySource(current) : null;
    }

    private static Entity resolveIndirectEntitySource(Entity current) {
        if (current instanceof AreaEffectCloud) {
            ProjectileSource source = ((AreaEffectCloud) current).getSource();
            return source instanceof Entity ? (Entity) source : null;
        }
        if (current instanceof TNTPrimed) {
            return ((TNTPrimed) current).getSource();
        }
        if (current instanceof EnderCrystal) {
            return getDamager(current.getLastDamageCause());
        }
        if (current instanceof Tameable) {
            return resolveTameableOwner((Tameable) current);
        }
        if (current instanceof EvokerFangs) {
            return ((EvokerFangs) current).getOwner();
        }
        if (current instanceof LightningStrike) {
            return ((LightningStrike) current).getCausingPlayer();
        }
        return null;
    }

    private static Entity resolveTameableOwner(Tameable tameable) {
        if (tameable.isTamed() && tameable.getOwner() instanceof Entity) {
            return (Entity) tameable.getOwner();
        }
        return null;
    }

    public static String getBreakUser(Entity entity, String fallback) {
        String user = getEntityUser(entity);
        if (user == null) {
            return fallback;
        }
        switch (user) {
            case "#primed_tnt":
            case "#tnt":
            case "#tnt_minecart":
            case "#minecart_tnt":
                return "#tnt";
            case "#ender_dragon":
            case "#ender_dragon_part":
                return "#enderdragon";
            case "#wither_skull":
                return "#wither";
            case "#wind_charge":
                return "#windcharge";
            case "#breeze_wind_charge":
                return "#breezewindcharge";
            case "#lightning_bolt":
                return "#lightning";
            default:
                return user;
        }
    }

    public static int getEntityId(EntityType type) {
        if (type == null) {
            return -1;
        }

        return getEntityId(type.name(), true);
    }

    public static int getEntityId(String name, boolean internal) {
        name = name.toLowerCase(Locale.ROOT).trim();
        return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.ENTITIES, name, internal);
    }

    public static Material getEntityMaterial(final Entity entity) {
        if (entity instanceof ThrowableProjectile) {
            ItemStack item = ((ThrowableProjectile) entity).getItem();
            if (item != null) {
                return item.getType();
            }
        }

        return getEntityMaterial(entity.getType());
    }

    public static Material getEntityMaterial(EntityType type) {
        switch (type.name()) {
            case "ARMOR_STAND":
                return Material.ARMOR_STAND;
            case "ITEM_FRAME":
                return Material.ITEM_FRAME;
            case "END_CRYSTAL":
            case "ENDER_CRYSTAL":
                return Material.END_CRYSTAL;
            case "ENDER_PEARL":
                return Material.ENDER_PEARL;
            case "POTION":
            case "SPLASH_POTION":
                return Material.SPLASH_POTION;
            case "LINGERING_POTION":
                return Material.getMaterial("LINGERING_POTION");
            case "EXPERIENCE_BOTTLE":
            case "THROWN_EXP_BOTTLE":
                return Material.EXPERIENCE_BOTTLE;
            case "TRIDENT":
                return Material.TRIDENT;
            case "FIREWORK_ROCKET":
            case "FIREWORK":
                return Material.FIREWORK_ROCKET;
            case "EGG":
                return Material.EGG;
            case "SNOWBALL":
                return Material.SNOWBALL;
            case "ICE_BALL":
                return Material.getMaterial("ICE_BALL");
            case "WIND_CHARGE":
                return Material.valueOf("WIND_CHARGE");
            default:
                return BukkitAdapter.ADAPTER.getFrameType(type);
        }
    }

    public static String getEntityName(int id) {
        // Internal ID pulled from DB
        String entityName = ConfigHandler.getIdentifierValue(ConfigHandler.CacheType.ENTITIES, id);
        return entityName == null ? "" : entityName;
    }

    public static EntityType getEntityType(int id) {
        return getEntityType(id, null);
    }

    public static EntityType getEntityType(int id, String boatVariant) {
        String name = entityKey(getEntityName(id));
        if (BukkitAdapter.ADAPTER != null && ("boat".equals(name) || "chest_boat".equals(name))) {
            return BukkitAdapter.ADAPTER.resolveStoredBoatType("chest_boat".equals(name), boatVariant);
        }
        return ENTITY_TYPES.getOrDefault(name, EntityType.UNKNOWN);
    }

    public static EntityType getEntityType(String name) {
        return ENTITY_TYPES.get(entityKey(name));
    }

    public static List<Integer> getEntityIds(EntityType type) {
        if (type == null) {
            return List.of();
        }
        List<Integer> ids = new ArrayList<>();
        Map<String, Integer> entities = ConfigHandler.entities;
        synchronized (entities) {
            for (Map.Entry<String, Integer> entry : entities.entrySet()) {
                if (getEntityType(entry.getKey()) == type) {
                    ids.add(entry.getValue());
                }
            }
        }
        return ids;
    }

    private static String entityKey(String name) {
        String key = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return key.startsWith(MINECRAFT_NAMESPACE) ? key.substring(MINECRAFT_NAMESPACE.length()) : key;
    }

    private static Map<String, EntityType> entityTypes() {
        Map<String, EntityType> types = new HashMap<>();
        for (EntityType type : EntityType.values()) {
            if (type != EntityType.UNKNOWN) {
                types.put(entityKey(type.name()), type);
                types.put(entityKey(type.getKey().toString()), type);
            }
        }
        String[][] aliases = {
            { "mooshroom", "mushroom_cow" },
            { "snow_golem", "snowman" },
            { "end_crystal", "ender_crystal" },
            { "tnt", "primed_tnt" },
            { "leash_knot", "leash_hitch" },
            { "item", "dropped_item" },
            { "firework_rocket", "firework" },
            { "experience_bottle", "thrown_exp_bottle" },
            { "splash_potion", "potion" },
            { "fishing_bobber", "fishing_hook" },
            { "lightning_bolt", "lightning" },
            { "eye_of_ender", "ender_signal" },
            { "zombified_piglin", "zombie_pigman", "pig_zombie" },
            { "chest_minecart", "minecart_chest" },
            { "hopper_minecart", "minecart_hopper" },
            { "furnace_minecart", "minecart_furnace" },
            { "tnt_minecart", "minecart_tnt" },
            { "spawner_minecart", "minecart_mob_spawner" },
            { "command_block_minecart", "minecart_command" }
        };
        for (String[] names : aliases) {
            for (String name : names) {
                EntityType type = types.get(name);
                if (type != null) {
                    for (String alias : names) {
                        types.putIfAbsent(alias, type);
                    }
                    break;
                }
            }
        }
        return Map.copyOf(types);
    }

    public static int getSpawnerType(EntityType type) {
        int result = getEntityId(type);
        if (result == -1) {
            result = 0; // default to pig
        }

        return result;
    }

    public static EntityType getSpawnerType(int type) {
        EntityType result = getEntityType(type);
        return result == null || result == EntityType.UNKNOWN ? EntityType.PIG : result;
    }
}
