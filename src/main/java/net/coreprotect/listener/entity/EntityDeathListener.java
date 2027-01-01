package net.coreprotect.listener.entity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.AbstractSkeleton;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Ageable;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Bee;
import org.bukkit.entity.Cat;
import org.bukkit.entity.ChestedHorse;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Fox;
import org.bukkit.entity.Horse;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Llama;
import org.bukkit.entity.MushroomCow;
import org.bukkit.entity.Panda;
import org.bukkit.entity.Parrot;
import org.bukkit.entity.Phantom;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Piglin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Raider;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Skeleton;
import org.bukkit.entity.Slime;
import org.bukkit.entity.Spellcaster;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.TropicalFish;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Wolf;
import org.bukkit.entity.Zoglin;
import org.bukkit.entity.Zombie;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.entity.memory.MemoryKey;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.AttributeUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HorseContainerUtils;
import net.coreprotect.utility.entity.EntityUtil;
import net.coreprotect.utility.entity.LivingEntityDetails;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.serialize.ItemMetaHandler;

public final class EntityDeathListener implements Listener {

    private static final int ENTITY_KILL_DUPLICATE_THRESHOLD = 256;
    private static final int ENTITY_KILL_DUPLICATE_WINDOW_SECONDS = 900;
    private static final MemoryKey<?>[] VILLAGER_MEMORY_KEYS = {
        MemoryKey.JOB_SITE,
        MemoryKey.POTENTIAL_JOB_SITE,
        MemoryKey.HOME,
        MemoryKey.MEETING_POINT,
        MemoryKey.LAST_WORKED_AT_POI
    };
    private static final Map<UUID, ArmorStandBreak> pendingArmorStandBreaks = new ConcurrentHashMap<>();

    private record HorseDamage(EntityDamageEvent event, ItemStack[] contents) {}
    private static final Map<UUID, HorseDamage> horseDamage = new ConcurrentHashMap<>();

