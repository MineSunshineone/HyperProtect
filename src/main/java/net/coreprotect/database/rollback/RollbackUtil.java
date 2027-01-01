package net.coreprotect.database.rollback;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.bukkit.FireworkEffect;
import org.bukkit.FireworkEffect.Builder;
import org.bukkit.Location;
import org.bukkit.Material;
import net.coreprotect.utility.HorseContainerUtils;
import org.bukkit.entity.EntityType;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Jukebox;
import org.bukkit.block.ShulkerBox;
import org.bukkit.block.banner.Pattern;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SuspiciousStewMeta;
import org.bukkit.potion.PotionEffect;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.statement.BlockStatement;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.utility.AttributeUtils;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.entity.HangingUtil;
import net.coreprotect.utility.serialize.ItemMetaHandler;

public class RollbackUtil extends Lookup {

    public static Object resolveBlockContainer(Block block) {
        BlockState state = block.getState();
        return state instanceof Jukebox ? state : BlockUtils.getContainerInventory(state, false);
    }

    public static ContainerTarget resolveContainer(Block block, ContainerItem item) {
        boolean frameRow = !item.faceData.isEmpty();
        BlockFace face = frameRow ? HangingUtil.parseFrameFace(item.faceData) : null;
        if (isInvalidContainerItemTarget(frameRow, face, item)) {
            return null;
        }

        if (!frameRow && !item.armorStand) {
            ContainerTarget blockTarget = resolveDirectBlockContainerTarget(block);
            if (blockTarget != null) {
                return blockTarget;
            }
        }

        return resolveEntityContainerTarget(block, item, frameRow, face);
    }

    private static boolean isInvalidContainerItemTarget(boolean frameRow, BlockFace face, ContainerItem item) {
        if (frameRow && (face == null || item.armorStand)) {
            return true;
        }
        return item.armorStand && (item.slot < 0 || item.slot > 5);
    }

    private static ContainerTarget resolveDirectBlockContainerTarget(Block block) {
        Material type = block.getType();
        if (BlockGroup.CONTAINERS.contains(type)) {
            Object container = resolveBlockContainer(block);
            if (container != null) {
                return new ContainerTarget(type, container, false, block);
            }
        }
        Inventory ceInventory = CraftEngineBridge.resolveBlockOrFurnitureInventory(block);
        if (ceInventory != null) {
            return new ContainerTarget(Material.CHEST, ceInventory, true, block);
        }
        if (CraftEngineBridge.hasDisplayFurniture(block)) {
            return new ContainerTarget(Material.CHEST, new CraftEngineDisplayTarget(block), true, block);
        }
        return null;
    }

    private static ContainerTarget resolveEntityContainerTarget(Block block, ContainerItem item, boolean frameRow, BlockFace face) {
        ContainerTarget target = null;
        for (Entity entity : block.getChunk().getEntities()) {
            ContainerTarget candidate = matchEntityContainerCandidate(entity, block, item, frameRow, face);
            if (candidate != null) {
                if (target != null) {
                    return null;
                }
                target = candidate;
            }
        }
        return target;
    }

    private static ContainerTarget matchEntityContainerCandidate(Entity entity, Block block, ContainerItem item, boolean frameRow, BlockFace face) {
        if ((!(entity instanceof ItemFrame) && !(entity instanceof ArmorStand)) || !isEntityAtBlock(entity, block)) {
            return null;
        }
        if (entity instanceof ItemFrame && !item.armorStand && (face == null || ((ItemFrame) entity).getFacing() == face)) {
            return new ContainerTarget(Material.ITEM_FRAME, entity);
        }
        if (entity instanceof ArmorStand && !frameRow) {
            EntityEquipment equipment = ItemUtils.getEntityEquipment((ArmorStand) entity);
            if (equipment != null) {
                return new ContainerTarget(Material.ARMOR_STAND, equipment);
            }
        }
        return null;
    }

    private static boolean isEntityAtBlock(Entity entity, Block block) {
        Location location = entity.getLocation();
        return location.getBlockX() == block.getX()
                && location.getBlockY() == block.getY()
                && location.getBlockZ() == block.getZ();
    }

    public static final class ContainerTarget {
        private final Material type;
        private final Object container;
        private final boolean craftEngine;
        private final Block block;

        private ContainerTarget(Material type, Object container) {
            this(type, container, false, null);
        }

        private ContainerTarget(Material type, Object container, boolean craftEngine, Block block) {
            this.type = type;
            this.container = container;
            this.craftEngine = craftEngine;
            this.block = block;
        }

        public Material type() {
            return type;
        }

        public Object container() {
            return container;
        }

        public boolean isCraftEngine() {
            return craftEngine;
        }

        public Block block() {
            return block;
        }
    }

