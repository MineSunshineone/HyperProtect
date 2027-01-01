package net.coreprotect.bukkit;

import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import org.bukkit.Art;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Color;
import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.ChiseledBookshelf;
import org.bukkit.block.Sign;
import org.bukkit.block.Skull;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.FaceAttachable;
import org.bukkit.block.data.type.Candle;
import org.bukkit.block.data.type.MangrovePropagule;
import org.bukkit.block.data.type.PitcherCrop;
import org.bukkit.block.data.type.PointedDripstone;
import org.bukkit.block.data.type.SeaPickle;
import org.bukkit.block.data.type.Snow;
import org.bukkit.block.data.type.TurtleEgg;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Axolotl;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Frog;
import org.bukkit.entity.GlowItemFrame;
import org.bukkit.entity.Goat;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Painting;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tadpole;
import org.bukkit.entity.Villager;
import org.bukkit.event.Event;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionType;
import org.bukkit.profile.PlayerProfile;
import org.bukkit.profile.PlayerTextures;
import org.bukkit.util.Vector;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.utility.AdapterMethods;
import net.coreprotect.utility.AdapterRegistry;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.MinecraftVersion;
import net.coreprotect.utility.SkullProfileUtils;

/**
 * Base adapter implementation for Bukkit 1.21+ API compatibility.
 */
public class BukkitAdapter implements BukkitInterface {

    /** The currently active adapter instance */
    public static BukkitInterface ADAPTER;

    // Version constants for Bukkit implementations (1.21+ baseline)
    public static final int BUKKIT_V1_21 = 21;
    public static final int BUKKIT_V1_21_5 = 21005;
    public static final int BUKKIT_V1_21_11 = 21011;
    public static final int BUKKIT_V26_0 = 260000;
    public static final int BUKKIT_V26_1 = 260100;
    public static final int BUKKIT_V26_2 = 260200;
    public static final int BUKKIT_V26_3 = 260300;
    public static final int BUKKIT_V26_4 = 260400;

    private static final int PITCHER_CROP_DOUBLE_AGE = 3;
    private static final NamespacedKey REPLACEABLE_TAG_KEY = NamespacedKey.minecraft("replaceable");

    public static final Set<Material> EMPTY_SET = Collections.emptySet();

    public BukkitAdapter() {
        initializeBaseBlockGroups();
    }

