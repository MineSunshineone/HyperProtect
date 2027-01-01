package top.minesunshineone.hyperprotect.integration.craftengine;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.momirealms.craftengine.bukkit.api.BukkitAdaptor;
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks;
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture;
import net.momirealms.craftengine.bukkit.api.CraftEngineItems;
import net.momirealms.craftengine.bukkit.block.entity.SimpleStorageBlockEntityController;
import net.momirealms.craftengine.bukkit.entity.furniture.BukkitFurniture;
import net.momirealms.craftengine.bukkit.entity.furniture.behavior.DisplayItemFurnitureBehaviorTemplate;
import net.momirealms.craftengine.bukkit.entity.furniture.behavior.DisplayItemFurnitureBehaviorTemplate.DisplayItemFurnitureController;
import net.momirealms.craftengine.bukkit.entity.furniture.behavior.SimpleStorageFurnitureBehaviorTemplate;
import net.momirealms.craftengine.bukkit.entity.furniture.behavior.SimpleStorageFurnitureBehaviorTemplate.SimpleStorageFurnitureController;
import net.momirealms.craftengine.bukkit.item.BukkitItem;
import net.momirealms.craftengine.bukkit.item.BukkitItemDefinition;
import net.momirealms.craftengine.bukkit.world.BukkitWorldManager;
import net.momirealms.craftengine.bukkit.world.WorldlyContainerHolder;
import net.momirealms.craftengine.core.block.BlockDefinition;
import net.momirealms.craftengine.core.block.ImmutableBlockState;
import net.momirealms.craftengine.core.block.UpdateFlags;
import net.momirealms.craftengine.core.block.entity.BlockEntity;
import net.momirealms.craftengine.core.block.parser.BlockStateParser;
import net.momirealms.craftengine.core.entity.furniture.FurnitureDefinition;
import net.momirealms.craftengine.core.entity.furniture.FurniturePersistentData;
import net.momirealms.craftengine.core.entity.furniture.behavior.FurnitureBehaviorTemplate;
import net.momirealms.craftengine.core.item.Item;
import net.momirealms.craftengine.core.item.ItemBuildContext;
import net.momirealms.craftengine.core.item.ItemDefinition;
import net.momirealms.craftengine.core.item.processor.CustomNameProcessor;
import net.momirealms.craftengine.core.item.processor.ItemNameProcessor;
import net.momirealms.craftengine.core.item.processor.ItemProcessor;
import net.momirealms.craftengine.core.item.processor.OverwritableItemNameProcessor;
import net.momirealms.craftengine.core.plugin.locale.ClientLangData;
import net.momirealms.craftengine.core.plugin.locale.ServerLangData;
import net.momirealms.craftengine.core.plugin.locale.TranslationManager;
import net.momirealms.craftengine.core.util.Key;
import net.momirealms.craftengine.core.world.BlockPos;
import net.momirealms.craftengine.core.world.CEWorld;
import net.momirealms.craftengine.core.world.WorldPosition;

/**
 * CraftEngine 26.5+ provider implementation (verified through 26.12).
 *
 * <p>Only this class and {@link CraftEngineListener} are permitted to import
 * {@code net.momirealms.craftengine.*}. Zero NMS and zero {@code net.momirealms.craftengine.libraries.*}
 * imports are used.
 */
public final class CraftEngineHook implements CraftEngineProvider {

    private static final String DEFAULT_FURNITURE_STORAGE_KEY = "craftengine:simple_storage_contents";
    private static final String DEFAULT_FURNITURE_DISPLAY_KEY = "craftengine:display_item";
    private static final Pattern LANG_TAG_PATTERN = Pattern.compile("<(?:lang|tr|translate):([^:>]+)(?::[^>]*)?>");
    private static final Pattern L10N_TAG_PATTERN = Pattern.compile("<(?:l10n|i18n):([^:>]+)(?::[^>]*)?>");

    private static final Field SIMPLE_STORAGE_INVENTORY_FIELD = findField(SimpleStorageFurnitureController.class, "inventory");
    private static final Field SIMPLE_STORAGE_TEMPLATE_FIELD = findField(SimpleStorageFurnitureController.class, "template");
    private static final Field DISPLAY_SAVED_ITEM_FIELD = findField(DisplayItemFurnitureController.class, "savedItem");
    private static final Field DISPLAY_BEHAVIOR_FIELD = findField(DisplayItemFurnitureController.class, "behavior");
    private static final Field OVERWRITABLE_MODIFIER_FIELD = findField(OverwritableItemNameProcessor.class, "modifier");
    private static final Method CLIENT_BOUND_PROCESSORS_METHOD = findMethod(ItemDefinition.class, "clientBoundProcessors");
    private static volatile boolean legacyStorageWorldLookup;