    public static final class CraftEngineDisplayTarget {
        private final Block block;

        private CraftEngineDisplayTarget(Block block) {
            this.block = block;
        }

        public Block block() {
            return block;
        }
    }

    public static final class ContainerItem {
        private final int slot;
        private final String faceData;
        private final ItemStack stack;
        private final boolean armorStand;

        private ContainerItem(int slot, String faceData, ItemStack stack, boolean armorStand) {
            this.slot = slot;
            this.faceData = faceData;
            this.stack = stack;
            this.armorStand = armorStand;
        }

        public int slot() {
            return slot;
        }

        public String faceData() {
            return faceData;
        }

        public ItemStack stack() {
            return stack;
        }

        public boolean armorStand() {
            return armorStand;
        }

        public boolean sameTarget(ContainerItem previous) {
            if (previous == null || armorStand != previous.armorStand || !faceData.equals(previous.faceData)) {
                return false;
            }
            return !armorStand || (slot >= 0 && slot < 6) == (previous.slot >= 0 && previous.slot < 6);
        }

        private Object[] toLegacyArray() {
            return new Object[] { slot, faceData, stack };
        }
    }

    protected static int modifyContainerItems(Material type, Object container, int slot, ItemStack item, int action) {
        return replayContainerItems(type, container, slot, item, action).modifiedArmorSlot();
    }

    public static ContainerReplayResult replayContainerItems(Material type, Object container, int slot, ItemStack item, int action) {
        if (isInvalidReplayRequest(container, item, action)) {
            return ContainerReplayResult.REJECTED;
        }
        try {
            if (container instanceof EntityEquipment && type == Material.ARMOR_STAND) {
                return replayEquipment((EntityEquipment) container, slot, item, action);
            }
            if (container instanceof ItemFrame frame) {
                return replaySingleSlot(frame.getItem(), item, action, replacement -> {
                    frame.setItem(replacement);
                    return true;
                });
            }
            if (type == Material.JUKEBOX) {
                return replayJukeboxRecord(container, item, action);
            }
            if (container instanceof CraftEngineDisplayTarget displayTarget) {
                ItemStack current = CraftEngineBridge.getDisplayFurnitureItem(displayTarget.block());
                return replaySingleSlot(current, item, action,
                        replacement -> CraftEngineBridge.setDisplayFurnitureItem(displayTarget.block(), replacement));
            }
            if (container instanceof Inventory inventory) {
                return action == ItemTransactionActions.ADD ? restoreInventoryItems(type, inventory, item) : removeInventoryItems(inventory, item);
            }
        }
        catch (RuntimeException e) {
            ErrorReporter.report(e);
        }
        return ContainerReplayResult.REJECTED;
    }

    private static boolean isInvalidReplayRequest(Object container, ItemStack item, int action) {
        return container == null
                || ItemUtils.isEmptyContainerSlot(item)
                || action < ItemTransactionActions.REMOVE
                || action > ItemTransactionActions.ADD;
    }

    private static ContainerReplayResult replayJukeboxRecord(Object container, ItemStack item, int action) {
        Object state = container instanceof Inventory ? ((Inventory) container).getHolder() : container;
        if (state instanceof Jukebox jukebox) {
            return replaySingleSlot(jukebox.getRecord(), item, action, replacement -> {
                jukebox.setRecord(replacement);
                return jukebox.update();
            });
        }
        return ContainerReplayResult.REJECTED;
    }

    private static ContainerReplayResult replayEquipment(EntityEquipment equipment, int slot, ItemStack item, int action) {
        if (slot >= 0 && slot < 4) {
            ItemStack[] armor = equipment.getArmorContents().clone();
            return replaySingleSlot(armor[slot], item, action, replacement -> {
                armor[slot] = replacement;
                equipment.setArmorContents(armor);
                return true;
            });
        }
        if (slot == 4 || slot == 5) {
            ItemStack current = slot == 4 ? equipment.getItemInMainHand() : equipment.getItemInOffHand();
            return replaySingleSlot(current, item, action, replacement -> {
                if (replacement != null && equipment.getHolder() instanceof ArmorStand) {
                    ((ArmorStand) equipment.getHolder()).setArms(true);
                }
                if (slot == 4) {
                    equipment.setItemInMainHand(replacement);
                }
                else {
                    equipment.setItemInOffHand(replacement);
                }
                return true;
            });
        }
        return ContainerReplayResult.REJECTED;
    }