    public static void captureHorseDamage(ChestedHorse horse, EntityDamageEvent event) {
        if (!HorseContainerUtils.isHorseContainer(horse.getType()) || !Config.getConfig(horse.getWorld()).ENTITY_KILLS
                || !EntitySpawnTracking.isTrackedOrPendingIdentity(horse)) return;
        UUID uuid = horse.getUniqueId();
        HorseDamage capture = new HorseDamage(event, HorseContainerUtils.getContents(horse, horse.getInventory().getContents()));
        horseDamage.put(uuid, capture);
        Runnable discard = () -> horseDamage.remove(uuid, capture);
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), discard, discard, horse, 0);
    }

    private static final class ArmorStandBreak {
        private final EntityDamageEvent damage;
        private final String user;
        private final ItemStack[] contents;

        private ArmorStandBreak(EntityDamageEvent damage, String user, ItemStack[] contents) {
            this.damage = damage;
            this.user = user;
            this.contents = contents;
        }
    }

    // Armor stand contents can't be read on EntityDeathEvent (in survival mode), so the damage listeners capture them here
    protected static void trackArmorStandBreak(Entity armorStand, EntityDamageEvent damage, String user, ItemStack[] contents) {
        UUID uuid = armorStand.getUniqueId();
        ArmorStandBreak pendingBreak = new ArmorStandBreak(damage, user, contents);
        pendingArmorStandBreaks.put(uuid, pendingBreak);

        // onEntityDeath logs the break if the hit was lethal. Otherwise, discard the capture on the next tick, or when Folia retires
        // the stand's scheduler (unload or any other removal). Neither callback touches the world.
        Runnable discard = () -> pendingArmorStandBreaks.remove(uuid, pendingBreak);
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), discard, discard, armorStand, 0);
    }

    private static void logArmorStandBreak(ArmorStand armorStand, String user, Config config) {
        ArmorStandBreak pendingBreak = pendingArmorStandBreaks.remove(armorStand.getUniqueId());
        if (!config.BLOCK_BREAK) {
            return;
        }

        EntityDamageEvent damage = user == null ? armorStand.getLastDamageCause() : null;
        boolean captured = pendingBreak != null && pendingBreak.damage == damage;
        if (user == null) {
            user = captured ? pendingBreak.user : getDamageUser(armorStand, damage, config);
            if (user == null) {
                user = "#entity";
            }
        }

        Location entityLocation = armorStand.getLocation();
        Block block = entityLocation.getBlock();
        if (config.ITEM_TRANSACTIONS && config.CONTAINER_TRANSACTIONS) {
            Database.containerBreakCheck(user, Material.ARMOR_STAND, armorStand, captured ? pendingBreak.contents : null, block.getLocation());
        }
        Queue.queueBlockBreak(user, block.getState(), Material.ARMOR_STAND, null, (int) entityLocation.getYaw());
    }

    public static void logEntityDeath(LivingEntity entity, String user) {
        Config config = Config.getConfig(entity.getWorld());
        if (entity instanceof ArmorStand) {
            logArmorStandBreak((ArmorStand) entity, user, config);
            return;
        }
        if (!config.ENTITY_KILLS) {
            return;
        }

        DamageCause cause = null;
        if (user == null) {
            EntityDamageEvent damage = entity.getLastDamageCause();
            cause = damage == null ? null : damage.getCause();
            if (isGlowSquidDrowning(entity, cause)) {
                return;
            }
            user = getDamageUser(entity, damage, config);
        }

        if (!shouldLogKillForUser(user, entity, cause, config)) {
            return;
        }

        if (entity instanceof Player) {
            Queue.queuePlayerKill(user, entity.getLocation(), entity.getName());
            return;
        }

        List<Object> data = buildEntityKillData(entity);
        Queue.queueEntityKill(user, entity.getLocation(), data, entity.getType());
    }

    private static boolean isGlowSquidDrowning(LivingEntity entity, DamageCause cause) {
        return cause == DamageCause.DROWNING && entity.getType().name().equals("GLOW_SQUID");
    }

    private static boolean shouldLogKillForUser(String user, LivingEntity entity, DamageCause cause, Config config) {
        if (user == null) {
            return false;
        }
        if (shouldSuppressMobFarmKill(user, entity, cause, FarmControlEngine.active())) {
            return false;
        }
        if (config.DUPLICATE_SUPPRESSION && shouldSuppressEntityKill(user, entity, cause)) {
            return false;
        }
        return !user.isEmpty();
    }

    private static List<Object> buildEntityKillData(LivingEntity entity) {
        List<Object> data = new ArrayList<>();
        List<Object> attributes = new ArrayList<>();
        List<Object> details = LivingEntityDetails.serialize(entity);
        List<Object> age = serializeAgeable(entity);
        List<Object> tame = serializeTameable(entity);
        long baselineBits = serializeAttributes(entity, attributes);
        List<Object> info = serializeEntityInfo(entity);

        data.add(age);
        data.add(tame);
        data.add(info);
        data.add(entity.isCustomNameVisible());
        data.add(entity.getCustomName());
        data.add(attributes);
        data.add(details);
        boolean tracked = isTrackedKillEntity(entity);
        data.add(tracked ? entity.getUniqueId().toString() : null);
        data.add(null); // kill location, only stored for placed entities
        data.add(EntityUtil.BASELINE_ATTRIBUTES);
        data.add(baselineBits);
        appendChestedHorseInventory(entity, tracked, data);
        return data;
    }

    private static boolean isTrackedKillEntity(LivingEntity entity) {
        return entity instanceof ChestedHorse
                ? EntitySpawnTracking.isTrackedOrPendingIdentity(entity)
                : EntitySpawnTracking.isTracked(entity);
    }

    private static void appendChestedHorseInventory(LivingEntity entity, boolean tracked, List<Object> data) {
        if (!tracked || !(entity instanceof ChestedHorse)) {
            return;
        }
        HorseDamage capture = horseDamage.remove(entity.getUniqueId());
        if (capture != null && capture.event() == entity.getLastDamageCause()) {
            try {
                data.add(HorseContainerUtils.encodeKillInventory(capture.contents()));
            }
            catch (RuntimeException e) {
                // Keep the kill audit even if an item cannot be serialized. Combined replay fails closed.
                ErrorReporter.report(e);
            }
        }
    }

    private static List<Object> serializeAgeable(LivingEntity entity) {
        List<Object> age = new ArrayList<>();
        if (entity instanceof Ageable) {
            Ageable ageable = (Ageable) entity;
            age.add(ageable.getAge());
            age.add(ageable.getAgeLock());
            age.add(ageable.isAdult());
            age.add(ageable.canBreed());
        }
        return age;
    }

    private static List<Object> serializeTameable(LivingEntity entity) {
        List<Object> tame = new ArrayList<>();
        if (!(entity instanceof Tameable)) {
            return tame;
        }
        Tameable tameable = (Tameable) entity;
        tame.add(tameable.isTamed());
        AnimalTamer owner = tameable.isTamed() ? tameable.getOwner() : null;
        if (owner != null) {
            tame.add(owner.getName());
            UUID ownerId = owner.getUniqueId();
            if (ownerId != null) {
                tame.add(ownerId.toString());
            }
        }
        return tame;
    }

    private static long serializeAttributes(LivingEntity entity, List<Object> attributes) {
        long baselineBits = 0;
        if (!(entity instanceof Attributable)) {
            return baselineBits;
        }
        Attributable attributable = entity;
        for (Attribute attribute : Registry.ATTRIBUTE) {
            AttributeInstance attributeInstance = attributable.getAttribute(attribute);
            if (attributeInstance == null) {
                continue;
            }
            int baselineBit = AttributeUtils.baselineBit(attributeInstance);
            if (baselineBit >= 0) {
                baselineBits |= 1L << baselineBit;
            }
            else {
                attributes.add(serializeAttributeInstance(attributeInstance));
            }
        }
        return baselineBits;
    }

    private static List<Object> serializeAttributeInstance(AttributeInstance attributeInstance) {
        List<Object> attributeData = new ArrayList<>();
        List<Object> attributeModifiers = new ArrayList<>();
        attributeData.add(BukkitAdapter.ADAPTER.getRegistryKey(attributeInstance.getAttribute()));
        attributeData.add(attributeInstance.getBaseValue());
        for (AttributeModifier modifier : attributeInstance.getModifiers()) {
            attributeModifiers.add(modifier.serialize());
        }
        if (!attributeModifiers.isEmpty()) {
            attributeData.add(attributeModifiers);
        }
        return attributeData;
    }

    private static List<Object> serializeEntityInfo(LivingEntity entity) {
        List<Object> info = new ArrayList<>();
        if (!serializeBasicEntityInfo(entity, info)
                && !serializeVariantEntityInfo(entity, info)
                && !serializeUndeadAndMountInfo(entity, info)) {
            BukkitAdapter.ADAPTER.getEntityMeta(entity, info);
            PaperAdapter.ADAPTER.getEntityMeta(entity, info);
        }
        LivingEntityDetails.trimTrailingNulls(info);
        return info;
    }

    private static boolean serializeBasicEntityInfo(LivingEntity entity, List<Object> info) {
        if (entity instanceof Creeper) {
            info.add(((Creeper) entity).isPowered());
            return true;
        }
        if (entity instanceof Enderman) {
            Enderman enderman = (Enderman) entity;
            info.add(null);
            BlockData carried = enderman.getCarriedBlock();
            if (carried != null) {
                info.add(carried.getAsString());
            }
            return true;
        }
        if (entity instanceof IronGolem) {
            info.add(((IronGolem) entity).isPlayerCreated());
            return true;
        }
        if (entity instanceof Cat) {
            Cat cat = (Cat) entity;
            info.add(BukkitAdapter.ADAPTER.getRegistryKey(cat.getCatType()));
            info.add(cat.getCollarColor());
            info.add(cat.isSitting());
            return true;
        }
        if (entity instanceof Fox) {
            Fox fox = (Fox) entity;
            info.add(fox.getFoxType());
            info.add(fox.isSitting());
            return true;
        }
        if (entity instanceof Panda) {
            Panda panda = (Panda) entity;
            info.add(panda.getMainGene());
            info.add(panda.getHiddenGene());
            return true;
        }
        if (entity instanceof Pig) {
            info.add(((Pig) entity).hasSaddle());
            BukkitAdapter.ADAPTER.getEntityMeta(entity, info);
            PaperAdapter.ADAPTER.getEntityMeta(entity, info);
            return true;
        }
        if (entity instanceof Sheep) {
            Sheep sheep = (Sheep) entity;
            info.add(sheep.isSheared());
            info.add(sheep.getColor());
            return true;
        }
        return false;
    }

    private static boolean serializeVariantEntityInfo(LivingEntity entity, List<Object> info) {
        if (entity instanceof MushroomCow) {
            info.add(((MushroomCow) entity).getVariant());
            return true;
        }
        if (entity instanceof Skeleton) {
            info.add(null);
            return true;
        }
        if (entity instanceof Slime) {
            info.add(((Slime) entity).getSize());
            return true;
        }
        if (entity instanceof Parrot) {
            info.add(((Parrot) entity).getVariant());
            return true;
        }
        if (entity instanceof TropicalFish) {
            TropicalFish tropicalFish = (TropicalFish) entity;
            info.add(tropicalFish.getBodyColor());
            info.add(tropicalFish.getPattern());
            info.add(tropicalFish.getPatternColor());
            return true;
        }
        if (entity instanceof Phantom) {
            info.add(((Phantom) entity).getSize());
            return true;
        }
        if (entity instanceof AbstractVillager) {
            serializeVillagerEntityInfo((AbstractVillager) entity, info);
            return true;
        }
        if (entity instanceof Raider) {
            info.add(((Raider) entity).isPatrolLeader());
            if (entity instanceof Spellcaster) {
                info.add(((Spellcaster) entity).getSpell());
            }
            return true;
        }
        if (entity instanceof Wolf) {
            Wolf wolf = (Wolf) entity;
            info.add(wolf.isSitting());
            info.add(wolf.getCollarColor());
            BukkitAdapter.ADAPTER.getWolfVariant(wolf, info);
            return true;
        }
        return false;
    }

    private static boolean serializeUndeadAndMountInfo(LivingEntity entity, List<Object> info) {
        if (entity instanceof ZombieVillager) {
            ZombieVillager zombieVillager = (ZombieVillager) entity;
            info.add(zombieVillager.isBaby());
            info.add(BukkitAdapter.ADAPTER.getRegistryKey(zombieVillager.getVillagerProfession()));
            return true;
        }
        if (entity instanceof Zombie) {
            info.add(((Zombie) entity).isBaby());
            info.add(null);
            info.add(null);
            return true;
        }
        if (entity instanceof AbstractHorse) {
            serializeHorseEntityInfo((AbstractHorse) entity, info);
            return true;
        }
        if (entity instanceof Bee) {
            Bee bee = (Bee) entity;
            info.add(bee.getAnger());
            info.add(bee.hasNectar());
            info.add(bee.hasStung());
            return true;
        }
        if (entity instanceof Piglin) {
            info.add(((Piglin) entity).isBaby());
            return true;
        }
        if (entity instanceof Zoglin) {
            info.add(((Zoglin) entity).isBaby());
            return true;
        }
        return false;
    }

    private static void serializeVillagerEntityInfo(AbstractVillager abstractVillager, List<Object> info) {
        List<Object> recipes = new ArrayList<>();
        for (MerchantRecipe merchantRecipe : abstractVillager.getRecipes()) {
            recipes.add(serializeMerchantRecipe(merchantRecipe));
        }
        if (abstractVillager instanceof Villager) {
            Villager villager = (Villager) abstractVillager;
            info.add(BukkitAdapter.ADAPTER.getRegistryKey(villager.getProfession()));
            info.add(BukkitAdapter.ADAPTER.getRegistryKey(villager.getVillagerType()));
            info.add(recipes);
            info.add(villager.getVillagerLevel());
            info.add(villager.getVillagerExperience());
            info.add(serializeVillagerMemories(villager));
            info.add(PaperAdapter.ADAPTER.getVillagerReputations(villager));
            info.add(PaperAdapter.ADAPTER.getVillagerRestocksToday(villager));
            info.add(PaperAdapter.ADAPTER.getVillagerGossipDecayTime(villager));
            return;
        }
        info.add(null);
        info.add(null);
        info.add(recipes);
    }

    private static List<Object> serializeMerchantRecipe(MerchantRecipe merchantRecipe) {
        List<Object> recipe = new ArrayList<>();
        List<Object> ingredients = new ArrayList<>();
        recipe.add(serializeRecipeItem(merchantRecipe.getResult()));
        recipe.add(merchantRecipe.getUses());
        recipe.add(merchantRecipe.getMaxUses());
        recipe.add(merchantRecipe.hasExperienceReward());
        for (ItemStack ingredient : merchantRecipe.getIngredients()) {
            ingredients.add(serializeRecipeItem(ingredient));
        }
        recipe.add(ingredients);
        recipe.add(merchantRecipe.getVillagerExperience());
        recipe.add(merchantRecipe.getPriceMultiplier());
        BukkitAdapter.ADAPTER.addMerchantRecipeMeta(merchantRecipe, recipe);
        PaperAdapter.ADAPTER.addMerchantRecipeMeta(merchantRecipe, recipe);
        return recipe;
    }

    private static List<Object> serializeRecipeItem(ItemStack source) {
        List<Object> itemMap = new ArrayList<>();
        ItemStack item = source.clone();
        List<List<Map<String, Object>>> metadata = ItemMetaHandler.serialize(item, item.getType(), null, 0);
        try {
            if (item.hasItemMeta() && item.getItemMeta() != null) {
                item.setItemMeta(null);
            }
        }
        catch (Exception ignored) {
            // Ignore meta reset failures on custom item implementations
        }
        itemMap.add(item.serialize());
        itemMap.add(metadata);
        return itemMap;
    }

    private static void serializeHorseEntityInfo(AbstractHorse abstractHorse, List<Object> info) {
        info.add(null);
        info.add(null);
        info.add(abstractHorse.getDomestication());
        info.add(abstractHorse.getJumpStrength());
        info.add(abstractHorse.getMaxDomestication());
        info.add(null);
        Map<String, Object> saddle = ItemUtils.serializeItemStack(abstractHorse.getInventory().getSaddle(), null, 0);
        Object serializedSaddle = saddle.isEmpty() ? null : saddle;
        info.add(abstractHorse instanceof Horse ? null : serializedSaddle);

        if (abstractHorse instanceof Horse) {
            Horse horse = (Horse) abstractHorse;
            info.add(null);
            info.add(serializedSaddle);
            info.add(horse.getColor());
            info.add(horse.getStyle());
            Map<String, Object> armor = ItemUtils.serializeItemStack(horse.getInventory().getArmor(), null, 0);
            info.add(armor.isEmpty() ? null : armor);
        }
        else if (abstractHorse instanceof ChestedHorse) {
            ChestedHorse chestedHorse = (ChestedHorse) abstractHorse;
            info.add(chestedHorse.isCarryingChest());
            if (abstractHorse instanceof Llama) {
                Llama llama = (Llama) abstractHorse;
                Map<String, Object> decor = ItemUtils.serializeItemStack(llama.getInventory().getDecor(), null, 0);
                info.add(decor.isEmpty() ? null : decor);
                info.add(llama.getColor());
            }
        }
    }

    private static String getDamageUser(LivingEntity entity, EntityDamageEvent damage, Config config) {
        String user = EntityUtils.getBreakUser(EntityUtils.getDamager(damage), null);
        if (user != null) {
            return user;
        }

        // Fall back to Minecraft's CombatTracker killer for indirect player deaths
        // (Fire Aspect / fire, lava, knockback fall, void, bed/respawn anchor explosions, etc.).
        String indirectKiller = getIndirectKillerName(entity);
        if (indirectKiller != null) {
            return indirectKiller;
        }

        DamageCause cause = damage == null ? null : damage.getCause();
        if (cause == null) {
            return null;
        }

        boolean skipGeneric = shouldSkipGenericDeathData(entity, config);
        switch (cause) {
            case FIRE:
                return "#fire";
            case FIRE_TICK:
                return skipGeneric ? null : "#fire";
            case BLOCK_EXPLOSION:
                return "#explosion";
            case WITHER:
                return "#wither_effect";
            case VOID:
                return entity.getLocation().getBlockY() >= BukkitAdapter.ADAPTER.getMinHeight(entity.getWorld()) ? "#command" : "#void";
            default:
                String causeName = cause.name();
                return skipGeneric && causeName.contains("_") ? null : "#" + causeName.toLowerCase(Locale.ROOT);
        }
    }

    private static String getIndirectKillerName(LivingEntity entity) {
        if (!FarmControlConfig.active().isIndirectPlayerAttribution() || entity == null) {
            return null;
        }
        Player killer = entity.getKiller();
        if (killer == null) {
            return null;
        }
        String name = killer.getName();
        return (name == null || name.isEmpty()) ? null : name;
    }

    private static boolean shouldSkipGenericDeathData(LivingEntity entity, Config config) {
        if (!config.SKIP_GENERIC_DATA) {
            return false;
        }
        if (!(entity instanceof Zombie || entity instanceof AbstractSkeleton)) {
            return false;
        }
        return entity.getCustomName() == null && !FarmControlEngine.isProtectedEntity(entity, FarmControlConfig.active());
    }

    private static List<Object> serializeVillagerMemories(Villager villager) {
        List<Object> memories = new ArrayList<>();
        for (MemoryKey<?> key : VILLAGER_MEMORY_KEYS) {
            addVillagerMemory(villager, memories, key);
        }

        return memories;
    }

    private static <T> void addVillagerMemory(Villager villager, List<Object> memories, MemoryKey<T> key) {
        T value = villager.getMemory(key);
        if (value == null) {
            return;
        }

        List<Object> memory = new ArrayList<>();
        memory.add(key.getKey().toString());
        if (value instanceof Location) {
            memory.add(serializeMemoryLocation((Location) value));
        }
        else {
            memory.add(value);
        }
        memories.add(memory);
    }

    private static List<Object> serializeMemoryLocation(Location location) {
        List<Object> data = new ArrayList<>();
        World world = location.getWorld();
        data.add(world == null ? "" : world.getName());
        data.add(location.getBlockX());
        data.add(location.getBlockY());
        data.add(location.getBlockZ());
        return data;
    }

    public static boolean shouldSuppressMobFarmKill(String user, LivingEntity entity, DamageCause cause, FarmControlEngine engine) {
        if (engine == null || entity == null) {
            return false;
        }
        return engine.evaluateMobFarmKill(user, entity, cause) != Decision.ALLOW;
    }

    private static boolean shouldSuppressEntityKill(String user, LivingEntity entity, DamageCause cause) {
        if (user == null || !user.startsWith("#") || "#command".equals(user)) {
            return false;
        }

        Location location = entity.getLocation();
        String causeName = cause == null ? "UNKNOWN" : cause.name();
        String customName = entity.getCustomName();
        String signature = location.getWorld().getUID().toString() + "." + location.getBlockX() + "." + location.getBlockY() + "." + location.getBlockZ() + "." + user + "." + entity.getType().name() + "." + causeName + "." + (customName == null ? "-" : customName);
        return CacheHandler.shouldSuppressRepeat(CacheHandler.entityKillDuplicateCache, signature, ENTITY_KILL_DUPLICATE_THRESHOLD, ENTITY_KILL_DUPLICATE_WINDOW_SECONDS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        if (event instanceof Cancellable && ((Cancellable) event).isCancelled()) {
            return;
        }

        LivingEntity entity = event.getEntity();
        if (entity == null) {
            return;
        }

        boolean clearTracked = false;
        InventoryChangeListener.flushEntityContainer(entity);
        if (EntitySpawnTracking.isTrackedOrPendingIdentity(entity)) {
            EntityInteractionListener.flushPendingInteractions(entity);
            Queue.queueEntitySpawnRemoved(entity);
            clearTracked = true;
        }

        logEntityDeath(entity, null);
        if (clearTracked) {
            EntitySpawnTracking.clearTracking(entity.getUniqueId());
        }
    }
}
