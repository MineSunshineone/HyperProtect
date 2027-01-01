package net.coreprotect.utility;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import net.coreprotect.utility.serialize.BlockMetaCodec;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.utility.serialize.ItemMetaHandler;

public class ItemUtils {
    private static final int MAX_GIVABLE_ITEMS = 4096;
    private static final Map<Integer, ItemStack> GIVABLE_ITEMS = new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<ItemStack, Integer> GIVABLE_ITEM_IDS = new HashMap<>();
    private static long nextGivableItemId = 1L;

    private static final Object UNSERIALIZABLE_VALUE = new Object();
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    private static final int MAX_SANITIZE_ATTEMPTS = 2;
    private static final Pattern TYPE_TOKEN_PATTERN = Pattern.compile("([A-Za-z_$][A-Za-z0-9_$\\.]*)\\{");
    private static final Pattern REGISTRY_LOCATION_PATTERN = Pattern.compile("location=([^,\\]\\s]+)");

    private static final class FailureContext {

        private final Set<String> typeTokens;
        private final String registryLocation;

        private FailureContext(Set<String> typeTokens, String registryLocation) {
            this.typeTokens = typeTokens;
            this.registryLocation = registryLocation;
        }
    }

    private static final class SanitizationResult {

        private final Object value;
        private final boolean modified;

        private SanitizationResult(Object value, boolean modified) {
            this.value = value;
            this.modified = modified;
        }
    }

    private ItemUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static synchronized ItemStack getGivableItem(int id) {
        ItemStack item = GIVABLE_ITEMS.get(id);
        return item == null ? null : item.clone();
    }

    public static synchronized Integer makeGivableItem(ItemStack item) {
        if (item == null) {
            return null;
        }

        ItemStack snapshot = item.clone();
        Integer id = GIVABLE_ITEM_IDS.get(snapshot);
        if (id != null) {
            GIVABLE_ITEMS.get(id);
            return id;
        }
        if (nextGivableItemId > Integer.MAX_VALUE) {
            return null;
        }

        id = (int) nextGivableItemId++;
        GIVABLE_ITEMS.put(id, snapshot);
        GIVABLE_ITEM_IDS.put(snapshot, id);
        if (GIVABLE_ITEMS.size() > MAX_GIVABLE_ITEMS) {
            Iterator<Map.Entry<Integer, ItemStack>> iterator = GIVABLE_ITEMS.entrySet().iterator();
            GIVABLE_ITEM_IDS.remove(iterator.next().getValue());
            iterator.remove();
        }
        return id;
    }