    private static ContainerReplayResult replaySingleSlot(ItemStack current, ItemStack item, int action, Predicate<ItemStack> update) {
        boolean empty = ItemUtils.isEmptyContainerSlot(current);
        if (item.getAmount() != 1 || (!empty && (current.getAmount() != 1 || !current.isSimilar(item)))) {
            return ContainerReplayResult.REJECTED;
        }
        if ((action == ItemTransactionActions.REMOVE && empty) || (action == ItemTransactionActions.ADD && !empty)) {
            return ContainerReplayResult.UNCHANGED;
        }
        ItemStack replacement = action == ItemTransactionActions.ADD ? copyWithAmount(item, 1) : null;
        return update.test(replacement) ? new ContainerReplayResult(true, 1, -1) : ContainerReplayResult.REJECTED;
    }

    private static ContainerReplayResult restoreInventoryItems(Material type, Inventory inventory, ItemStack item) {
        ItemStack[] storage = inventory.getStorageContents().clone();
        PlayerInventory playerInventory = inventory instanceof PlayerInventory ? (PlayerInventory) inventory : null;
        int remaining = item.getAmount();
        int armorSlot = playerInventory == null ? -1 : ItemUtils.getPlayerArmorSlot(item.getType());
        ItemStack[] armor = armorSlot < 0 ? null : playerInventory.getArmorContents().clone();
        if (armor != null && ItemUtils.isEmptyContainerSlot(armor[armorSlot])) {
            armor[armorSlot] = copyWithAmount(item, 1);
            remaining--;
        }
        else {
            armorSlot = -1;
        }

        int afterStorage = insertIntoStorageSnapshot(type, storage, item, remaining, inventory.getMaxStackSize());
        boolean storageChanged = remaining != afterStorage;
        remaining = afterStorage;

        ItemStack offhand = resolveRestoredOffhand(playerInventory, item, remaining, inventory.getMaxStackSize());
        if (offhand != null) {
            remaining = 0;
        }
        if (remaining > 0) {
            return ContainerReplayResult.REJECTED;
        }

        applyRestoredInventorySnapshot(inventory, playerInventory, storage, storageChanged, armor, armorSlot, offhand);
        return new ContainerReplayResult(true, item.getAmount(), armorSlot);
    }

    private static int insertIntoStorageSnapshot(Material type, ItemStack[] storage, ItemStack item, int remaining, int maxStackSize) {
        if (type != null && BukkitAdapter.ADAPTER.isChiseledBookshelf(type)) {
            for (int index = 0; index < storage.length && remaining > 0; index++) {
                if (ItemUtils.isEmptyContainerSlot(storage[index])) {
                    storage[index] = copyWithAmount(item, 1);
                    remaining--;
                }
            }
            return remaining;
        }
        return (int) ItemUtils.insertIntoContainerSnapshot(storage, item, remaining, maxStackSize);
    }

    private static ItemStack resolveRestoredOffhand(PlayerInventory playerInventory, ItemStack item, int remaining, int maxStackSize) {
        if (remaining <= 0 || playerInventory == null) {
            return null;
        }
        ItemStack current = playerInventory.getItemInOffHand();
        boolean empty = ItemUtils.isEmptyContainerSlot(current);
        int existing = empty ? 0 : current.getAmount();
        if ((empty || current.isSimilar(item)) && remaining <= ItemUtils.getContainerStackLimit(item, maxStackSize) - existing) {
            return copyWithAmount(item, existing + remaining);
        }
        return null;
    }

    private static void applyRestoredInventorySnapshot(Inventory inventory, PlayerInventory playerInventory,
            ItemStack[] storage, boolean storageChanged, ItemStack[] armor, int armorSlot, ItemStack offhand) {
        if (storageChanged) {
            inventory.setStorageContents(storage);
        }
        if (armorSlot >= 0) {
            playerInventory.setArmorContents(armor);
        }
        if (offhand != null) {
            playerInventory.setItemInOffHand(offhand);
        }
    }

    private static ContainerReplayResult removeInventoryItems(Inventory inventory, ItemStack item) {
        boolean playerInventory = inventory instanceof PlayerInventory;
        ItemStack[] contents = (playerInventory ? inventory.getContents() : inventory.getStorageContents()).clone();
        ContainerReplayResult result = removeFromStorage(contents, item);
        if (result.modifiedAmount() > 0) {
            if (playerInventory) {
                inventory.setContents(contents);
            }
            else {
                inventory.setStorageContents(contents);
            }
        }
        return result;
    }

    static ContainerReplayResult replayStorageItems(ItemStack[] contents, ItemStack item, boolean add, int limit, EntityType type) {
        if (!HorseContainerUtils.isHorseContainer(type)) return replayStorageItems(contents, item, add, limit);
        ItemStack[] staged = ItemUtils.getContainerState(contents);
        if (!modifyTransactionContents(staged, item, add ? 1 : 0, limit, type)) return ContainerReplayResult.REJECTED;
        System.arraycopy(staged, 0, contents, 0, contents.length);
        return new ContainerReplayResult(true, item.getAmount(), -1);
    }