    private void initializeBaseBlockGroups() {
        BlockGroup.CONTAINERS.addAll(List.of(Material.GLOW_ITEM_FRAME, Material.CHISELED_BOOKSHELF, Material.DECORATED_POT));

        BlockGroup.TRACK_ANY.addAll(List.of(
                Material.SMALL_AMETHYST_BUD, Material.MEDIUM_AMETHYST_BUD, Material.LARGE_AMETHYST_BUD,
                Material.AMETHYST_CLUSTER, Material.GLOW_LICHEN, Material.SCULK_VEIN));

        BlockGroup.TRACK_TOP.addAll(List.of(
                Material.AZALEA, Material.FLOWERING_AZALEA, Material.SMALL_DRIPLEAF, Material.BIG_DRIPLEAF,
                Material.MANGROVE_PROPAGULE, Material.MANGROVE_SIGN, Material.TORCHFLOWER_CROP, Material.PITCHER_CROP));

        BlockGroup.TRACK_TOP_BOTTOM.addAll(List.of(Material.POINTED_DRIPSTONE, Material.BIG_DRIPLEAF_STEM));

        BlockGroup.TRACK_BOTTOM.addAll(List.of(
                Material.CAVE_VINES, Material.CAVE_VINES_PLANT, Material.HANGING_ROOTS,
                Material.SPORE_BLOSSOM, Material.MANGROVE_PROPAGULE));

        BlockGroup.TRACK_SIDE.add(Material.MANGROVE_WALL_SIGN);

        BlockGroup.VINES.add(Material.CAVE_VINES);
        BlockGroup.MULTIFACE.addAll(List.of(Material.GLOW_LICHEN, Material.SCULK_VEIN));
        BlockGroup.AMETHYST.addAll(List.of(
                Material.SMALL_AMETHYST_BUD, Material.MEDIUM_AMETHYST_BUD,
                Material.LARGE_AMETHYST_BUD, Material.AMETHYST_CLUSTER));

        BlockGroup.UPDATE_STATE.addAll(List.of(
                Material.SMALL_AMETHYST_BUD, Material.MEDIUM_AMETHYST_BUD, Material.LARGE_AMETHYST_BUD,
                Material.AMETHYST_CLUSTER, Material.CAVE_VINES, Material.CAVE_VINES_PLANT,
                Material.GLOW_LICHEN, Material.LIGHT, Material.LAVA_CAULDRON, Material.CHISELED_BOOKSHELF));

        BlockGroup.NON_ATTACHABLE.addAll(List.of(
                Material.CAVE_VINES, Material.CAVE_VINES_PLANT, Material.LIGHT,
                Material.SMALL_DRIPLEAF, Material.BIG_DRIPLEAF, Material.BIG_DRIPLEAF_STEM,
                Material.GLOW_LICHEN, Material.HANGING_ROOTS, Material.MANGROVE_PROPAGULE, Material.SCULK_VEIN));

        BlockGroup.VERTICAL_TOP_BOTTOM.addAll(List.of(Material.BIG_DRIPLEAF_STEM, Material.POINTED_DRIPSTONE));
        BlockGroup.VERTICAL_BOTTOM.addAll(List.of(Material.CAVE_VINES, Material.CAVE_VINES_PLANT));

        BlockGroup.SCULK.addAll(List.of(
                Material.SCULK, Material.SCULK_VEIN, Material.SCULK_SENSOR,
                Material.SCULK_SHRIEKER, Material.SCULK_CATALYST, Material.CALIBRATED_SCULK_SENSOR));

        BlockGroup.LOGGED_BY_LOWER_HALF.addAll(Set.of(Material.PITCHER_CROP, Material.PITCHER_PLANT));
        BlockGroup.DIRECTIONAL_BLOCKS.addAll(Set.of(Material.PIGLIN_HEAD, Material.PIGLIN_WALL_HEAD));

        if (Bukkit.getServer() != null) {
            BlockGroup.CANDLES.addAll(Tag.CANDLES.getValues());
            BlockGroup.CANDLES.addAll(Tag.CANDLE_CAKES.getValues());

            BlockGroup.BUTTONS.clear();
            BlockGroup.BUTTONS.addAll(Tag.BUTTONS.getValues());

            BlockGroup.PRESSURE_PLATES.clear();
            BlockGroup.PRESSURE_PLATES.addAll(Tag.PRESSURE_PLATES.getValues());

            BlockGroup.DOORS.addAll(Tag.DOORS.getValues());

            BlockGroup.INTERACT_BLOCKS.addAll(Tag.FENCE_GATES.getValues());
            BlockGroup.SAFE_INTERACT_BLOCKS.addAll(Tag.FENCE_GATES.getValues());

            BlockGroup.INTERACT_BLOCKS.addAll(Tag.WOODEN_TRAPDOORS.getValues());
            BlockGroup.SAFE_INTERACT_BLOCKS.addAll(Tag.WOODEN_TRAPDOORS.getValues());

            BlockGroup.TRACK_BOTTOM.addAll(Tag.CEILING_HANGING_SIGNS.getValues());
            BlockGroup.TRACK_SIDE.addAll(Tag.WALL_SIGNS.getValues());

            BlockGroup.TRACK_TOP.addAll(Tag.SAPLINGS.getValues());
            BlockGroup.NON_ATTACHABLE.addAll(Tag.SAPLINGS.getValues());

            for (Material flower : Tag.FLOWERS.getValues()) {
                if (!Tag.LEAVES.isTagged(flower) && flower != Material.SPORE_BLOSSOM
                        && flower != Material.CHORUS_FLOWER && flower != Material.MANGROVE_PROPAGULE) {
                    BlockGroup.TRACK_TOP.add(flower);
                    BlockGroup.NON_ATTACHABLE.add(flower);
                }
            }

            for (Material value : Tag.SIGNS.getValues()) {
                if (!Tag.WALL_SIGNS.isTagged(value)) {
                    BlockGroup.TRACK_TOP.add(value);
                }
            }
        }
    }

    public static int getAdapterVersion(int major, int minor) {
        return getAdapterVersion(major, minor, 0);
    }

    public static int getAdapterVersion(int major, int minor, int patch) {
        return MinecraftVersion.toAdapterVersion(major, minor, patch);
    }

    public static void loadAdapter() {
        ADAPTER = resolveAdapter(ConfigHandler.SERVER_VERSION);
    }

    static BukkitInterface resolveAdapter(int bukkitVersion) {
        return Registry.ADAPTERS.resolve(bukkitVersion);
    }

    private static final class Registry {
        private static final AdapterRegistry<BukkitInterface> ADAPTERS = AdapterRegistry.<BukkitInterface>builder(() -> (BukkitInterface) new Bukkit_v1_21())
                .register(MinecraftVersion.of(26, 4), () -> (BukkitInterface) new Bukkit_v26_4())
                .register(MinecraftVersion.of(26, 3), () -> (BukkitInterface) new Bukkit_v26_3())
                .register(MinecraftVersion.of(26, 2), () -> (BukkitInterface) new Bukkit_v26_2())
                .register(MinecraftVersion.of(1, 21, 11), () -> (BukkitInterface) new Bukkit_v1_21_11())
                .register(MinecraftVersion.of(1, 21, 5), () -> (BukkitInterface) new Bukkit_v1_21_5())
                .register(MinecraftVersion.of(1, 21), () -> (BukkitInterface) new Bukkit_v1_21())
                .build();
    }