    public static void mergeItems(Material material, ItemStack[] items) {
        if (material != null && (material.equals(Material.ARMOR_STAND) || BukkitAdapter.ADAPTER.isItemFrame(material))) {
            return;
        }
        try {
            int c1 = 0;
            for (ItemStack o1 : items) {
                if (o1 != null && o1.getAmount() > 0) {
                    int c2 = 0;
                    for (ItemStack o2 : items) {
                        if (o2 != null && c2 > c1 && o1.isSimilar(o2) && !BlockUtils.isAir(o1.getType())) { // Ignores amount
                            int namount = o1.getAmount() + o2.getAmount();
                            o1.setAmount(namount);
                            o2.setAmount(0);
                        }
                        c2++;
                    }
                }
                c1++;
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    public static ItemStack[] getContainerState(ItemStack[] array) {
        ItemStack[] result = array == null ? null : array.clone();
        if (result == null) {
            return result;
        }

        int count = 0;
        for (ItemStack itemStack : array) {
            ItemStack clonedItem = null;
            if (itemStack != null) {
                clonedItem = itemStack.clone();
                if (clonedItem == null) {
                    clonedItem = itemStack;
                }
            }
            result[count] = clonedItem;
            count++;
        }

        return result;
    }

    public static ItemStack[] getSharedContainerState(ItemStack[] array, ItemStack[] previousState) {
        if (array == null) {
            return null;
        }
        if (previousState == null || previousState.length != array.length) {
            return getContainerState(array);
        }

        ItemStack[] result = previousState;
        for (int i = 0; i < array.length; i++) {
            ItemStack item = array[i];
            if (!java.util.Objects.equals(item, previousState[i])) {
                if (result == previousState) result = previousState.clone();
                result[i] = item == null ? null : item.clone();
            }
        }
        return result;
    }

    /* return true if ItemStack[] contents are identical */
    public static boolean compareContainers(ItemStack[] oldContainer, ItemStack[] newContainer) {
        if (oldContainer.length != newContainer.length) {
            return false;
        }

        for (int i = 0; i < oldContainer.length; i++) {
            ItemStack oldItem = oldContainer[i];
            ItemStack newItem = newContainer[i];

            if (oldItem == null && newItem == null) {
                continue;
            }

            if (oldItem == null || !oldItem.equals(newItem)) {
                return false;
            }
        }

        return true;
    }

    /* return true if item can be added to container */
    public static boolean canAddContainer(ItemStack[] container, ItemStack item, int forceMaxStack) {
        for (ItemStack containerItem : container) {
            if (isEmptyContainerSlot(containerItem) || containerItem.isSimilar(item) && containerItem.getAmount() < getContainerStackLimit(containerItem, forceMaxStack)) {
                return true;
            }
        }

        return false;
    }

    public static long insertIntoContainerSnapshot(ItemStack[] contents, ItemStack item, long remaining, int inventoryMaxStackSize) {
        for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
            ItemStack existing = contents[slot];
            if (isEmptyContainerSlot(existing) || !existing.isSimilar(item)) {
                continue;
            }

            int amount = existing.getAmount();
            int capacity = getContainerStackLimit(existing, inventoryMaxStackSize) - amount;
            if (capacity > 0) {
                int added = (int) Math.min(remaining, capacity);
                ItemStack updated = existing.clone();
                updated.setAmount(amount + added);
                contents[slot] = updated;
                remaining -= added;
            }
        }
        if (remaining <= 0) {
            return remaining;
        }

        int stackLimit = getContainerStackLimit(item, inventoryMaxStackSize);
        for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
            if (isEmptyContainerSlot(contents[slot])) {
                int added = (int) Math.min(remaining, stackLimit);
                ItemStack inserted = item.clone();
                inserted.setAmount(added);
                contents[slot] = inserted;
                remaining -= added;
            }
        }
        return remaining;
    }

    public static int getContainerStackLimit(ItemStack item, int inventoryMaxStackSize) {
        int stackLimit = item.getMaxStackSize();
        if (inventoryMaxStackSize > 0 && (inventoryMaxStackSize < stackLimit || stackLimit <= 0)) {
            return inventoryMaxStackSize;
        }
        return Math.max(1, stackLimit);
    }

    public static boolean isEmptyContainerSlot(ItemStack item) {
        return item == null || BlockUtils.isAir(item.getType()) || item.getAmount() <= 0;
    }

    public static int getPlayerArmorSlot(Material type) {
        String itemName = type.name();
        if (itemName.endsWith("_HELMET") || itemName.endsWith("_HEAD") || itemName.endsWith("_SKULL") || itemName.endsWith("_PUMPKIN")) {
            return 3;
        }
        if (type == Material.ELYTRA || itemName.endsWith("_CHESTPLATE")) {
            return 2;
        }
        if (itemName.endsWith("_LEGGINGS")) {
            return 1;
        }
        if (itemName.endsWith("_BOOTS")) {
            return 0;
        }
        return -1;
    }

    public static int setPlayerArmor(PlayerInventory inventory, ItemStack itemStack) {
        int slot = getPlayerArmorSlot(itemStack.getType());
        if (slot == 3 && isEmptyContainerSlot(inventory.getHelmet())) {
            inventory.setHelmet(itemStack);
            return 3;
        }
        else if (slot == 2 && isEmptyContainerSlot(inventory.getChestplate())) {
            inventory.setChestplate(itemStack);
            return 2;
        }
        else if (slot == 1 && isEmptyContainerSlot(inventory.getLeggings())) {
            inventory.setLeggings(itemStack);
            return 1;
        }
        else if (slot == 0 && isEmptyContainerSlot(inventory.getBoots())) {
            inventory.setBoots(itemStack);
            return 0;
        }

        return -1;
    }

    public static ItemStack[] getArmorStandContents(EntityEquipment equipment) {
        ItemStack[] contents = new ItemStack[6];
        if (equipment != null) {
            // 0: BOOTS, 1: LEGGINGS, 2: CHESTPLATE, 3: HELMET
            ItemStack[] armorContent = equipment.getArmorContents();
            System.arraycopy(armorContent, 0, contents, 0, 4);
            contents[4] = equipment.getItemInMainHand();
            contents[5] = equipment.getItemInOffHand();
        }
        else {
            Arrays.fill(contents, new ItemStack(Material.AIR));
        }

        return contents;
    }

    public static boolean isItemFrame(Material type) {
        if (type == null) {
            return false;
        }
        return BukkitAdapter.ADAPTER != null
                ? BukkitAdapter.ADAPTER.isItemFrame(type)
                : (type == Material.ITEM_FRAME || "GLOW_ITEM_FRAME".equals(type.name()));
    }

    public static ItemStack[] getContainerContents(Material type, Object container, Location location) {
        if (type == null || location == null) {
            return null;
        }

        boolean itemFrame = isItemFrame(type);
        if (!itemFrame && !BlockGroup.CONTAINERS.contains(type)) {
            return null;
        }

        boolean armorStand = type == Material.ARMOR_STAND;
        if (!isContainerLoggingEnabled(location, armorStand || itemFrame)) {
            return null;
        }
        try {
            ItemStack[] contents = extractRawContainerContents(type, container, location, armorStand, itemFrame);
            if (contents != null && (armorStand || itemFrame) && !hasNonEmptySlot(contents)) {
                return null;
            }
            return getContainerState(contents);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return null;
        }
    }

    private static boolean isContainerLoggingEnabled(Location location, boolean itemTransaction) {
        Config config = Config.getConfig(location.getWorld());
        if (config == null) {
            return false;
        }
        return itemTransaction ? config.ITEM_TRANSACTIONS : config.CONTAINER_TRANSACTIONS;
    }

    private static ItemStack[] extractRawContainerContents(Material type, Object container, Location location, boolean armorStand, boolean itemFrame) {
        if (armorStand) {
            if (container instanceof LivingEntity) {
                EntityEquipment equipment = getEntityEquipment((LivingEntity) container);
                if (equipment != null) {
                    return getArmorStandContents(equipment);
                }
            }
            return null;
        }
        if (itemFrame) {
            return container instanceof ItemFrame ? getItemFrameItem((ItemFrame) container) : null;
        }
        Block block = container == null ? location.getBlock() : (Block) container;
        if (type == Material.JUKEBOX) {
            return BlockUtils.getJukeboxItem((org.bukkit.block.Jukebox) block.getState());
        }
        Inventory inventory = BlockUtils.getContainerInventory(block.getState(), true);
        return inventory != null ? inventory.getContents() : null;
    }

    private static boolean hasNonEmptySlot(ItemStack[] contents) {
        for (ItemStack item : contents) {
            if (!isEmptyContainerSlot(item)) {
                return true;
            }
        }
        return false;
    }

    public static EntityEquipment getEntityEquipment(LivingEntity entity) {
        EntityEquipment equipment = null;
        try {
            equipment = entity.getEquipment();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return equipment;
    }

    public static ItemStack[] getItemFrameItem(ItemFrame entity) {
        ItemStack[] contents = null;
        try {
            contents = new ItemStack[] { entity.getItem() };
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return contents;
    }

    public static Material itemFilter(Material material, boolean blockTable) {
        if (material == null || (!blockTable && material.isItem())) {
            return material;
        }

        if (BukkitAdapter.ADAPTER != null) {
            material = BukkitAdapter.ADAPTER.getPlantSeeds(material);
        }
        if (material.name().contains("WALL_")) {
            Material baseMaterial = Material.getMaterial(material.name().replace("WALL_", ""));
            if (baseMaterial != null) {
                material = baseMaterial;
            }
        }

        return material;
    }

    public static Material inventoryItemFilter(Material material, boolean blockTable) {
        material = itemFilter(material, blockTable);
        if (material == null || BlockUtils.isAir(material) || "AIR".equals(material.name()) || "CAVE_AIR".equals(material.name()) || "VOID_AIR".equals(material.name())) {
            return null;
        }

        if (material == Material.LAVA) {
            return Material.LAVA_BUCKET;
        }

        if (material == Material.WATER) {
            return Material.WATER_BUCKET;
        }

        if (material.name().equals("POWDER_SNOW")) {
            return Material.getMaterial("POWDER_SNOW_BUCKET");
        }

        return material.isItem() ? material : null;
    }

    public static void updateInventory(org.bukkit.entity.Player player) {
        player.updateInventory();
    }
    
    public static byte[] convertByteData(Object data) {
        if (data == null) {
            return null;
        }

        try {
            return serializeByteData(data);
        }
        catch (Exception initialException) {
            Object workingData = data;
            Exception failure = initialException;
            Set<String> problematicTypes = new LinkedHashSet<>();
            String registryLocation = null;
            boolean sanitized = false;

            for (int attempt = 0; attempt < MAX_SANITIZE_ATTEMPTS; attempt++) {
                FailureContext failureContext = parseSerializationFailure(failure);
                problematicTypes.addAll(failureContext.typeTokens);
                if (registryLocation == null && failureContext.registryLocation != null) {
                    registryLocation = failureContext.registryLocation;
                }

                if (problematicTypes.isEmpty()) {
                    break;
                }

                Set<Object> active = Collections.newSetFromMap(new IdentityHashMap<>());
                SanitizationResult sanitizationResult = sanitizeByteData(workingData, problematicTypes, active);
                if (!sanitizationResult.modified || sanitizationResult.value == UNSERIALIZABLE_VALUE) {
                    break;
                }

                sanitized = true;
                workingData = sanitizationResult.value;

                try {
                    byte[] result = serializeByteData(workingData);
                    if (ConfigHandler.EDITION_BRANCH.contains("-dev")) {
                        logSanitizedMetadata(problematicTypes, registryLocation);
                    }
                    return result;
                }
                catch (Exception retryException) {
                    failure = retryException;
                }
            }

            if (sanitized && ConfigHandler.EDITION_BRANCH.contains("-dev")) {
                LOGGER.warning("HyperProtect failed to serialize metadata after targeted type sanitization.");
            }
            ErrorReporter.report(failure, ConfigHandler.EDITION_BRANCH.contains("-dev"));
        }

        return null;
    }

    @SuppressWarnings("unchecked")
    private static byte[] serializeByteData(Object data) {
        List<Object> list;
        if (data instanceof List<?>) {
            list = (List<Object>) data;
        }
        else {
            list = Collections.singletonList(data);
        }
        return BlockMetaCodec.encode(list);
    }

    private static FailureContext parseSerializationFailure(Throwable throwable) {
        Set<String> typeTokens = new LinkedHashSet<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        String registryLocation = null;
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            String message = current.getMessage();
            if (message != null) {
                Matcher typeMatcher = TYPE_TOKEN_PATTERN.matcher(message);
                while (typeMatcher.find()) {
                    addTypeToken(typeTokens, typeMatcher.group(1));
                }

                if (registryLocation == null) {
                    Matcher locationMatcher = REGISTRY_LOCATION_PATTERN.matcher(message);
                    if (locationMatcher.find()) {
                        registryLocation = locationMatcher.group(1);
                    }
                }
            }

            for (StackTraceElement frame : current.getStackTrace()) {
                if ("serialize".equals(frame.getMethodName())) {
                    addTypeToken(typeTokens, frame.getClassName());
                }
            }

            current = current.getCause();
        }

        return new FailureContext(typeTokens, registryLocation);
    }

    private static void addTypeToken(Set<String> typeTokens, String token) {
        String normalizedToken = normalizeTypeToken(token);
        if (normalizedToken != null) {
            typeTokens.add(normalizedToken);
        }
    }

    private static String normalizeTypeToken(String token) {
        if (token == null) {
            return null;
        }

        String normalized = lastSegmentAfter(lastSegmentAfter(token.trim(), '.'), '$');
        if (normalized.isEmpty()) {
            return null;
        }

        StringBuilder safeToken = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char currentChar = normalized.charAt(i);
            if (isAsciiIdentifierChar(currentChar)) {
                safeToken.append(currentChar);
            }
        }

        return safeToken.length() == 0 ? null : safeToken.toString().toLowerCase(Locale.ROOT);
    }

    private static String lastSegmentAfter(String value, char separator) {
        int index = value.lastIndexOf(separator);
        return (index >= 0 && index + 1 < value.length()) ? value.substring(index + 1) : value;
    }

    private static boolean isAsciiIdentifierChar(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_';
    }

    private static boolean isProblematicType(Object value, Set<String> problematicTypes) {
        Class<?> valueType = value.getClass();
        if (value instanceof String || value instanceof Boolean || value instanceof Character || value instanceof UUID || valueType.isArray()
                || (value instanceof Number && valueType.getModule() == Number.class.getModule())) {
            return false;
        }

        String typeToken = normalizeTypeToken(valueType.getSimpleName());
        if (typeToken == null) {
            return false;
        }

        for (String problematicType : problematicTypes) {
            if (typeToken.startsWith(problematicType)) {
                return true;
            }
        }

        return false;
    }

    private static SanitizationResult sanitizeByteData(Object data, Set<String> problematicTypes, Set<Object> active) {
        if (data == null) {
            return new SanitizationResult(null, false);
        }

        if (!(data instanceof Map<?, ?>) && !(data instanceof List<?>) && !(data instanceof Set<?>) && !(data instanceof Object[])) {
            return isProblematicType(data, problematicTypes) ? new SanitizationResult(UNSERIALIZABLE_VALUE, true) : new SanitizationResult(data, false);
        }
        if (!active.add(data)) {
            return new SanitizationResult(UNSERIALIZABLE_VALUE, true);
        }

        try {
            return sanitizeByteDataContainer(data, problematicTypes, active);
        }
        finally {
            active.remove(data);
        }
    }

    private static SanitizationResult sanitizeByteDataContainer(Object data, Set<String> problematicTypes, Set<Object> active) {
        if (data instanceof Map<?, ?>) {
            return sanitizeMapData((Map<?, ?>) data, problematicTypes, active);
        }
        if (data instanceof List<?>) {
            return sanitizeListData((List<?>) data, problematicTypes, active);
        }
        if (data instanceof Set<?>) {
            return sanitizeSetData((Set<?>) data, problematicTypes, active);
        }
        return sanitizeArrayData((Object[]) data, problematicTypes, active);
    }

    private static SanitizationResult sanitizeMapData(Map<?, ?> sourceMap, Set<String> problematicTypes, Set<Object> active) {
        Map<Object, Object> sanitizedMap = new LinkedHashMap<>();
        boolean modified = false;
        for (Map.Entry<?, ?> entry : sourceMap.entrySet()) {
            SanitizationResult sanitizedKey = sanitizeByteData(entry.getKey(), problematicTypes, active);
            SanitizationResult sanitizedValue = sanitizeByteData(entry.getValue(), problematicTypes, active);
            if (sanitizedKey.value == UNSERIALIZABLE_VALUE || sanitizedValue.value == UNSERIALIZABLE_VALUE) {
                modified = true;
                continue;
            }
            modified |= sanitizedKey.modified || sanitizedValue.modified;
            sanitizedMap.put(sanitizedKey.value, sanitizedValue.value);
        }
        return new SanitizationResult(modified ? sanitizedMap : sourceMap, modified);
    }

    private static SanitizationResult sanitizeListData(List<?> sourceList, Set<String> problematicTypes, Set<Object> active) {
        List<Object> sanitizedList = new ArrayList<>(sourceList.size());
        boolean modified = false;
        for (Object value : sourceList) {
            SanitizationResult sanitizedValue = sanitizeByteData(value, problematicTypes, active);
            if (sanitizedValue.value == UNSERIALIZABLE_VALUE) {
                sanitizedList.add(null);
                modified = true;
            }
            else {
                sanitizedList.add(sanitizedValue.value);
                modified |= sanitizedValue.modified;
            }
        }
        return new SanitizationResult(modified ? sanitizedList : sourceList, modified);
    }

    private static SanitizationResult sanitizeSetData(Set<?> sourceSet, Set<String> problematicTypes, Set<Object> active) {
        Set<Object> sanitizedSet = new LinkedHashSet<>();
        boolean modified = false;
        for (Object value : sourceSet) {
            SanitizationResult sanitizedValue = sanitizeByteData(value, problematicTypes, active);
            if (sanitizedValue.value != UNSERIALIZABLE_VALUE) {
                sanitizedSet.add(sanitizedValue.value);
            }
            modified |= sanitizedValue.modified;
        }
        return new SanitizationResult(modified ? sanitizedSet : sourceSet, modified);
    }

    private static SanitizationResult sanitizeArrayData(Object[] sourceArray, Set<String> problematicTypes, Set<Object> active) {
        Object[] sanitizedArray = sourceArray.clone();
        Class<?> componentType = sourceArray.getClass().getComponentType();
        boolean modified = false;
        for (int index = 0; index < sourceArray.length; index++) {
            SanitizationResult sanitizedValue = sanitizeByteData(sourceArray[index], problematicTypes, active);
            Object value = sanitizedValue.value == UNSERIALIZABLE_VALUE ? null : sanitizedValue.value;
            if (value != null && !componentType.isInstance(value)) {
                sanitizedArray = Arrays.copyOf(sanitizedArray, sanitizedArray.length, Object[].class);
                componentType = Object.class;
            }
            sanitizedArray[index] = value;
            modified |= sanitizedValue.modified;
        }
        return new SanitizationResult(modified ? sanitizedArray : sourceArray, modified);
    }

    private static void logSanitizedMetadata(Set<String> problematicTypes, String registryLocation) {
        StringBuilder message = new StringBuilder("HyperProtect sanitized unsupported metadata during byte serialization (types: ");
        message.append(String.join(", ", problematicTypes));
        if (registryLocation != null) {
            message.append(", missing key: ").append(registryLocation);
        }
        message.append(").");
        LOGGER.warning(message.toString());
    }

    public static ItemMeta deserializeItemMeta(Class<? extends ItemMeta> itemMetaClass, Map<String, Object> args) {
        try {
            org.bukkit.configuration.serialization.DelegateDeserialization delegate = itemMetaClass.getAnnotation(org.bukkit.configuration.serialization.DelegateDeserialization.class);
            Class<? extends org.bukkit.configuration.serialization.ConfigurationSerializable> targetClass = delegate != null ? delegate.value() : itemMetaClass;
            return (ItemMeta) org.bukkit.configuration.serialization.ConfigurationSerialization.deserializeObject(args, targetClass);
        }
        catch (Exception e) { // only print exception on development branch
            ErrorReporter.report(e, ConfigHandler.EDITION_BRANCH.contains("-dev"));
        }

        return null;
    }

    public static ItemStack getItemStack(byte[] metadata, int type, int amount) {
        if (amount <= 0) {
            return null;
        }
        Material material = MaterialUtils.getType(type);
        if (metadata == null) {
            if (material == null) {
                String storedName = MaterialUtils.getBlockName(type);
                return storedName != null && !storedName.isEmpty()
                        ? CraftEngineBridge.buildCustomItem(storedName, amount)
                        : null;
            }
            return null;
        }
        if (material != null && (BlockUtils.isAir(material) || !material.isItem())) {
            return null;
        }

        net.coreprotect.database.rollback.RollbackUtil.ContainerItem decoded = net.coreprotect.database.rollback.RollbackUtil.decodeContainerItem(type, amount, metadata);
        return decoded == null ? null : decoded.stack();
    }

    public static net.coreprotect.database.rollback.RollbackUtil.ContainerItem decodeContainerItem(byte[] metadata, int type, int amount) {
        if (metadata == null || metadata.length == 0 || amount <= 0) {
            return null;
        }

        Material material = MaterialUtils.getType(type);
        if (material != null && (BlockUtils.isAir(material) || !material.isItem())) {
            return null;
        }

        return net.coreprotect.database.rollback.RollbackUtil.decodeContainerItem(type, amount, metadata);
    }

    public static String getEnchantments(byte[] metadata, int type, int amount) {
        ItemStack item = getItemStack(metadata, type, amount);
        if (item == null || !item.hasItemMeta()) {
            return "";
        }

        ItemMeta itemMeta = item.getItemMeta();
        if (itemMeta == null) {
            return "";
        }

        boolean customName = itemMeta.hasDisplayName();
        String displayName = customName ? itemMeta.getDisplayName() : BukkitAdapter.ADAPTER.getItemName(itemMeta);
        List<String> enchantments = ItemMetaHandler.getEnchantments(itemMeta);
        if (displayName.isEmpty() && enchantments.isEmpty()) {
            return "";
        }

        StringBuilder message = new StringBuilder(enchantments.isEmpty() ? Color.WHITE : Color.AQUA);
        if (displayName.isEmpty()) {
            displayName = resolveFallbackDisplayName(item, type);
        }
        else if (customName) {
            message.append(Color.ITALIC);
        }
        message.append(displayName).append(Color.GREY);

        for (String enchantment : enchantments) {
            message.append('\n').append(enchantment);
        }
        return message.toString();
    }

    private static String resolveFallbackDisplayName(ItemStack item, int type) {
        String customId = CraftEngineBridge.getCustomItemId(item);
        if (customId == null && MaterialUtils.getType(type) == null) {
            customId = MaterialUtils.getBlockName(type);
        }
        String lookupKey = (customId != null && !customId.isEmpty()) ? customId : item.getType().name();
        String zhName = LocalizedNames.isChineseMode() ? LocalizedNames.getMaterialChineseName(lookupKey) : null;
        return zhName != null ? zhName : StringUtils.capitalize(item.getType().name().replace("_", " "), true);
    }

    public static Map<Integer, Object> serializeItemStackLegacy(ItemStack itemStack, String faceData, int slot) {
        Map<Integer, Object> result = new HashMap<>();
        Map<String, Object> itemMap = serializeItemStack(itemStack, faceData, slot);
        if (itemMap.size() > 1) {
            result.put(0, itemMap.get("0"));
            result.put(1, itemMap.get("1"));
        }

        return result;
    }

    public static ItemStack unserializeItemStackLegacy(Object value) {
        ItemStack result = null;
        if (value instanceof Map) {
            Map<String, Object> newMap = new HashMap<>();
            @SuppressWarnings("unchecked")
            Map<Integer, Object> itemMap = (Map<Integer, Object>) value;
            newMap.put("0", itemMap.get(0));
            newMap.put("1", itemMap.get(1));
            result = unserializeItemStack(newMap);
        }

        return result;
    }

    public static Map<String, Object> serializeItemStack(ItemStack itemStack, String faceData, int slot) {
        Map<String, Object> itemMap = new HashMap<>();
        if (itemStack != null && !itemStack.getType().equals(Material.AIR)) {
            ItemStack item = itemStack.clone();
            List<List<Map<String, Object>>> metadata = ItemMetaHandler.serialize(item, null, faceData, slot);
            item.setItemMeta(null);
            itemMap.put("0", item.serialize());
            itemMap.put("1", metadata);
        }

        return itemMap;
    }

    public static ItemStack unserializeItemStack(Object value) {
        if (!(value instanceof Map)) {
            return null;
        }

        Map<?, ?> itemMap = (Map<?, ?>) value;
        Object stackData = itemMap.get("0");
        if (!(stackData instanceof Map) || ((Map<?, ?>) stackData).isEmpty()) {
            return null;
        }

        @SuppressWarnings("unchecked")
        ItemStack item = ItemStack.deserialize((Map<String, Object>) stackData);
        Object metadata = itemMap.get("1");
        return metadata instanceof List ? (ItemStack) net.coreprotect.database.rollback.Rollback.populateItemStack(item, metadata)[2] : item;
    }
}