    private static boolean modifyTransactionContents(ItemStack[] contents, ItemStack itemStack, int action, int inventoryMaxStackSize, EntityType entityType) {
        if (action == 0) {
            return removeTransactionContents(contents, itemStack, entityType);
        }
        int maxStackSize = resolveTransactionStackLimit(itemStack, inventoryMaxStackSize);
        int remaining = mergeExistingTransactionStacks(contents, itemStack, itemStack.getAmount(), maxStackSize, entityType);
        remaining = fillEmptyTransactionSlots(contents, itemStack, remaining, maxStackSize, entityType);
        return remaining == 0;
    }

    private static boolean removeTransactionContents(ItemStack[] contents, ItemStack itemStack, EntityType entityType) {
        int remaining = itemStack.getAmount();
        for (int index = contents.length - 1; index >= 0 && remaining > 0; index--) {
            ItemStack current = contents[index];
            if (!acceptsTransactionItem(entityType, index, itemStack.getType()) || current == null || !current.isSimilar(itemStack)) {
                continue;
            }
            int removed = Math.min(remaining, current.getAmount());
            remaining -= removed;
            if (removed == current.getAmount()) {
                contents[index] = null;
            }
            else {
                current.setAmount(current.getAmount() - removed);
            }
        }
        return remaining == 0;
    }

    private static int resolveTransactionStackLimit(ItemStack itemStack, int inventoryMaxStackSize) {
        int maxStackSize = itemStack.getMaxStackSize();
        if (inventoryMaxStackSize > 0 && (maxStackSize < 0 || inventoryMaxStackSize < maxStackSize)) {
            maxStackSize = inventoryMaxStackSize;
        }
        return Math.max(1, maxStackSize);
    }

    private static int mergeExistingTransactionStacks(ItemStack[] contents, ItemStack itemStack, int remaining, int maxStackSize, EntityType entityType) {
        for (int index = 0; index < contents.length; index++) {
            if (remaining <= 0) {
                return 0;
            }
            ItemStack current = contents[index];
            int slotMaxStackSize = transactionSlotLimit(entityType, index, maxStackSize);
            if (!acceptsTransactionItem(entityType, index, itemStack.getType()) || current == null || !current.isSimilar(itemStack) || current.getAmount() >= slotMaxStackSize) {
                continue;
            }
            int added = Math.min(remaining, slotMaxStackSize - current.getAmount());
            current.setAmount(current.getAmount() + added);
            remaining -= added;
        }
        return remaining;
    }

    private static int fillEmptyTransactionSlots(ItemStack[] contents, ItemStack itemStack, int remaining, int maxStackSize, EntityType entityType) {
        for (int index = 0; index < contents.length && remaining > 0; index++) {
            ItemStack current = contents[index];
            if (!acceptsTransactionItem(entityType, index, itemStack.getType()) || (current != null && current.getType() != Material.AIR)) {
                continue;
            }
            int added = Math.min(remaining, transactionSlotLimit(entityType, index, maxStackSize));
            ItemStack addedItem = itemStack.clone();
            addedItem.setAmount(added);
            contents[index] = addedItem;
            remaining -= added;
        }
        return remaining;
    }

    private static boolean acceptsTransactionItem(EntityType type, int slot, Material material) {
        if (!HorseContainerUtils.isHorseContainer(type) || slot >= 2) {
            return true;
        }
        if (slot == 0) {
            return (type == EntityType.DONKEY || type == EntityType.MULE) && material == Material.SADDLE;
        }
        String name = material.name();
        return (type == EntityType.LLAMA || type == EntityType.TRADER_LLAMA) && name.endsWith("_CARPET") && !name.equals("MOSS_CARPET") && !name.equals("PALE_MOSS_CARPET");
    }

    private static int transactionSlotLimit(EntityType type, int slot, int storageLimit) {
        return HorseContainerUtils.isHorseContainer(type) && slot < 2 ? 1 : storageLimit;
    }

    static ContainerReplayResult replayStorageItems(ItemStack[] contents, ItemStack item, boolean add, int inventoryMaxStackSize) {
        ItemStack[] staged = contents.clone();
        ContainerReplayResult result;
        if (add) {
            long remaining = ItemUtils.insertIntoContainerSnapshot(staged, item, item.getAmount(), inventoryMaxStackSize);
            result = remaining == 0 ? new ContainerReplayResult(true, item.getAmount(), -1) : ContainerReplayResult.REJECTED;
        }
        else {
            result = removeFromStorage(staged, item);
        }
        if (result.modifiedAmount() > 0) {
            System.arraycopy(staged, 0, contents, 0, staged.length);
        }
        return result;
    }