    private volatile CraftEngineLocaleSnapshot localeSnapshot = CraftEngineLocaleSnapshot.EMPTY;
    private volatile LoadedCounts loadedCounts = LoadedCounts.EMPTY;

    public CraftEngineHook() {
    }

    private static Field findField(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> owner, String name) {
        try {
            return owner.getMethod(name);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    // --- Custom Items ---

    @Override
    public String getCustomItemId(ItemStack item) {
        if (item == null || item.getType().isAir()) {
            return null;
        }
        try {
            Key key = CraftEngineItems.getCustomItemId(item);
            return key == null ? null : key.asString().toLowerCase(Locale.ROOT);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public ItemStack buildCustomItem(String customId, int amount) {
        if (customId == null || customId.isEmpty() || amount <= 0) {
            return null;
        }
        try {
            BukkitItemDefinition definition = CraftEngineItems.byId(customId);
            if (definition == null) {
                return null;
            }
            ItemStack built = definition.buildBukkitItem(ItemBuildContext.empty(), amount);
            if (built != null && built.getAmount() != amount) {
                built.setAmount(amount);
            }
            return built;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean isCustomItemId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        try {
            return CraftEngineItems.byId(id) != null;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    // --- Custom Blocks ---

    @Override
    public boolean isCustomBlock(Block block) {
        if (block == null) {
            return false;
        }
        try {
            return CraftEngineBlocks.isCustomBlock(block);
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean isCustomBlockId(String id) {
        Key key = parseKey(id);
        if (key == null) {
            return false;
        }
        try {
            return CraftEngineBlocks.byId(key) != null;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public String getCustomBlockStateString(Block block) {
        if (block == null) {
            return null;
        }
        try {
            ImmutableBlockState state = CraftEngineBlocks.getCustomBlockState(block);
            if (state == null || state.isEmpty()) {
                return null;
            }
            return state.toString();
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public BlockData getCustomBlockBukkitData(String blockStateString, String blockId) {
        ImmutableBlockState state = resolveBlockState(blockStateString, blockId);
        if (state == null) {
            return null;
        }
        try {
            return CraftEngineBlocks.getBukkitBlockData(state);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean placeCustomBlock(Location location, String blockStateString, String blockId) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        ImmutableBlockState state = resolveBlockState(blockStateString, blockId);
        if (state == null) {
            return false;
        }
        try {
            return CraftEngineBlocks.place(location, state, UpdateFlags.UPDATE_CLIENTS | UpdateFlags.UPDATE_KNOWN_SHAPE, false);
        }
        catch (Throwable e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    @Override
    public boolean removeCustomBlock(Block block, boolean clearInventories) {
        if (block == null) {
            return false;
        }
        try {
            if (!CraftEngineBlocks.isCustomBlock(block)) {
                return false;
            }
            if (clearInventories) {
                Inventory storage = getBlockStorageInventory(block);
                if (storage != null) {
                    InventoryChangeListener.flushPendingContainer(storage, block.getLocation());
                    storage.clear();
                    markBlockEntityChanged(block);
                }
            }
            return CraftEngineBlocks.remove(block, false);
        }
        catch (Throwable e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    @Override
    public ItemStack[] getCustomBlockStorageContents(Block block) {
        Inventory inventory = getBlockStorageInventory(block);
        if (inventory == null) {
            return null;
        }
        return ItemUtils.getContainerState(inventory.getContents());
    }

    private ImmutableBlockState resolveBlockState(String blockStateString, String blockId) {
        try {
            if (blockStateString != null && !blockStateString.isEmpty()) {
                ImmutableBlockState parsed = BlockStateParser.deserialize(blockStateString);
                if (parsed != null && !parsed.isEmpty()) {
                    return parsed;
                }
            }
            Key key = parseKey(blockId);
            if (key != null) {
                BlockDefinition definition = CraftEngineBlocks.byId(key);
                if (definition != null) {
                    return definition.defaultState();
                }
            }
        }
        catch (Throwable ignored) {
        }
        return null;
    }

    // --- Custom Furniture ---

    @Override
    public boolean isCustomFurnitureId(String id) {
        Key key = parseKey(id);
        if (key == null) {
            return false;
        }
        try {
            return CraftEngineFurniture.byId(key) != null;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean placeFurniture(Location location, String furnitureId, String variant, byte[] pdcBytes) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        Key key = parseKey(furnitureId);
        if (key == null) {
            return false;
        }
        try {
            FurnitureDefinition definition = CraftEngineFurniture.byId(key);
            if (definition == null) {
                return false;
            }
            FurniturePersistentData persistentData = buildFurniturePersistentData(definition, variant, pdcBytes);
            CraftEngineFurniture.place(location, definition, persistentData, false);
            return true;
        }
        catch (Throwable e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    private static FurniturePersistentData buildFurniturePersistentData(
            FurnitureDefinition definition,
            String variant,
            byte[] pdcBytes) {
        FurniturePersistentData persistentData = deserializeFurniturePdc(pdcBytes);
        boolean hasVariant = variant != null && !variant.isEmpty();
        if (persistentData == null) {
            String resolvedVariant = hasVariant ? variant : definition.anyVariantName();
            return FurniturePersistentData.ofVariant(resolvedVariant);
        }
        if (hasVariant && persistentData.variant().isEmpty()) {
            persistentData.setVariant(variant);
        }
        return persistentData;
    }

    private static FurniturePersistentData deserializeFurniturePdc(byte[] pdcBytes) {
        if (pdcBytes == null || pdcBytes.length == 0) {
            return null;
        }
        try {
            return FurniturePersistentData.fromBytes(pdcBytes);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean removeFurniture(Location location, String furnitureId, boolean clearInventories) {
        if (location == null || location.getWorld() == null || furnitureId == null || furnitureId.isEmpty()) {
            return false;
        }
        String targetId = furnitureId.toLowerCase(Locale.ROOT);
        try {
            BukkitFurniture bestMatch = findNearestFurnitureNear(location, location.getWorld(), targetId);
            if (bestMatch == null) {
                return false;
            }
            if (clearInventories) {
                clearFurnitureInventories(bestMatch);
            }
            CraftEngineFurniture.remove(bestMatch, false, false);
            return true;
        }
        catch (Throwable e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    private static BukkitFurniture findNearestFurnitureNear(Location location, World world, String targetId) {
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        int minOffsetX = minNeighborChunkOffset(location.getX() - (chunkX << 4));
        int maxOffsetX = maxNeighborChunkOffset(location.getX() - (chunkX << 4));
        int minOffsetZ = minNeighborChunkOffset(location.getZ() - (chunkZ << 4));
        int maxOffsetZ = maxNeighborChunkOffset(location.getZ() - (chunkZ << 4));

        BukkitFurniture bestMatch = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = minOffsetX; dx <= maxOffsetX; dx++) {
            for (int dz = minOffsetZ; dz <= maxOffsetZ; dz++) {
                int scanChunkX = chunkX + dx;
                int scanChunkZ = chunkZ + dz;
                if (!isOwnedLoadedChunk(world, scanChunkX, scanChunkZ)) {
                    continue;
                }
                Chunk chunk = world.getChunkAt(scanChunkX, scanChunkZ);
                for (Entity entity : chunk.getEntities()) {
                    BukkitFurniture furniture = resolveMatchingFurniture(entity, targetId);
                    if (furniture == null) {
                        continue;
                    }
                    double distSq = matchingFurnitureDistSq(furniture, location, world);
                    if (distSq <= 1.0d && distSq < bestDistSq) {
                        bestDistSq = distSq;
                        bestMatch = furniture;
                    }
                }
            }
        }
        return bestMatch;
    }

    private static int minNeighborChunkOffset(double localCoord) {
        return localCoord <= 1.0d ? -1 : 0;
    }

    private static int maxNeighborChunkOffset(double localCoord) {
        return localCoord >= 15.0d ? 1 : 0;
    }

    private static boolean isOwnedLoadedChunk(World world, int chunkX, int chunkZ) {
        return net.coreprotect.utility.WorldUtils.ownsBlock(world, chunkX << 4, chunkZ << 4)
                && world.isChunkLoaded(chunkX, chunkZ);
    }

    private static BukkitFurniture resolveMatchingFurniture(Entity entity, String targetId) {
        BukkitFurniture furniture = CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity);
        if (furniture == null || !furniture.isValid()) {
            return null;
        }
        if (!targetId.equals(furniture.id().asString().toLowerCase(Locale.ROOT))) {
            return null;
        }
        return furniture;
    }

    private static double matchingFurnitureDistSq(BukkitFurniture furniture, Location target, World world) {
        Location fLoc = furniture.location();
        if (fLoc == null || !world.equals(fLoc.getWorld())) {
            return Double.MAX_VALUE;
        }
        return fLoc.distanceSquared(target);
    }

    @Override
    public boolean isFurnitureEntity(Entity entity) {
        if (entity == null) {
            return false;
        }
        try {
            return CraftEngineFurniture.isFurniture(entity) || CraftEngineFurniture.isCollisionEntity(entity);
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    // --- Virtual Containers (Zero NMS) ---

    @Override
    public boolean isVirtualContainer(InventoryHolder holder) {
        return holder instanceof WorldlyContainerHolder;
    }

    @Override
    public Location resolveContainerLocation(Inventory inventory) {
        if (inventory == null) {
            return null;
        }
        try {
            InventoryHolder holder = PaperAdapter.ADAPTER != null
                    ? PaperAdapter.ADAPTER.getHolder(inventory, false)
                    : inventory.getHolder();
            if (!(holder instanceof WorldlyContainerHolder wch)) {
                return null;
            }
            WorldPosition pos = wch.pos();
            if (pos == null || pos.world == null) {
                return null;
            }
            Object platformWorld = pos.world.platformWorld();
            if (!(platformWorld instanceof World bukkitWorld)) {
                return null;
            }
            return new Location(bukkitWorld, (int) Math.floor(pos.x), (int) Math.floor(pos.y), (int) Math.floor(pos.z));
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public Inventory resolveBlockOrFurnitureInventory(Block block) {
        if (block == null) {
            return null;
        }
        Inventory blockInv = getBlockStorageInventory(block);
        if (blockInv != null) {
            return blockInv;
        }
        BukkitFurniture furniture = findFurnitureAtBlock(block);
        if (furniture != null) {
            return getFurnitureStorageInventory(furniture);
        }
        return null;
    }

    @Override
    public void markContainerChanged(Block block, Inventory inventory) {
        if (block == null) {
            return;
        }
        try {
            if (markBlockEntityChanged(block)) {
                return;
            }
            BukkitFurniture furniture = findFurnitureAtBlock(block);
            if (furniture != null && furniture.isValid()) {
                furniture.setUnsaved();
                furniture.saveIfDirty();
            }
        }
        catch (Throwable ignored) {
        }
    }

    @Override
    public boolean hasDisplayFurniture(Block block) {
        BukkitFurniture furniture = findFurnitureAtBlock(block);
        return furniture != null && findDisplayController(furniture) != null;
    }

    @Override
    public ItemStack getDisplayFurnitureItem(Block block) {
        BukkitFurniture furniture = findFurnitureAtBlock(block);
        if (furniture == null) {
            return null;
        }
        DisplayItemFurnitureController controller = findDisplayController(furniture);
        return controller == null ? null : getDisplayItem(controller);
    }

    @Override
    public boolean setDisplayFurnitureItem(Block block, ItemStack item) {
        BukkitFurniture furniture = findFurnitureAtBlock(block);
        if (furniture == null) {
            return false;
        }
        DisplayItemFurnitureController controller = findDisplayController(furniture);
        if (controller == null) {
            return false;
        }
        return setDisplayItem(furniture, controller, item);
    }

    // --- Helper methods shared with CraftEngineListener ---

    Inventory getBlockStorageInventory(Block block) {
        if (block == null || block.getWorld() == null) {
            return null;
        }
        try {
            CEWorld ceWorld = resolveStorageWorld(block.getWorld());
            if (ceWorld == null) {
                return null;
            }
            BlockEntity blockEntity = ceWorld.getBlockEntityAtIfLoaded(new BlockPos(block.getX(), block.getY(), block.getZ()), false);
            if (blockEntity == null || !blockEntity.isValid() || blockEntity.controller == null) {
                return null;
            }
            Inventory[] found = new Inventory[1];
            blockEntity.controller.let(SimpleStorageBlockEntityController.class, ctrl -> {
                if (found[0] == null) {
                    found[0] = ctrl.inventory();
                }
            });
            return found[0];
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private boolean markBlockEntityChanged(Block block) {
        try {
            CEWorld ceWorld = resolveStorageWorld(block.getWorld());
            if (ceWorld == null) {
                return false;
            }
            BlockPos pos = new BlockPos(block.getX(), block.getY(), block.getZ());
            BlockEntity blockEntity = ceWorld.getBlockEntityAtIfLoaded(pos, false);
            if (blockEntity != null && blockEntity.isValid()) {
                ceWorld.blockEntityChanged(pos);
                return true;
            }
        }
        catch (Throwable ignored) {
        }
        return false;
    }

    private static CEWorld resolveStorageWorld(World world) {
        if (!legacyStorageWorldLookup) {
            try {
                return BukkitWorldManager.instance().getStorageWorld(world);
            }
            catch (NoSuchMethodError ignored) {
                legacyStorageWorldLookup = true;
            }
        }
        net.momirealms.craftengine.core.world.World adapted = BukkitAdaptor.adapt(world);
        return adapted == null ? null : adapted.storageWorld();
    }

    BukkitFurniture findFurnitureAtBlock(Block block) {
        if (block == null || block.getWorld() == null) {
            return null;
        }
        World world = block.getWorld();
        int chunkX = block.getX() >> 4;
        int chunkZ = block.getZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return null;
        }
        try {
            for (Entity entity : world.getChunkAt(chunkX, chunkZ).getEntities()) {
                BukkitFurniture furniture = CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity);
                if (furniture == null || !furniture.isValid()) {
                    continue;
                }
                Location fLoc = furniture.location();
                if (fLoc != null
                        && fLoc.getBlockX() == block.getX()
                        && fLoc.getBlockY() == block.getY()
                        && fLoc.getBlockZ() == block.getZ()) {
                    return furniture;
                }
            }
        }
        catch (Throwable ignored) {
        }
        return null;
    }

    SimpleStorageFurnitureController findStorageController(BukkitFurniture furniture) {
        if (furniture == null || furniture.config == null || furniture.controller == null) {
            return null;
        }
        List<FurnitureBehaviorTemplate> behaviors = furniture.config.behaviors();
        for (int i = 0; i < behaviors.size(); i++) {
            SimpleStorageFurnitureController ctrl = furniture.controller.get(SimpleStorageFurnitureController.class, i);
            if (ctrl != null) {
                return ctrl;
            }
        }
        return null;
    }

    DisplayItemFurnitureController findDisplayController(BukkitFurniture furniture) {
        if (furniture == null || furniture.config == null || furniture.controller == null) {
            return null;
        }
        List<FurnitureBehaviorTemplate> behaviors = furniture.config.behaviors();
        for (int i = 0; i < behaviors.size(); i++) {
            DisplayItemFurnitureController ctrl = furniture.controller.get(DisplayItemFurnitureController.class, i);
            if (ctrl != null) {
                return ctrl;
            }
        }
        return null;
    }

    Inventory getFurnitureStorageInventory(BukkitFurniture furniture) {
        SimpleStorageFurnitureController ctrl = findStorageController(furniture);
        if (ctrl == null || SIMPLE_STORAGE_INVENTORY_FIELD == null) {
            return null;
        }
        try {
            return (Inventory) SIMPLE_STORAGE_INVENTORY_FIELD.get(ctrl);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    ItemStack getDisplayItem(DisplayItemFurnitureController ctrl) {
        if (ctrl == null || DISPLAY_SAVED_ITEM_FIELD == null) {
            return null;
        }
        try {
            Object raw = DISPLAY_SAVED_ITEM_FIELD.get(ctrl);
            if (raw instanceof BukkitItem bukkitItem && !bukkitItem.isEmpty()) {
                ItemStack stack = bukkitItem.getBukkitItem();
                return stack == null ? null : stack.clone();
            }
        }
        catch (Throwable ignored) {
        }
        return null;
    }

    boolean setDisplayItem(BukkitFurniture furniture, DisplayItemFurnitureController ctrl, ItemStack stack) {
        if (ctrl == null || DISPLAY_SAVED_ITEM_FIELD == null) {
            return false;
        }
        try {
            Item wrapped = (stack == null || stack.getType().isAir() || stack.getAmount() <= 0)
                    ? Item.empty()
                    : BukkitAdaptor.adapt(stack.clone());
            DISPLAY_SAVED_ITEM_FIELD.set(ctrl, wrapped);
            furniture.setUnsaved();
            furniture.saveIfDirty();
            furniture.refreshElements();
            return true;
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    void clearFurnitureInventories(BukkitFurniture furniture) {
        Inventory storage = getFurnitureStorageInventory(furniture);
        if (storage != null) {
            Location fLoc = furniture.location();
            if (fLoc != null) {
                InventoryChangeListener.flushPendingContainer(storage, fLoc);
            }
            storage.clear();
        }
        DisplayItemFurnitureController display = findDisplayController(furniture);
        if (display != null && DISPLAY_SAVED_ITEM_FIELD != null) {
            try {
                DISPLAY_SAVED_ITEM_FIELD.set(display, Item.empty());
            }
            catch (Throwable ignored) {
            }
        }
    }

    /**
     * Captures {@link FurniturePersistentData} bytes with any separately logged container/display
     * entries stripped from {@code CUSTOM_DATA} to prevent double-restore item duplication, while
     * preserving {@code variant}, {@code item} (dye color & drops), and non-container behavior data.
     */
    byte[] captureStrippedFurniturePdcBytes(BukkitFurniture furniture) {
        if (furniture == null || furniture.persistentData == null) {
            return null;
        }
        try {
            furniture.saveIfDirty();
            byte[] raw = furniture.persistentData.toBytes();
            if (raw == null || raw.length == 0) {
                return null;
            }
            List<String> keysToStrip = collectContainerDataKeys(furniture);
            if (keysToStrip.isEmpty()) {
                return raw;
            }
            FurniturePersistentData copy = FurniturePersistentData.fromBytes(raw);
            Object customData = copy.getTag(FurniturePersistentData.CUSTOM_DATA);
            if (customData != null) {
                stripKeysFromTag(customData, keysToStrip);
                if (isTagEmpty(customData)) {
                    copy.removeTag(FurniturePersistentData.CUSTOM_DATA);
                }
            }
            return copy.toBytes();
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private List<String> collectContainerDataKeys(BukkitFurniture furniture) {
        List<String> keys = new ArrayList<>(2);
        SimpleStorageFurnitureController storage = findStorageController(furniture);
        if (storage != null) {
            String customKey = DEFAULT_FURNITURE_STORAGE_KEY;
            if (SIMPLE_STORAGE_TEMPLATE_FIELD != null) {
                try {
                    Object tpl = SIMPLE_STORAGE_TEMPLATE_FIELD.get(storage);
                    if (tpl instanceof SimpleStorageFurnitureBehaviorTemplate template && template.customDataKey != null) {
                        customKey = template.customDataKey;
                    }
                }
                catch (Throwable ignored) {
                }
            }
            keys.add(customKey);
        }
        DisplayItemFurnitureController display = findDisplayController(furniture);
        if (display != null) {
            String customKey = DEFAULT_FURNITURE_DISPLAY_KEY;
            if (DISPLAY_BEHAVIOR_FIELD != null) {
                try {
                    Object tpl = DISPLAY_BEHAVIOR_FIELD.get(display);
                    if (tpl instanceof DisplayItemFurnitureBehaviorTemplate template && template.customDataKey != null) {
                        customKey = template.customDataKey;
                    }
                }
                catch (Throwable ignored) {
                }
            }
            keys.add(customKey);
        }
        return keys;
    }

    private static void stripKeysFromTag(Object compoundTag, List<String> keys) {
        try {
            Method removeMethod = compoundTag.getClass().getMethod("remove", String.class);
            for (String key : keys) {
                removeMethod.invoke(compoundTag, key);
            }
        }
        catch (Throwable ignored) {
        }
    }

    private static boolean isTagEmpty(Object compoundTag) {
        try {
            Method isEmptyMethod = compoundTag.getClass().getMethod("isEmpty");
            Object result = isEmptyMethod.invoke(compoundTag);
            return Boolean.TRUE.equals(result);
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    // --- Localization & Completion Snapshot ---

    @Override
    public CraftEngineLocaleSnapshot localeSnapshot() {
        return localeSnapshot;
    }

    @Override
    public boolean isKnownLoadedId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        String normalized = id.toLowerCase(Locale.ROOT);
        if (localeSnapshot.containsLoadedId(normalized)) {
            return true;
        }
        return isCustomItemId(normalized) || isCustomBlockId(normalized) || isCustomFurnitureId(normalized);
    }

    @Override
    public Set<String> loadedIds() {
        CraftEngineLocaleSnapshot snapshot = localeSnapshot;
        return snapshot == null ? Collections.emptySet() : snapshot.loadedIds();
    }

    @Override
    public LoadedCounts loadedCounts() {
        return loadedCounts;
    }

    @Override
    public void refreshLocaleSnapshot() {
        try {
            TranslationManager translationManager = TranslationManager.instance();
            ClientLangData zhClientLang = null;
            if (translationManager != null && translationManager.clientLangData() != null) {
                zhClientLang = translationManager.clientLangData().get("zh_cn");
            }
            Map<String, ServerLangData> serverLangData = readServerLangData(translationManager);

            CraftEngineLocaleSnapshot.Builder builder = CraftEngineLocaleSnapshot.builder();

            // 1. Custom Items (highest priority: processors / clientBoundProcessors -> clientLangData -> serverLangData)
            Map<Key, ItemDefinition> loadedItems = CraftEngineItems.loadedItems();
            for (Map.Entry<Key, ItemDefinition> entry : loadedItems.entrySet()) {
                Key key = entry.getKey();
                ItemDefinition def = entry.getValue();
                String id = key.asString().toLowerCase(Locale.ROOT);
                builder.registerId(id);

                resolveItemLocalization(builder, id, key, def, translationManager, zhClientLang, serverLangData);
            }

            // 2. Custom Blocks (block clientLang -> serverLang -> fallback to same-ID item)
            Map<Key, BlockDefinition> loadedBlocks = CraftEngineBlocks.loadedBlocks();
            for (Key key : loadedBlocks.keySet()) {
                String id = key.asString().toLowerCase(Locale.ROOT);
                builder.registerId(id);
                String blockClientKey = "block." + key.namespace() + "." + key.value();
                resolveBlockOrFurnitureFallback(builder, id, blockClientKey, null, translationManager, zhClientLang, serverLangData);
            }

            // 3. Custom Furniture (furniture clientLang -> serverLang -> fallback to settings().itemId() or same-ID item)
            Map<Key, FurnitureDefinition> loadedFurniture = CraftEngineFurniture.loadedFurniture();
            for (Map.Entry<Key, FurnitureDefinition> entry : loadedFurniture.entrySet()) {
                Key key = entry.getKey();
                FurnitureDefinition def = entry.getValue();
                String id = key.asString().toLowerCase(Locale.ROOT);
                builder.registerId(id);
                String furnitureClientKey = "furniture." + key.namespace() + "." + key.value();
                String fallbackItemId = (def != null && def.settings() != null && def.settings().itemId() != null)
                        ? def.settings().itemId().asString().toLowerCase(Locale.ROOT)
                        : null;
                resolveBlockOrFurnitureFallback(builder, id, furnitureClientKey, fallbackItemId, translationManager, zhClientLang, serverLangData);
            }

            this.localeSnapshot = builder.build();
            this.loadedCounts = new LoadedCounts(loadedItems.size(), loadedBlocks.size(), loadedFurniture.size());
        }
        catch (Throwable ignored) {
        }
    }

    private void resolveItemLocalization(
            CraftEngineLocaleSnapshot.Builder builder,
            String id,
            Key key,
            ItemDefinition def,
            TranslationManager translationManager,
            ClientLangData zhClientLang,
            Map<String, ServerLangData> serverLangData) {
        String rawTemplate = extractItemNameTemplate(def);
        String explicitClientKey = extractFirstLangTagKey(rawTemplate);
        String zhName = null;
        if (rawTemplate != null && !rawTemplate.isEmpty()) {
            String expanded = expandTemplateToZh(rawTemplate, translationManager, zhClientLang, serverLangData);
            zhName = CraftEngineLocaleSnapshot.stripFormatting(expanded);
        }

        String defaultItemKey = "item." + key.namespace() + "." + key.value();
        String defaultBlockKey = "block." + key.namespace() + "." + key.value();
        String clientKey = explicitClientKey != null
                ? explicitClientKey
                : resolveFallbackClientKey(zhClientLang, defaultItemKey, defaultBlockKey);

        zhName = resolveClientZhName(zhName, explicitClientKey, clientKey, zhClientLang, defaultItemKey, defaultBlockKey);
        if (zhName == null) {
            zhName = resolveServerZhFallback(defaultItemKey, defaultBlockKey, translationManager, serverLangData);
        }

        if (clientKey != null) {
            builder.putClientKey(id, clientKey);
        }
        if (zhName != null) {
            builder.putChineseName(id, zhName);
        }
    }

    private static String extractFirstLangTagKey(String rawTemplate) {
        if (rawTemplate == null || rawTemplate.isEmpty()) {
            return null;
        }
        Matcher langMatcher = LANG_TAG_PATTERN.matcher(rawTemplate);
        return langMatcher.find() ? langMatcher.group(1) : null;
    }

    private static String resolveFallbackClientKey(ClientLangData zhClientLang, String defaultItemKey, String defaultBlockKey) {
        if (zhClientLang == null) {
            return null;
        }
        if (zhClientLang.translate(defaultItemKey) != null) {
            return defaultItemKey;
        }
        if (zhClientLang.translate(defaultBlockKey) != null) {
            return defaultBlockKey;
        }
        return null;
    }

    private static String resolveClientZhName(
            String existingZhName,
            String explicitClientKey,
            String effectiveClientKey,
            ClientLangData zhClientLang,
            String defaultItemKey,
            String defaultBlockKey) {
        if (existingZhName != null || zhClientLang == null) {
            return existingZhName;
        }
        if (explicitClientKey != null && zhClientLang.translate(explicitClientKey) == null) {
            // Keep explicit <lang:...> key even if zh_cn override wasn't found; check if any zh translation exists
            String defaultItemZh = zhClientLang.translate(defaultItemKey);
            if (defaultItemZh != null) {
                return defaultItemZh;
            }
        }
        String fromClient = effectiveClientKey != null ? zhClientLang.translate(effectiveClientKey) : null;
        if (fromClient == null) {
            fromClient = zhClientLang.translate(defaultItemKey);
        }
        if (fromClient == null) {
            fromClient = zhClientLang.translate(defaultBlockKey);
        }
        return CraftEngineLocaleSnapshot.stripFormatting(fromClient);
    }

    private String resolveServerZhFallback(
            String defaultItemKey,
            String defaultBlockKey,
            TranslationManager translationManager,
            Map<String, ServerLangData> serverLangData) {
        String zhName = lookupServerZh(defaultItemKey, translationManager, serverLangData);
        return zhName != null ? zhName : lookupServerZh(defaultBlockKey, translationManager, serverLangData);
    }

    private void resolveBlockOrFurnitureFallback(
            CraftEngineLocaleSnapshot.Builder builder,
            String id,
            String primaryClientKey,
            String linkedItemId,
            TranslationManager translationManager,
            ClientLangData zhClientLang,
            Map<String, ServerLangData> serverLangData) {
        if (zhClientLang != null) {
            String direct = zhClientLang.translate(primaryClientKey);
            if (direct != null) {
                builder.putClientKey(id, primaryClientKey);
                builder.putChineseName(id, direct);
                return;
            }
        }
        String serverZh = lookupServerZh(primaryClientKey, translationManager, serverLangData);
        if (serverZh != null) {
            builder.putChineseName(id, serverZh);
            return;
        }
        if (linkedItemId != null) {
            String linkedClientKey = builder.getClientKey(linkedItemId);
            String linkedZh = builder.getChineseName(linkedItemId);
            if (linkedClientKey != null) {
                builder.putClientKey(id, linkedClientKey);
            }
            if (linkedZh != null) {
                builder.putChineseName(id, linkedZh);
            }
        }
    }

    String extractItemNameTemplate(ItemDefinition def) {
        if (def == null) {
            return null;
        }
        String found = findNameInProcessors(readClientBoundProcessors(def));
        return found != null ? found : findNameInProcessors(def.processors());
    }

    static Map<String, ServerLangData> readServerLangData(TranslationManager translationManager) {
        if (translationManager == null) {
            return Collections.emptyMap();
        }
        try {
            Map<String, ServerLangData> data = translationManager.serverLangData();
            return data == null ? Collections.emptyMap() : data;
        }
        catch (NoSuchMethodError ignored) {
            return Collections.emptyMap();
        }
    }

    private static Object[] readClientBoundProcessors(ItemDefinition def) {
        if (CLIENT_BOUND_PROCESSORS_METHOD == null) {
            return null;
        }
        try {
            return (Object[]) CLIENT_BOUND_PROCESSORS_METHOD.invoke(def);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private String findNameInProcessors(Object[] processors) {
        if (processors == null) {
            return null;
        }
        for (Object processor : processors) {
            String name = extractProcessorName(processor);
            if (name != null) {
                return name;
            }
        }
        return null;
    }

    private String extractProcessorName(Object processor) {
        if (processor instanceof ItemNameProcessor itemName) {
            return itemName.itemName();
        }
        if (processor instanceof CustomNameProcessor customName) {
            return customName.customName();
        }
        if (processor instanceof OverwritableItemNameProcessor && OVERWRITABLE_MODIFIER_FIELD != null) {
            try {
                Object inner = OVERWRITABLE_MODIFIER_FIELD.get(processor);
                if (inner instanceof ItemNameProcessor itemName) {
                    return itemName.itemName();
                }
            }
            catch (Throwable ignored) {
            }
        }
        return null;
    }

    private String expandTemplateToZh(
            String template,
            TranslationManager translationManager,
            ClientLangData zhClientLang,
            Map<String, ServerLangData> serverLangData) {
        String current = template;

        Matcher l10nMatcher = L10N_TAG_PATTERN.matcher(current);
        StringBuffer l10nBuf = new StringBuffer();
        while (l10nMatcher.find()) {
            String key = l10nMatcher.group(1);
            String resolved = lookupServerZh(key, translationManager, serverLangData);
            l10nMatcher.appendReplacement(l10nBuf, Matcher.quoteReplacement(resolved != null ? resolved : ""));
        }
        l10nMatcher.appendTail(l10nBuf);
        current = l10nBuf.toString();

        Matcher langMatcher = LANG_TAG_PATTERN.matcher(current);
        StringBuffer langBuf = new StringBuffer();
        while (langMatcher.find()) {
            String key = langMatcher.group(1);
            String resolved = zhClientLang != null ? zhClientLang.translate(key) : null;
            if (resolved == null) {
                resolved = lookupServerZh(key, translationManager, serverLangData);
            }
            langMatcher.appendReplacement(langBuf, Matcher.quoteReplacement(resolved != null ? resolved : ""));
        }
        langMatcher.appendTail(langBuf);
        return langBuf.toString();
    }

    private String lookupServerZh(String key, TranslationManager translationManager, Map<String, ServerLangData> serverLangData) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        if (serverLangData != null) {
            ServerLangData langData = serverLangData.get(key);
            if (langData != null) {
                String value = langData.translate(Locale.SIMPLIFIED_CHINESE);
                if (value != null && !value.isEmpty()) {
                    return CraftEngineLocaleSnapshot.stripFormatting(value);
                }
            }
        }
        if (translationManager != null) {
            try {
                String plain = translationManager.plainTranslation(key, Locale.SIMPLIFIED_CHINESE);
                if (plain != null && !plain.isEmpty() && !plain.equals(key)) {
                    return CraftEngineLocaleSnapshot.stripFormatting(plain);
                }
            }
            catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Key parseKey(String id) {
        if (id == null || id.isEmpty() || !id.contains(":")) {
            return null;
        }
        try {
            return Key.of(id.trim().toLowerCase(Locale.ROOT));
        }
        catch (Throwable ignored) {
            return null;
        }
    }
}
