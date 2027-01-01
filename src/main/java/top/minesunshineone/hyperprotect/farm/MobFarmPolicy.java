package top.minesunshineone.hyperprotect.farm;

import java.util.Locale;
import java.util.Map;

import org.bukkit.Material;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Entity;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import net.coreprotect.utility.EntitySpawnTracking;

import top.minesunshineone.hyperprotect.farm.FarmControlEngine.MobFarmCategory;

/** Stateless entity protection and farm classification, separate from counters and eviction. */
final class MobFarmPolicy {
    private MobFarmPolicy() {}

    /**
     * Zero-false-positive entity protection check (Paper/Folia 1.21.1–26.4 safe).
     */
    static boolean isProtectedEntity(Entity entity, FarmControlConfig cfg) {
        if (isProtectedInherentIdentity(entity) || isProtectedOwnedOrPlayerBound(entity)) {
            return true;
        }
        boolean checkEquipment = (cfg == null || cfg.isProtectEquippedMobs());
        return checkEquipment && entity instanceof LivingEntity living && hasProtectedEquipment(living, cfg);
    }

    private static boolean isProtectedInherentIdentity(Entity entity) {
        if (entity == null || entity instanceof Player || hasCustomName(entity)) {
            return true;
        }
        if (isProtectedEntityTypeName(safeEntityTypeName(entity))) {
            return true;
        }
        return entity instanceof AbstractVillager || entity instanceof AbstractHorse;
    }

    private static boolean isProtectedOwnedOrPlayerBound(Entity entity) {
        if (entity instanceof Tameable tameable && safeIsTamed(tameable)) {
            return true;
        }
        if (entity instanceof IronGolem golem && safeIsPlayerCreated(golem)) {
            return true;
        }
        if (safeIsTrackedEntity(entity)) {
            return true;
        }
        if (entity instanceof LivingEntity living && safeIsLeashed(living)) {
            return true;
        }
        return entity instanceof org.bukkit.entity.Pig pig && safeHasSaddle(pig);
    }