    private static ContainerReplayResult removeFromStorage(ItemStack[] contents, ItemStack item) {
        int remaining = item.getAmount();
        for (int index = contents.length - 1; index >= 0 && remaining > 0; index--) {
            ItemStack current = contents[index];
            if (ItemUtils.isEmptyContainerSlot(current) || !current.isSimilar(item)) {
                continue;
            }
            int removed = Math.min(remaining, current.getAmount());
            int left = current.getAmount() - removed;
            contents[index] = left == 0 ? null : copyWithAmount(current, left);
            remaining -= removed;
        }
        if (remaining == item.getAmount()) {
            return ContainerReplayResult.UNCHANGED;
        }
        if (remaining > 0) {
            return ContainerReplayResult.REJECTED;
        }
        return new ContainerReplayResult(true, item.getAmount(), -1);
    }

    private static ItemStack copyWithAmount(ItemStack item, int amount) {
        ItemStack copy = item.clone();
        copy.setAmount(amount);
        return copy;
    }

    public static final class ContainerReplayResult {
        private static final ContainerReplayResult REJECTED = new ContainerReplayResult(false, 0, -1);
        private static final ContainerReplayResult UNCHANGED = new ContainerReplayResult(true, 0, -1);
        private final boolean applied;
        private final int modifiedAmount;
        private final int modifiedArmorSlot;

        private ContainerReplayResult(boolean applied, int modifiedAmount, int modifiedArmorSlot) {
            this.applied = applied;
            this.modifiedAmount = modifiedAmount;
            this.modifiedArmorSlot = modifiedArmorSlot;
        }

        public boolean applied() {
            return applied;
        }

        public int modifiedAmount() {
            return modifiedAmount;
        }

        public int modifiedArmorSlot() {
            return modifiedArmorSlot;
        }
    }