    // -------------------- Basic data conversion methods --------------------

    @Override
    public String parseLegacyName(String name) {
        switch (name) {
            case "GRASS_PATH":
                return "DIRT_PATH";
            case "GRASS":
            case "SHORT_GRASS":
                return "SHORT_GRASS";
            case "SCUTE":
            case "TURTLE_SCUTE":
                return "TURTLE_SCUTE";
            default:
                return name;
        }
    }

    @Override
    public int getLegacyBlockId(Material material) {
        switch (material.name()) {
            case "DIRT_PATH":
                return MaterialUtils.getBlockId("GRASS_PATH", false);
            case "SHORT_GRASS":
                return MaterialUtils.getBlockId("GRASS", false);
            case "TURTLE_SCUTE":
                return MaterialUtils.getBlockId("SCUTE", false);
            default:
                return -1;
        }
    }

    // -------------------- Entity methods --------------------

    @Override
    public boolean isChunkEntitiesLoaded(Chunk chunk) {
        return chunk.isEntitiesLoaded();
    }

    @Override
    public String getBoatVariant(Boat boat) {
        if (!hasMutableBoatVariant(boat)) {
            return null;
        }
        Boat.Type variant = boat.getBoatType();
        return variant == null ? null : variant.name();
    }

    @Override
    public void setBoatVariant(Boat boat, String variant) {
        if (hasMutableBoatVariant(boat)) {
            try {
                boat.setBoatType(Boat.Type.valueOf(normalizeBoatVariant(variant)));
            }
            catch (IllegalArgumentException ignored) {
            }
        }
    }

    private static boolean hasMutableBoatVariant(Boat boat) {
        EntityType type = boat.getType();
        return type != null && (type.name().equals("BOAT") || type.name().equals("CHEST_BOAT"));
    }

    @Override
    public EntityType resolveStoredBoatType(boolean chest, String variant) {
        try {
            return EntityType.valueOf(chest ? "CHEST_BOAT" : "BOAT");
        }
        catch (IllegalArgumentException ignored) {
            String name = boatTypeName(chest, variant);
            if (name != null) {
                try {
                    return EntityType.valueOf(name);
                }
                catch (IllegalArgumentException ignore) {
                    // Unsupported boat variant on this server version; fall back to OAK below.
                }
            }
            try {
                return EntityType.valueOf(chest ? "OAK_CHEST_BOAT" : "OAK_BOAT");
            }
            catch (IllegalArgumentException unavailableType) {
                return EntityType.UNKNOWN;
            }
        }
    }

    public static String boatTypeName(boolean chest, String variant) {
        String wood = normalizeBoatVariant(variant);
        if (wood == null) {
            return null;
        }
        return wood + (chest ? "_CHEST_" : "_") + ("BAMBOO".equals(wood) ? "RAFT" : "BOAT");
    }

    protected static String normalizeBoatVariant(String variant) {
        if ("GENERIC".equals(variant)) {
            return "OAK";
        }
        if ("REDWOOD".equals(variant)) {
            return "SPRUCE";
        }
        return variant;
    }

    @Override
    public boolean getEntityMeta(LivingEntity entity, List<Object> info) {
        if (entity == null || info == null) {
            return false;
        }

        if (entity instanceof Frog) {
            Frog frog = (Frog) entity;
            info.add(BukkitAdapter.ADAPTER.getRegistryKey(frog.getVariant()));
            return true;
        }
        else if (entity instanceof Tadpole) {
            Tadpole tadpole = (Tadpole) entity;
            info.add(tadpole.getAge());
            return true;
        }
        else if (entity instanceof Goat) {
            Goat goat = (Goat) entity;
            info.add(goat.isScreaming());
            info.add(goat.hasLeftHorn());
            info.add(goat.hasRightHorn());
            return true;
        }
        else if (entity instanceof Axolotl) {
            Axolotl axolotl = (Axolotl) entity;
            info.add(axolotl.getVariant());
            return true;
        }

        return false;
    }

    @Override
    public boolean hasBodyItemSlot() {
        return false;
    }

    @Override
    public ItemStack getBodyItem(EntityEquipment equipment) {
        return null;
    }

    @Override
    public void setBodyItem(EntityEquipment equipment, ItemStack item) {
    }