    private static boolean safeIsLeashed(LivingEntity living) {
        try {
            return living.isLeashed();
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeHasSaddle(org.bukkit.entity.Pig pig) {
        try {
            return pig.hasSaddle();
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Version-safe entity type name protection check (uses {@code EntityType.name()} strings only —
     * never references 1.21.4+–26.4 enum constants directly, guaranteeing 0 {@code NoSuchFieldError}).
     */
    static boolean isProtectedEntityTypeName(String entityTypeName) {
        if (entityTypeName == null || entityTypeName.isEmpty()) {
            return true;
        }
        String upper = entityTypeName.trim().toUpperCase(Locale.ROOT);
        switch (upper) {
            case "PLAYER":
            // Villagers & traders
            case "VILLAGER":
            case "WANDERING_TRADER":
            case "TRADER_LLAMA":
            case "ZOMBIE_VILLAGER":
            // Allay & 1.21.9+ / 26.x Copper Golem
            case "ALLAY":
            case "COPPER_GOLEM":
            // Mounts & 1.21.6+ Happy Ghast / Nautilus
            case "HORSE":
            case "DONKEY":
            case "MULE":
            case "SKELETON_HORSE":
            case "ZOMBIE_HORSE":
            case "LLAMA":
            case "CAMEL":
            case "STRIDER":
            case "HAPPY_GHAST":
            case "NAUTILUS":
            case "ZOMBIE_NAUTILUS":
            // Rare / pet / collectible passive mobs
            case "SNIFFER":
            case "PANDA":
            case "AXOLOTL":
            case "DOLPHIN":
            case "BEE":
            case "TURTLE":
            case "FOX":
            case "PARROT":
            case "CAT":
            case "WOLF":
            case "OCELOT":
            case "MOOSHROOM":
            case "MUSHROOM_COW":
            case "ARMADILLO":
            case "FROG":
            case "TADPOLE":
            case "POLAR_BEAR":
            case "GOAT":
            case "SNOW_GOLEM":
            case "SNOWMAN":
            case "SHULKER":
            // Non-mob / display / decoration / vehicles
            case "ARMOR_STAND":
            case "ITEM_FRAME":
            case "GLOW_ITEM_FRAME":
            case "PAINTING":
            case "CUSHION":
            case "MANNEQUIN":
            case "INTERACTION":
            case "BLOCK_DISPLAY":
            case "ITEM_DISPLAY":
            case "TEXT_DISPLAY":
            case "END_CRYSTAL":
            // Bosses
            case "ENDER_DRAGON":
            case "WITHER":
            case "WARDEN":
            case "ELDER_GUARDIAN":
                return true;
            default:
                return upper.endsWith("_BOAT")
                        || upper.endsWith("_RAFT")
                        || upper.endsWith("_MINECART")
                        || upper.equals("BOAT")
                        || upper.equals("MINECART");
        }
    }

    /**
     * Classifies an entity type name into its mob-farm category, or {@code null} if protected/unknown.
     */
    static MobFarmCategory classifyMobFarmCategory(String entityTypeName) {
        if (entityTypeName == null || entityTypeName.isEmpty()) {
            return null;
        }
        String upper = entityTypeName.trim().toUpperCase(Locale.ROOT);
        if (isProtectedEntityTypeName(upper)) {
            return null;
        }
        switch (upper) {
            case "ZOMBIFIED_PIGLIN":
            case "PIG_ZOMBIE":
            case "PIGLIN":
            case "HOGLIN":
            case "ZOGLIN":
                return MobFarmCategory.PIGLIN;
            case "ENDERMAN":
            case "ENDERMITE":
                return MobFarmCategory.ENDERMAN;
            case "IRON_GOLEM":
                return MobFarmCategory.IRON_GOLEM;
            case "GUARDIAN":
                return MobFarmCategory.GUARDIAN;
            case "WITHER_SKELETON":
                return MobFarmCategory.WITHER_SKELETON;
            case "BLAZE":
                return MobFarmCategory.BLAZE;
            case "WITCH":
                return MobFarmCategory.WITCH;
            case "SLIME":
            case "MAGMA_CUBE":
                return MobFarmCategory.SLIME;
            case "PILLAGER":
            case "VINDICATOR":
            case "EVOKER":
            case "RAVAGER":
            case "VEX":
            case "ILLUSIONER":
                return MobFarmCategory.RAID;
            case "GHAST":
                return MobFarmCategory.GHAST;
            case "DROWNED":
                return MobFarmCategory.DROWNED;
            case "CREEPER":
                return MobFarmCategory.CREEPER;
            case "ZOMBIE":
            case "HUSK":
            case "FROSTBITE":
            case "SKELETON":
            case "STRAY":
            case "BOGGED":
            case "PARCHED":
            case "SPIDER":
            case "CAVE_SPIDER":
            case "SILVERFISH":
            case "PHANTOM":
            case "BREEZE":
            case "CREAKING":
            case "CREAKING_TRANSIENT":
            case "BAT":
                return MobFarmCategory.GENERIC_MOB;
            case "CHICKEN":
            case "COW":
            case "PIG":
            case "SHEEP":
            case "RABBIT":
            case "SQUID":
            case "GLOW_SQUID":
            case "COD":
            case "SALMON":
            case "PUFFERFISH":
            case "TROPICAL_FISH":
                return MobFarmCategory.LIVESTOCK;
            default:
                return null;
        }
    }

    /**
     * Classifies a plain mob-farm bulk drop material into its primary mob-farm category for {@code /co farmtop}.
     */
    static MobFarmCategory classifyBulkDropCategory(Material material) {
        if (material == null) {
            return MobFarmCategory.GENERIC_MOB;
        }
        switch (material.name()) {
            case "GOLD_NUGGET":
            case "GOLD_INGOT":
            case "ROTTEN_FLESH":
            case "GOLDEN_SWORD":
                return MobFarmCategory.PIGLIN;
            case "ENDER_PEARL":
                return MobFarmCategory.ENDERMAN;
            case "PRISMARINE_SHARD":
            case "PRISMARINE_CRYSTALS":
            case "COD":
                return MobFarmCategory.GUARDIAN;
            case "IRON_INGOT":
            case "POPPY":
                return MobFarmCategory.IRON_GOLEM;
            case "COAL":
                return MobFarmCategory.WITHER_SKELETON;
            case "BLAZE_ROD":
                return MobFarmCategory.BLAZE;
            case "REDSTONE":
            case "GLOWSTONE_DUST":
            case "SUGAR":
            case "GLASS_BOTTLE":
            case "STICK":
                return MobFarmCategory.WITCH;
            case "SLIME_BALL":
            case "MAGMA_CREAM":
                return MobFarmCategory.SLIME;
            case "GHAST_TEAR":
                return MobFarmCategory.GHAST;
            case "COPPER_INGOT":
                return MobFarmCategory.DROWNED;
            case "GUNPOWDER":
                return MobFarmCategory.CREEPER;
            default:
                return MobFarmCategory.GENERIC_MOB;
        }
    }

    /**
     * Identifies environmental / trap / crusher mob-farm kill causes.
     */
    static boolean isEnvironmentalKill(String actor, DamageCause cause) {
        if (actor == null || !actor.startsWith("#") || "#command".equals(actor)) {
            return false;
        }
        String lower = actor.toLowerCase(Locale.ROOT);
        switch (lower) {
            case "#fall":
            case "#cramming":
            case "#suffocation":
            case "#lava":
            case "#magma_block":
            case "#hot_floor":
            case "#campfire":
            case "#wither_rose":
            case "#wither_effect":
            case "#sweet_berry_bush":
            case "#contact":
            case "#cactus":
            case "#fire":
            case "#drowning":
            case "#freeze":
            case "#trident":
            case "#falling_block":
            case "#dryout":
            case "#void":
            case "#fly_into_wall":
            case "#stalagmite":
            case "#falling_stalactite":
                return true;
            default:
                break;
        }
        if (cause == null) {
            return false;
        }
        switch (cause) {
            case FALL:
            case CRAMMING:
            case SUFFOCATION:
            case LAVA:
            case HOT_FLOOR:
            case CAMPFIRE:
            case WITHER:
            case CONTACT:
            case FIRE:
            case FIRE_TICK:
            case DROWNING:
            case FREEZE:
            case DRYOUT:
            case VOID:
            case FALLING_BLOCK:
            case FLY_INTO_WALL:
                return true;
            default:
                return false;
        }
    }

    private static boolean hasCustomName(Entity entity) {
        try {
            if (entity.customName() != null) {
                return true;
            }
        }
        catch (Throwable ignored) {
        }
        try {
            String legacy = entity.getCustomName();
            if (legacy != null && !legacy.isEmpty()) {
                return true;
            }
        }
        catch (Throwable ignored) {
        }
        return false;
    }

    static String safeEntityTypeName(Entity entity) {
        try {
            return entity.getType() == null ? "" : entity.getType().name();
        }
        catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean safeIsTamed(Tameable tameable) {
        try {
            return tameable.isTamed();
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsPlayerCreated(IronGolem golem) {
        try {
            return golem.isPlayerCreated();
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeIsTrackedEntity(Entity entity) {
        try {
            return EntitySpawnTracking.isTrackedOrPendingIdentity(entity);
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasCustomMetaOrEnchants(ItemStack item) {
        try {
            if (item.hasItemMeta()) {
                return true;
            }
        }
        catch (Throwable ignored) {
        }
        try {
            Map<?, ?> enchants = item.getEnchantments();
            if (enchants != null && !enchants.isEmpty()) {
                return true;
            }
        }
        catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean hasProtectedEquipment(LivingEntity entity, FarmControlConfig cfg) {
        EntityEquipment eq;
        try {
            eq = entity.getEquipment();
        }
        catch (Throwable ignored) {
            return false;
        }
        if (eq == null) {
            return false;
        }
        if (isProtectedGearPiece(safeGetItem(eq::getHelmet), safeGetDropChance(eq::getHelmetDropChance), cfg, true)
                || isProtectedGearPiece(safeGetItem(eq::getChestplate), safeGetDropChance(eq::getChestplateDropChance), cfg, false)
                || isProtectedGearPiece(safeGetItem(eq::getLeggings), safeGetDropChance(eq::getLeggingsDropChance), cfg, false)
                || isProtectedGearPiece(safeGetItem(eq::getBoots), safeGetDropChance(eq::getBootsDropChance), cfg, false)
                || isProtectedGearPiece(safeGetItem(eq::getItemInMainHand), safeGetDropChance(eq::getItemInMainHandDropChance), cfg, false)
                || isProtectedGearPiece(safeGetItem(eq::getItemInOffHand), safeGetDropChance(eq::getItemInOffHandDropChance), cfg, false)) {
            return true;
        }
        return false;
    }

    private static float safeGetDropChance(java.util.function.Supplier<Float> supplier) {
        try {
            Float v = supplier.get();
            return v == null ? 0.0f : v;
        }
        catch (Throwable ignored) {
            return 0.0f;
        }
    }

    private static ItemStack safeGetItem(java.util.function.Supplier<ItemStack> supplier) {
        try {
            return supplier.get();
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isProtectedGearPiece(ItemStack item, float dropChance, FarmControlConfig cfg, boolean isHelmet) {
        if (item == null || item.getType() == Material.AIR) {
            return false;
        }
        // Vanilla sets dropChance = 2.0f (> 1.0f) when a mob picks up a player-dropped item
        if (dropChance > 1.0f || isProtectedGearMaterial(item.getType(), cfg, isHelmet)) {
            return true;
        }
        return hasDisplayNameOrLore(item);
    }

    private static boolean isProtectedGearMaterial(Material mat, FarmControlConfig cfg, boolean isHelmet) {
        if (cfg != null && cfg.isValuableItemMaterial(mat)) {
            return true;
        }
        String name = mat.name();
        if (name.startsWith("DIAMOND_") || name.startsWith("NETHERITE_")) {
            return true;
        }
        return isHelmet && ("CARVED_PUMPKIN".equals(name) || name.endsWith("_HEAD") || name.endsWith("_SKULL"));
    }

    private static boolean hasDisplayNameOrLore(ItemStack item) {
        try {
            if (item.hasItemMeta()) {
                ItemMeta meta = item.getItemMeta();
                return meta != null && (meta.hasDisplayName() || meta.hasLore());
            }
        }
        catch (Throwable ignored) {
            // Mock or broken item stacks fall back to false
        }
        return false;
    }
}