    private static void buildFireworkEffect(Builder effectBuilder, Material rowType, ItemStack itemstack) {
        try {
            FireworkEffect effect = effectBuilder.build();
            if ((rowType == Material.FIREWORK_ROCKET)) {
                FireworkMeta meta = (FireworkMeta) itemstack.getItemMeta();
                meta.addEffect(effect);
                itemstack.setItemMeta(meta);
            }
            else if ((rowType == Material.FIREWORK_STAR)) {
                FireworkEffectMeta meta = (FireworkEffectMeta) itemstack.getItemMeta();
                meta.setEffect(effect);
                itemstack.setItemMeta(meta);
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static ContainerItem decodeItemStack(ItemStack itemstack, Object list, String fallbackCustomId, int fallbackAmount) {
        int targetAmount = itemstack != null ? itemstack.getAmount() : fallbackAmount;
        ItemDecodeState state = new ItemDecodeState(fallbackCustomId);
        if (list == null) {
            return state.toContainerItem(resolveFallbackItemStack(itemstack, state, targetAmount));
        }

        try {
            List<Object> metaList = (List<Object>) list;
            boolean structuredList = !metaList.isEmpty() && metaList.get(0) instanceof List<?>;
            if (structuredList) {
                ItemStack restored = scanCraftEngineFastPath((List<List<Map<String, Object>>>) list, state, targetAmount);
                if (restored != null) {
                    return state.toContainerItem(restored);
                }
            }

            itemstack = resolveFallbackItemStack(itemstack, state, targetAmount);
            if (itemstack == null) {
                return state.toContainerItem(null);
            }

            Material rowType = itemstack.getType();
            if (!metaList.isEmpty() && !structuredList) {
                applyLegacyFlatItemMeta(itemstack, rowType, metaList);
                return state.toContainerItem(itemstack);
            }

            applyStructuredItemMeta(itemstack, rowType, (List<List<Map<String, Object>>>) list, state);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return state.toContainerItem(itemstack);
    }

    private static final class ItemDecodeState {
        private int slot = 0;
        private String faceData = "";
        private boolean armorStand = false;
        private byte[] rawItemBytes = null;
        private String ceId;
        private String baseMatName = null;

        private ItemDecodeState(String fallbackCustomId) {
            this.ceId = fallbackCustomId;
        }

        private ContainerItem toContainerItem(ItemStack stack) {
            return new ContainerItem(slot, faceData, stack, armorStand);
        }
    }

    private static final class StructuredMetaCursor {
        private int itemCount = 0;
        private Builder effectBuilder = FireworkEffect.builder();
    }

    private static ItemStack resolveFallbackItemStack(ItemStack itemstack, ItemDecodeState state, int targetAmount) {
        if (itemstack != null || targetAmount <= 0) {
            return itemstack;
        }
        if (state.ceId != null && !state.ceId.isEmpty()) {
            itemstack = CraftEngineBridge.buildCustomItem(state.ceId, targetAmount);
        }
        if (itemstack == null && state.baseMatName != null) {
            Material baseMaterial = MaterialUtils.getType(state.baseMatName);
            if (baseMaterial != null && !BlockUtils.isAir(baseMaterial) && baseMaterial.isItem()) {
                itemstack = new ItemStack(baseMaterial, targetAmount);
            }
        }
        return itemstack;
    }

    private static ItemStack scanCraftEngineFastPath(List<List<Map<String, Object>>> entries, ItemDecodeState state, int targetAmount) {
        for (List<Map<String, Object>> entryList : entries) {
            if (entryList == null || entryList.isEmpty()) {
                continue;
            }
            Map<String, Object> mapData = entryList.get(0);
            if (mapData != null && !applyPlacementMetaEntry(mapData, state)) {
                extractCraftEngineMetaEntry(mapData, state);
            }
        }
        return state.rawItemBytes != null ? deserializeRawItemBytes(state.rawItemBytes, targetAmount) : null;
    }

    private static boolean applyPlacementMetaEntry(Map<String, Object> mapData, ItemDecodeState state) {
        if (mapData.get("slot") != null) {
            state.armorStand = true;
            Object storedSlot = mapData.get("slot");
            state.slot = storedSlot instanceof Integer ? (Integer) storedSlot : -1;
            return true;
        }
        if (mapData.get("facing") != null) {
            state.faceData = String.valueOf(mapData.get("facing"));
            return true;
        }
        return false;
    }

    private static boolean isCraftEngineMetaEntry(Map<String, Object> mapData) {
        return mapData.containsKey(ItemMetaHandler.KEY_CE_ID) || mapData.containsKey(ItemMetaHandler.KEY_RAW_ITEM);
    }

    private static void extractCraftEngineMetaEntry(Map<String, Object> mapData, ItemDecodeState state) {
        if (!isCraftEngineMetaEntry(mapData)) {
            return;
        }
        Object rawObj = mapData.get(ItemMetaHandler.KEY_RAW_ITEM);
        if (rawObj instanceof byte[] bytes && bytes.length > 0) {
            state.rawItemBytes = bytes;
        }
        Object idObj = mapData.get(ItemMetaHandler.KEY_CE_ID);
        if (idObj instanceof String s && !s.isEmpty()) {
            state.ceId = s;
        }
        Object baseObj = mapData.get(ItemMetaHandler.KEY_BASE_MAT);
        if (baseObj instanceof String s && !s.isEmpty()) {
            state.baseMatName = s;
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyLegacyFlatItemMeta(ItemStack itemstack, Material rowType, List<Object> metaList) {
        if (rowType.name().endsWith("_BANNER")) {
            BannerMeta meta = (BannerMeta) itemstack.getItemMeta();
            for (Object value : metaList) {
                if (value instanceof Map) {
                    meta.addPattern(new Pattern((Map<String, Object>) value));
                }
            }
            itemstack.setItemMeta(meta);
        }
        else if (BlockGroup.SHULKER_BOXES.contains(rowType)) {
            BlockStateMeta meta = (BlockStateMeta) itemstack.getItemMeta();
            ShulkerBox shulkerBox = (ShulkerBox) meta.getBlockState();
            for (Object value : metaList) {
                ItemStack item = ItemUtils.unserializeItemStackLegacy(value);
                if (item != null) {
                    shulkerBox.getInventory().addItem(item);
                }
            }
            meta.setBlockState(shulkerBox);
            itemstack.setItemMeta(meta);
        }
    }

    private static void applyStructuredItemMeta(ItemStack itemstack, Material rowType, List<List<Map<String, Object>>> entries, ItemDecodeState state) {
        StructuredMetaCursor cursor = new StructuredMetaCursor();
        for (List<Map<String, Object>> map : entries) {
            if (map.isEmpty()) {
                handleEmptyMetaEntry(itemstack, rowType, cursor);
                continue;
            }
            Map<String, Object> mapData = map.get(0);
            if (isCraftEngineMetaEntry(mapData)) {
                continue;
            }
            applyNonEmptyMetaEntry(itemstack, rowType, map, mapData, state, cursor);
            cursor.itemCount++;
        }
    }

    private static boolean isFireworkMaterial(Material material) {
        return material == Material.FIREWORK_ROCKET || material == Material.FIREWORK_STAR;
    }

    private static void handleEmptyMetaEntry(ItemStack itemstack, Material rowType, StructuredMetaCursor cursor) {
        if (cursor.itemCount == 3 && isFireworkMaterial(rowType)) {
            buildFireworkEffect(cursor.effectBuilder, rowType, itemstack);
            cursor.itemCount = 0;
        }
        cursor.itemCount++;
    }

    private static void applyNonEmptyMetaEntry(ItemStack itemstack, Material rowType, List<Map<String, Object>> map,
            Map<String, Object> mapData, ItemDecodeState state, StructuredMetaCursor cursor) {
        if (applyPlacementMetaEntry(mapData, state)) {
            return;
        }
        if (mapData.get("modifiers") != null) {
            applyAttributeModifiersMeta(itemstack, mapData);
        }
        else if (cursor.itemCount == 0) {
            applyPrimaryItemMeta(itemstack, map, mapData);
        }
        else {
            applySecondaryItemMeta(itemstack, rowType, map, cursor);
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyAttributeModifiersMeta(ItemStack itemstack, Map<String, Object> mapData) {
        ItemMeta itemMeta = itemstack.getItemMeta();
        if (itemMeta.hasAttributeModifiers()) {
            for (Map.Entry<Attribute, AttributeModifier> entry : itemMeta.getAttributeModifiers().entries()) {
                itemMeta.removeAttributeModifier(entry.getKey(), entry.getValue());
            }
        }
        List<Object> modifiers = (List<Object>) mapData.get("modifiers");
        for (Object item : modifiers) {
            addDeserializedModifiers(itemMeta, (Map<Object, Map<String, Object>>) item);
        }
        itemstack.setItemMeta(itemMeta);
    }

    private static void addDeserializedModifiers(ItemMeta itemMeta, Map<Object, Map<String, Object>> modifiersMap) {
        for (Map.Entry<Object, Map<String, Object>> entry : modifiersMap.entrySet()) {
            try {
                Attribute attribute = AttributeUtils.resolve(entry.getKey());
                AttributeModifier modifier = AttributeModifier.deserialize(entry.getValue());
                itemMeta.addAttributeModifier(attribute, modifier);
            }
            catch (IllegalArgumentException ignored) {
                // Attribute is unavailable or the modifier cannot be applied.
            }
        }
    }

    private static void applyPrimaryItemMeta(ItemStack itemstack, List<Map<String, Object>> map, Map<String, Object> mapData) {
        ItemMeta itemMeta = itemstack.getItemMeta();
        if (itemMeta != null) {
            ItemMeta meta = ItemUtils.deserializeItemMeta(itemMeta.getClass(), mapData);
            itemstack.setItemMeta(meta);
        }
        if (map.size() > 1) {
            ItemMeta subMeta = itemstack.getItemMeta();
            if (subMeta instanceof PotionMeta potionMeta) {
                potionMeta.setColor(org.bukkit.Color.deserialize(map.get(1)));
                itemstack.setItemMeta(potionMeta);
            }
        }
    }

    private static void applySecondaryItemMeta(ItemStack itemstack, Material rowType, List<Map<String, Object>> map, StructuredMetaCursor cursor) {
        ItemMeta itemMeta = itemstack.getItemMeta();
        if (itemMeta instanceof LeatherArmorMeta leatherMeta) {
            applyLeatherColorMeta(itemstack, leatherMeta, map);
        }
        else if (itemMeta instanceof PotionMeta potionMeta) {
            applyPotionEffectsMeta(itemstack, potionMeta, map);
        }
        else if (rowType.name().endsWith("_BANNER")) {
            applyBannerPatternsMeta(itemstack, map);
        }
        else if (rowType == Material.CROSSBOW) {
            applyCrossbowProjectilesMeta(itemstack, map);
        }
        else if (rowType == Material.MAP || rowType == Material.FILLED_MAP) {
            applyMapColorMeta(itemstack, map);
        }
        else if (isFireworkMaterial(rowType)) {
            applyFireworkMetaStep(itemstack, rowType, map, cursor);
        }
        else if (rowType == Material.SUSPICIOUS_STEW) {
            applySuspiciousStewMeta(itemstack, map);
        }
        else {
            BukkitAdapter.ADAPTER.setItemMeta(rowType, itemstack, map);
        }
    }

    private static void applyLeatherColorMeta(ItemStack itemstack, LeatherArmorMeta meta, List<Map<String, Object>> map) {
        for (Map<String, Object> colorData : map) {
            meta.setColor(org.bukkit.Color.deserialize(colorData));
        }
        itemstack.setItemMeta(meta);
    }

    private static void applyPotionEffectsMeta(ItemStack itemstack, PotionMeta meta, List<Map<String, Object>> map) {
        for (Map<String, Object> potionData : map) {
            meta.addCustomEffect(new PotionEffect(potionData), true);
        }
        itemstack.setItemMeta(meta);
    }

    private static void applyBannerPatternsMeta(ItemStack itemstack, List<Map<String, Object>> map) {
        for (Map<String, Object> patternData : map) {
            BannerMeta meta = (BannerMeta) itemstack.getItemMeta();
            meta.addPattern(new Pattern(patternData));
            itemstack.setItemMeta(meta);
        }
    }

    private static void applyCrossbowProjectilesMeta(ItemStack itemstack, List<Map<String, Object>> map) {
        CrossbowMeta meta = (CrossbowMeta) itemstack.getItemMeta();
        for (Map<String, Object> itemData : map) {
            ItemStack crossbowItem = ItemUtils.unserializeItemStack(itemData);
            if (crossbowItem != null) {
                meta.addChargedProjectile(crossbowItem);
            }
        }
        itemstack.setItemMeta(meta);
    }

    private static void applyMapColorMeta(ItemStack itemstack, List<Map<String, Object>> map) {
        for (Map<String, Object> colorData : map) {
            MapMeta meta = (MapMeta) itemstack.getItemMeta();
            meta.setColor(org.bukkit.Color.deserialize(colorData));
            itemstack.setItemMeta(meta);
        }
    }

    private static void applyFireworkMetaStep(ItemStack itemstack, Material rowType, List<Map<String, Object>> map, StructuredMetaCursor cursor) {
        if (cursor.itemCount == 1) {
            cursor.effectBuilder = FireworkEffect.builder();
            for (Map<String, Object> fireworkData : map) {
                FireworkEffect.Type type = (FireworkEffect.Type) fireworkData.getOrDefault("type", FireworkEffect.Type.BALL);
                cursor.effectBuilder.with(type);
                cursor.effectBuilder.flicker((Boolean) fireworkData.get("flicker"));
                cursor.effectBuilder.trail((Boolean) fireworkData.get("trail"));
            }
        }
        else if (cursor.itemCount == 2) {
            for (Map<String, Object> colorData : map) {
                cursor.effectBuilder.withColor(org.bukkit.Color.deserialize(colorData));
            }
        }
        else if (cursor.itemCount == 3) {
            for (Map<String, Object> colorData : map) {
                cursor.effectBuilder.withFade(org.bukkit.Color.deserialize(colorData));
            }
            buildFireworkEffect(cursor.effectBuilder, rowType, itemstack);
            cursor.itemCount = 0;
        }
    }

    private static void applySuspiciousStewMeta(ItemStack itemstack, List<Map<String, Object>> map) {
        for (Map<String, Object> suspiciousStewData : map) {
            SuspiciousStewMeta meta = (SuspiciousStewMeta) itemstack.getItemMeta();
            meta.addCustomEffect(new PotionEffect(suspiciousStewData), true);
            itemstack.setItemMeta(meta);
        }
    }

    private static ContainerItem decodeItemStack(ItemStack itemstack, Object list) {
        return decodeItemStack(itemstack, list, null, itemstack == null ? 0 : itemstack.getAmount());
    }

    private static ItemStack deserializeRawItemBytes(byte[] rawBytes, int amount) {
        try {
            ItemStack restored = ItemStack.deserializeBytes(rawBytes);
            if (restored != null && amount > 0) {
                restored.setAmount(amount);
            }
            return restored;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    public static Object[] populateItemStack(ItemStack itemstack, Object list) {
        return decodeItemStack(itemstack, list).toLegacyArray();
    }

    public static Object[] populateItemStack(ItemStack itemstack, byte[] metadata) {
        return decodeContainerItem(itemstack, metadata).toLegacyArray();
    }

    public static ContainerItem decodeContainerItem(ItemStack itemstack, byte[] metadata) {
        return decodeItemStack(itemstack, deserializeMetadata(metadata));
    }

    public static ContainerItem decodeContainerItem(int typeId, int amount, byte[] metadata) {
        if (amount <= 0) {
            return null;
        }
        Material material = MaterialUtils.getType(typeId);
        ItemStack base = (material != null && !BlockUtils.isAir(material) && material.isItem())
                ? new ItemStack(material, amount)
                : null;
        String storedName = material == null ? MaterialUtils.getBlockName(typeId) : null;
        Object decodedMeta = (metadata == null || metadata.length == 0) ? null : deserializeMetadata(metadata);
        ContainerItem result = decodeItemStack(base, decodedMeta, storedName, amount);
        return result.stack() == null ? null : result;
    }

    /**
     * Deserializes metadata from a byte array into a list of objects.
     *
     * @param metadata
     *            The byte array containing serialized metadata
     * @return The deserialized list of objects or null if deserialization fails
     */
    public static List<Object> deserializeMetadata(byte[] metadata) {
        return BlockStatement.deserializeMetadata(metadata);
    }


    static void queueStoredEntitySpawn(String user, BlockState block, int storedTypeId, int data) {
        Queue.queueEntitySpawn(user, block, storedTypeId, data);
    }

}