    @Override
    public boolean setEntityMeta(Entity entity, Object value, int count) {
        if (entity == null || value == null) {
            return false;
        }

        if (entity instanceof Frog) {
            return setFrogMeta((Frog) entity, value, count);
        }
        if (entity instanceof Tadpole) {
            return setTadpoleMeta((Tadpole) entity, value, count);
        }
        if (entity instanceof Goat) {
            return setGoatMeta((Goat) entity, value, count);
        }
        if (entity instanceof Axolotl) {
            return setAxolotlMeta((Axolotl) entity, value, count);
        }

        return false;
    }

    private static boolean setFrogMeta(Frog frog, Object value, int count) {
        if (count != 0) {
            return false;
        }
        Object resolved = value;
        if (resolved instanceof String) {
            String key = (String) resolved;
            resolved = BukkitAdapter.ADAPTER.getRegistryValue(key, Frog.Variant.class);
            if (resolved == null) {
                int separator = key.indexOf(':');
                String name = separator < 0 ? key : key.substring(separator + 1).toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
                resolved = BukkitAdapter.getLegacyEnumValue(Frog.Variant.class, name);
            }
            if (!(resolved instanceof Frog.Variant)) {
                return false;
            }
        }
        frog.setVariant((Frog.Variant) resolved);
        return true;
    }

    private static boolean setTadpoleMeta(Tadpole tadpole, Object value, int count) {
        if (count == 0 && value instanceof Number) {
            tadpole.setAge(((Number) value).intValue());
            return true;
        }
        return false;
    }

    private static boolean setGoatMeta(Goat goat, Object value, int count) {
        if (!(value instanceof Boolean)) {
            return false;
        }
        boolean boolValue = (Boolean) value;
        switch (count) {
            case 0:
                goat.setScreaming(boolValue);
                return true;
            case 1:
                goat.setLeftHorn(boolValue);
                return true;
            case 2:
                goat.setRightHorn(boolValue);
                return true;
            default:
                return false;
        }
    }

    private static boolean setAxolotlMeta(Axolotl axolotl, Object value, int count) {
        if (count != 0) {
            return false;
        }
        try {
            Axolotl.Variant variant = value instanceof String
                    ? Axolotl.Variant.valueOf((String) value)
                    : (Axolotl.Variant) value;
            axolotl.setVariant(variant);
            return true;
        }
        catch (IllegalArgumentException | ClassCastException exception) {
            return false;
        }
    }

    public static boolean getRegistryVariant(BukkitInterface adapter, Entity entity, List<Object> info, String getterName) {
        try {
            Object variant = AdapterMethods.invokeNoArguments(entity, getterName);
            if (variant == null) {
                return false;
            }

            info.add(adapter.getRegistryKey(variant));
            return true;
        }
        catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }

    public static boolean setRegistryVariant(BukkitInterface adapter, Entity entity, Object value, String getterName, String setterName) {
        try {
            Method getter = AdapterMethods.find(entity.getClass(), getterName);
            if (getter == null) {
                return false;
            }
            Class<?> variantClass = getter.getReturnType();
            Object variant = resolveRegistryValue(adapter, value, variantClass);
            if (variant == null) {
                return false;
            }

            Method setter = AdapterMethods.find(entity.getClass(), setterName, variantClass);
            if (setter == null) {
                return false;
            }
            setter.invoke(entity, variant);
            return true;
        }
        catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }

    public static Object getLegacyEnumValue(Class<?> type, String name) {
        if (name == null || !type.isEnum()) {
            return null;
        }
        try {
            @SuppressWarnings({ "rawtypes", "unchecked" })
            Object value = Enum.valueOf((Class<? extends Enum>) type.asSubclass(Enum.class), name);
            return value;
        }
        catch (IllegalArgumentException | LinkageError exception) {
            return null;
        }
    }

    public static <T> T resolveRegistryValue(BukkitInterface adapter, Object value, Class<T> type) {
        try {
            Object resolved = adapter != null && value instanceof String ? adapter.getRegistryValue((String) value, type) : value;
            return type.isInstance(resolved) ? type.cast(resolved) : null;
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public void addMerchantRecipeMeta(MerchantRecipe recipe, List<Object> recipeData) {
        recipeData.add(recipe.getDemand());
    }

    @Override
    public void setMerchantRecipeMeta(MerchantRecipe recipe, List<?> recipeData) {
        if (recipeData.size() > 7 && recipeData.get(7) instanceof Number) {
            recipe.setDemand(((Number) recipeData.get(7)).intValue());
        }
    }

    @Override
    public void refreshVillagerBrain(Villager villager) {
        try {
            Object handle = AdapterMethods.invokeNoArguments(villager, "getHandle");
            Object level = AdapterMethods.invokeNoArguments(villager.getWorld(), "getHandle");
            if (handle != null && level != null) {
                Method refresh = AdapterMethods.findAssignableSingleArgument(handle.getClass(), "refreshBrain", level.getClass());
                if (refresh != null) {
                    refresh.invoke(handle, level);
                }
            }
        }
        catch (ReflectiveOperationException | LinkageError ignored) {
            // Optional NMS brain refresh is best-effort across server versions.
        }
    }

    @Override
    public void getWolfVariant(org.bukkit.entity.Wolf wolf, List<Object> info) {
    }

    @Override
    public void setWolfVariant(org.bukkit.entity.Wolf wolf, Object value) {
    }

    @Override
    public EntityType getEntityType(Material material) {
        switch (material) {
            case END_CRYSTAL:
                return EntityType.END_CRYSTAL;
            default:
                return EntityType.UNKNOWN;
        }
    }

    // -------------------- Item handling methods --------------------

    @Override
    public boolean getItemMeta(ItemMeta itemMeta, List<Map<String, Object>> list, List<List<Map<String, Object>>> metadata, int slot) {
        if (itemMeta instanceof BundleMeta) {
            BundleMeta meta = (BundleMeta) itemMeta;
            BundleMeta subMeta = (BundleMeta) meta.clone();
            meta.setItems(null);
            list.add(meta.serialize());
            metadata.add(list);

            if (subMeta.hasItems()) {
                list = new ArrayList<>();
                for (ItemStack itemStack : subMeta.getItems()) {
                    Map<String, Object> itemMap = ItemUtils.serializeItemStack(itemStack, null, slot);
                    if (itemMap.size() > 0) {
                        list.add(itemMap);
                    }
                }
                metadata.add(list);
            }
            return true;
        }

        return false;
    }

    @Override
    public boolean setItemMeta(Material rowType, ItemStack itemstack, List<Map<String, Object>> map) {
        if (BukkitAdapter.ADAPTER.isBundle(rowType)) {
            ItemMeta itemMeta = itemstack.getItemMeta();
            if (!(itemMeta instanceof BundleMeta)) {
                return false;
            }
            BundleMeta meta = (BundleMeta) itemMeta;
            for (Map<String, Object> itemData : map) {
                ItemStack itemStack = ItemUtils.unserializeItemStack(itemData);
                if (itemStack != null && !BlockUtils.isAir(itemStack.getType())) {
                    meta.addItem(itemStack);
                }
            }
            itemstack.setItemMeta(meta);
            return true;
        }

        return false;
    }

    @Override
    public String getItemName(ItemMeta itemMeta) {
        return itemMeta.hasItemName() ? itemMeta.getItemName() : "";
    }

    @Override
    public Material getPlantSeeds(Material material) {
        switch (material) {
            case WHEAT:
                return Material.WHEAT_SEEDS;
            case PUMPKIN_STEM:
            case ATTACHED_PUMPKIN_STEM:
                return Material.PUMPKIN_SEEDS;
            case MELON_STEM:
            case ATTACHED_MELON_STEM:
                return Material.MELON_SEEDS;
            case BEETROOTS:
                return Material.BEETROOT_SEEDS;
            case CARROTS:
                return Material.CARROT;
            case POTATOES:
                return Material.POTATO;
            case SWEET_BERRY_BUSH:
                return Material.SWEET_BERRIES;
            case COCOA:
                return Material.COCOA_BEANS;
            case REDSTONE_WIRE:
                return Material.REDSTONE;
            case TRIPWIRE:
                return Material.STRING;
            case BAMBOO_SAPLING:
                return Material.BAMBOO;
            case KELP_PLANT:
                return Material.KELP;
            case TWISTING_VINES_PLANT:
                return Material.TWISTING_VINES;
            case WEEPING_VINES_PLANT:
                return Material.WEEPING_VINES;
            case CAVE_VINES:
            case CAVE_VINES_PLANT:
                return Material.GLOW_BERRIES;
            case BIG_DRIPLEAF_STEM:
                return Material.BIG_DRIPLEAF;
            case TORCHFLOWER_CROP:
                return Material.TORCHFLOWER_SEEDS;
            case PITCHER_CROP:
                return Material.PITCHER_POD;
            default:
                return material;
        }
    }

    @Override
    public boolean isSingleBlockPitcherCrop(BlockData blockData) {
        return blockData instanceof PitcherCrop && ((PitcherCrop) blockData).getAge() < PITCHER_CROP_DOUBLE_AGE;
    }

    @Override
    public ItemStack adjustIngredient(MerchantRecipe recipe, ItemStack itemStack) {
        if (itemStack == null) {
            return null;
        }
        try {
            ItemStack adjustedStack = itemStack.clone();
            recipe.adjust(adjustedStack);
            return adjustedStack;
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public ItemStack getArrowItem(AbstractArrow arrow) {
        return arrow.getItem();
    }

    @Override
    public LivingEntity getFireworkRider(Firework firework) {
        return firework.getAttachedTo();
    }

    @Override
    public ItemStack getArrowMeta(Arrow arrow, ItemStack itemStack) {
        PotionType potionType = arrow.getBasePotionType();
        Color color = arrow.getColor();
        if (potionType == null && color == null && !arrow.hasCustomEffects()) {
            return itemStack;
        }

        ItemStack tippedArrow = new ItemStack(Material.TIPPED_ARROW);
        PotionMeta meta = (PotionMeta) tippedArrow.getItemMeta();
        meta.setBasePotionType(potionType);
        meta.setColor(color);
        for (PotionEffect effect : arrow.getCustomEffects()) {
            meta.addCustomEffect(effect, false);
        }

        tippedArrow.setItemMeta(meta);
        return tippedArrow;
    }

    // -------------------- Block methods --------------------

    @Override
    public boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin) {
        if (blockData instanceof MangrovePropagule) {
            return scanMin == (((MangrovePropagule) blockData).isHanging() ? 6 : 5);
        }
        if (blockData instanceof PointedDripstone) {
            PointedDripstone pointedDripstone = (PointedDripstone) blockData;
            BlockFace blockFace = pointedDripstone.getVerticalDirection();
            return scanBlock.getRelative(blockFace.getOppositeFace()).getLocation().equals(block.getLocation());
        }
        if (blockData instanceof Directional && blockData instanceof FaceAttachable) {
            Directional directional = (Directional) blockData;
            FaceAttachable faceAttachable = (FaceAttachable) blockData;

            switch (faceAttachable.getAttachedFace()) {
                case WALL:
                    return (scanMin < 5 && scanBlock.getRelative(directional.getFacing().getOppositeFace()).getLocation().equals(block.getLocation()));
                case FLOOR:
                    return (scanMin == 5);
                case CEILING:
                    return (scanMin == 6);
                default:
                    return false;
            }
        }

        return true;
    }

    @Override
    public boolean isReplaceable(Block block) {
        if (block == null) {
            return false;
        }
        Tag<Material> replaceable = Bukkit.getTag(Tag.REGISTRY_BLOCKS, REPLACEABLE_TAG_KEY, Material.class);
        if (replaceable != null) {
            Material type = block.getType();
            if (type == Material.SNOW) {
                BlockData blockData = block.getBlockData();
                return blockData instanceof Snow && ((Snow) blockData).getLayers() == 1;
            }
            return replaceable.isTagged(type);
        }
        return isBasicReplaceable(block);
    }

    public static boolean isBasicReplaceable(Block block) {
        if (block == null) {
            return false;
        }
        Material type = block.getType();
        if (BlockUtils.isAir(type) || block.isLiquid()) {
            return true;
        }
        BlockData blockData = block.getBlockData();
        if (type == Material.SNOW && blockData instanceof Snow) {
            return ((Snow) blockData).getLayers() == 1;
        }
        return isFallbackReplaceableMaterial(type);
    }

    private static boolean isFallbackReplaceableMaterial(Material type) {
        if (type == null) {
            return false;
        }
        switch (type.name()) {
            case "GRASS":
            case "SHORT_GRASS":
            case "TALL_GRASS":
            case "FERN":
            case "LARGE_FERN":
            case "DEAD_BUSH":
            case "VINE":
            case "GLOW_LICHEN":
            case "SEAGRASS":
            case "TALL_SEAGRASS":
            case "FIRE":
            case "SOUL_FIRE":
            case "CRIMSON_ROOTS":
            case "WARPED_ROOTS":
            case "NETHER_SPROUTS":
            case "HANGING_ROOTS":
            case "LIGHT":
            case "BUBBLE_COLUMN":
            case "STRUCTURE_VOID":
            case "SHORT_DRY_GRASS":
            case "TALL_DRY_GRASS":
            case "LEAF_LITTER":
            case "BUSH":
            case "FIREFLY_BUSH":
                return true;
            default:
                return false;
        }
    }

    @Override
    public Vector getClickedPosition(PlayerInteractEvent event) {
        return event != null ? event.getClickedPosition() : null;
    }

    @Override
    public boolean canIncrementBlockCount(BlockData blockData) {
        if (blockData != null && blockData.getMaterial() == Material.PINK_PETALS) {
            // PinkPetals was replaced by FlowerBed; neither type exists across all supported APIs.
            try {
                return (int) AdapterMethods.invokeNoArguments(blockData, "getFlowerAmount")
                        < (int) AdapterMethods.invokeNoArguments(blockData, "getMaximumFlowerAmount");
            }
            catch (ReflectiveOperationException e) {
                return false;
            }
        }
        if (blockData instanceof Candle) {
            Candle candle = (Candle) blockData;
            return candle.getCandles() < candle.getMaximumCandles();
        }
        if (blockData instanceof SeaPickle) {
            SeaPickle pickle = (SeaPickle) blockData;
            return pickle.getPickles() < pickle.getMaximumPickles();
        }
        if (blockData instanceof TurtleEgg) {
            TurtleEgg egg = (TurtleEgg) blockData;
            return egg.getEggs() < egg.getMaximumEggs();
        }
        return false;
    }

    @Override
    public int getMinHeight(World world) {
        return world.getMinHeight();
    }

    @Override
    public boolean isUltraWarm(World world) {
        return world.isUltraWarm();
    }

    @Override
    public Material getBucketContents(Material material) {
        return (material == Material.POWDER_SNOW_BUCKET) ? Material.POWDER_SNOW : Material.AIR;
    }

    @Override
    public boolean hasBlockType(String key) {
        return false;
    }

    @Override
    public BlockData createBlockData(String key) {
        return null;
    }

    @Override
    public BlockData createBlockDataFromString(String blockData) {
        return null;
    }

    @Override
    public boolean isInvisible(Material material) {
        return material.isAir() || material == Material.LIGHT;
    }

    // -------------------- Skull profile methods --------------------

    @Override
    public String getSkullProfileOwner(Skull skull) {
        PlayerProfile profile = getSkullProfile(skull);
        if (profile == null) {
            return null;
        }
        UUID uuid = profile.getUniqueId();
        return uuid == null ? profile.getName() : uuid.toString();
    }

    @Override
    public void setSkullProfileOwner(Skull skull, String name) {
        if (SkullProfileUtils.isOwnerName(name)) {
            try {
                skull.setOwnerProfile(Bukkit.createPlayerProfile(name));
            }
            catch (IllegalArgumentException ignored) {
            }
        }
    }

    @Override
    public String getSkullSkin(Skull skull) {
        PlayerProfile profile = getSkullProfile(skull);
        URL skin = profile == null ? null : profile.getTextures().getSkin();
        return skin == null ? null : skin.toString();
    }

    @Override
    public void setSkullSkin(Skull skull, String skin) {
        URL url = SkullProfileUtils.getSkinUrl(skin);
        if (url == null) {
            return;
        }
        try {
            PlayerProfile profile = getSkullProfile(skull);
            if (profile == null || (profile.getUniqueId() == null && !SkullProfileUtils.isOwnerName(profile.getName()))) {
                profile = Bukkit.createPlayerProfile(UUID.randomUUID());
            }
            PlayerTextures textures = profile.getTextures();
            textures.setSkin(url);
            profile.setTextures(textures);
            skull.setOwnerProfile(profile);
        }
        catch (IllegalArgumentException ignored) {
        }
    }

    private static PlayerProfile getSkullProfile(Skull skull) {
        try {
            return skull.getOwnerProfile();
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    // -------------------- Special block type checkers --------------------

    @Override
    public boolean isItemFrame(Material material) {
        return material == Material.ITEM_FRAME || material == Material.GLOW_ITEM_FRAME;
    }

    @Override
    public Material getFrameType(Entity entity) {
        return (entity instanceof GlowItemFrame) ? Material.GLOW_ITEM_FRAME : Material.ITEM_FRAME;
    }

    @Override
    public Material getFrameType(EntityType type) {
        switch (type) {
            case ITEM_FRAME:
                return Material.ITEM_FRAME;
            case GLOW_ITEM_FRAME:
                return Material.GLOW_ITEM_FRAME;
            default:
                return null;
        }
    }

    @Override
    public Class<? extends ItemFrame> getFrameClass(Material material) {
        return (material == Material.GLOW_ITEM_FRAME) ? GlowItemFrame.class : ItemFrame.class;
    }

    @Override
    public <T extends Entity> T spawn(World world, Location location, Class<T> entityClass, Consumer<? super T> function) {
        return world.spawn(location, entityClass, function);
    }

    @Override
    public boolean isDecoratedPot(Material material) {
        return material == Material.DECORATED_POT;
    }

    @Override
    public boolean isSuspiciousBlock(Material material) {
        return material == Material.SUSPICIOUS_GRAVEL || material == Material.SUSPICIOUS_SAND;
    }

    @Override
    public boolean isSign(Material material) {
        return Tag.ALL_SIGNS.isTagged(material);
    }

    @Override
    public boolean isChiseledBookshelf(Material material) {
        return material == Material.CHISELED_BOOKSHELF;
    }

    @Override
    public boolean isBookshelfBook(Material material) {
        return Tag.ITEMS_BOOKSHELF_BOOKS.isTagged(material);
    }

    @Override
    public ItemStack getChiseledBookshelfBook(BlockState blockState, PlayerInteractEvent event) {
        if (!(blockState instanceof ChiseledBookshelf) || event == null) {
            return null;
        }

        Vector clickedPosition = event.getClickedPosition();
        if (clickedPosition == null) {
            return null;
        }

        ChiseledBookshelf bookshelf = (ChiseledBookshelf) blockState;
        int slot = bookshelf.getSlot(clickedPosition);
        if (slot < 0) {
            return null;
        }

        ItemStack book = bookshelf.getInventory().getItem(slot);
        return book == null ? new ItemStack(Material.AIR) : book;
    }

    // -------------------- Sign handling methods --------------------

    @Override
    public void sendSignUpdate(Player player, Location location, Sign sign) {
        player.sendBlockUpdate(location, sign);
    }

    @Override
    public String getLine(Sign sign, int line) {
        if (line < 0 || line >= 8) {
            return "";
        }
        if (line < 4) {
            return sign.getSide(Side.FRONT).getLine(line);
        }
        else {
            return sign.getSide(Side.BACK).getLine(line - 4);
        }
    }

    @Override
    public void setLine(Sign sign, int line, String string) {
        if (line < 0 || line >= 8) {
            return;
        }
        string = string == null ? "" : string;

        if (line < 4) {
            sign.getSide(Side.FRONT).setLine(line, string);
        }
        else {
            sign.getSide(Side.BACK).setLine(line - 4, string);
        }
    }

    @Override
    public boolean isSignFront(SignChangeEvent event) {
        return event.getSide().equals(Side.FRONT);
    }

    @Override
    public Boolean getSignInteractionSide(Sign sign, Player player) {
        try {
            SignSide target = sign.getTargetSide(player);
            return target == null ? null : target == sign.getSide(Side.FRONT);
        }
        catch (LinkageError unavailable) {
            return null;
        }
    }

    @Override
    public boolean isGlowing(Sign sign, boolean isFront) {
        Side side = isFront ? Side.FRONT : Side.BACK;
        return sign.getSide(side).isGlowingText();
    }

    @Override
    public boolean isWaxed(Sign sign) {
        return sign.isWaxed();
    }

    @Override
    public boolean shouldLogExplosion(Event event) {
        return true;
    }

    @Override
    public Material getExplodedBlock(BlockExplodeEvent event) {
        return event.getExplodedBlockState().getType();
    }

    @Override
    public void setGlowing(Sign sign, boolean isFront, boolean isGlowing) {
        Side side = isFront ? Side.FRONT : Side.BACK;
        sign.getSide(side).setGlowingText(isGlowing);
    }

    @Override
    public void setColor(Sign sign, boolean isFront, int color) {
        DyeColor dye = getSignDyeColor(color);
        if (dye != null) {
            sign.getSide(isFront ? Side.FRONT : Side.BACK).setColor(dye);
        }
    }

    protected static DyeColor getSignDyeColor(int color) {
        return (color & ~0xFFFFFF) == 0 ? DyeColor.getByColor(Color.fromRGB(color)) : null;
    }

    @Override
    public void setWaxed(Sign sign, boolean isWaxed) {
        sign.setWaxed(isWaxed);
    }

    @Override
    public int getColor(Sign sign, boolean isFront) {
        Side side = isFront ? Side.FRONT : Side.BACK;
        DyeColor dye = sign.getSide(side).getColor();
        return dye == null ? 0 : dye.getColor().asRGB();
    }

    // -------------------- Registry methods --------------------

    @Override
    public Object getRegistryKey(Object value) {
        return value;
    }

    @Override
    public Object getRegistryValue(String key, Object tClass) {
        return null;
    }

    @Override
    public String getPaintingArtKey(Painting painting) {
        Art art = painting == null ? null : painting.getArt();
        return art == null ? "" : String.valueOf((Object) art);
    }

    @Override
    public Art getPaintingArt(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        // Art changed from enum to interface in 1.21.3 (different JVM method reference kind).
        try {
            Method getByName = AdapterMethods.find(Art.class, "getByName", String.class);
            if (getByName == null) {
                return null;
            }
            return (Art) getByName.invoke(null, name.toUpperCase(Locale.ROOT));
        }
        catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    @Override
    public boolean isCrafter(InventoryType type) {
        return false;
    }

    @Override
    public boolean isBundle(Material material) {
        return BlockGroup.BUNDLES.contains(material);
    }

    @Override
    public boolean isCopperChest(Material material) {
        return false;
    }

    @Override
    public boolean isShelf(Material material) {
        return false;
    }

    @Override
    public List<Location> getShelfInteractionLocations(Block block, BlockFace blockFace) {
        return Collections.emptyList();
    }

    @Override
    public Set<Material> copperChestMaterials() {
        return EMPTY_SET;
    }

    @Override
    public Set<Material> shelfMaterials() {
        return EMPTY_SET;
    }
}
