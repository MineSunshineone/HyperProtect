package net.coreprotect.utility;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.block.Banner;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.CommandBlock;
import org.bukkit.block.Jukebox;
import org.bukkit.block.ShulkerBox;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineFurnitureData;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineMetaBlockState;
import net.coreprotect.model.PendingBlockChange;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.worldedit.WorldEditBlockState;

public class BlockUtils {

    private static final int BLOCK_DATA_CACHE_LIMIT = 16_384;
    private static volatile BlockDataCache blockDataCache;

    private BlockUtils() {
        throw new IllegalStateException("Utility class");
    }

    private record EncodedBlockData(byte[] data, boolean resolved) {
    }

    public static byte[] stringToByteData(String string, int type) {
        if (string == null) {
            return null;
        }
        if (CraftEngineFurnitureData.isFurnitureMarker(string)) {
            return string.getBytes(StandardCharsets.UTF_8);
        }

        Map<BlockDataCacheKey, CachedBlockData> cache = blockDataCache();
        BlockDataCacheKey cacheKey = cache != null ? new BlockDataCacheKey(type, string) : null;
        if (cache != null) {
            CachedBlockData cached = cache.get(cacheKey);
            if (cached != null) {
                return cached.data;
            }
        }

        Material material = MaterialUtils.getType(type);
        String blockKey = resolveBlockKey(type, material);
        if (blockKey == null) {
            return null;
        }

        EncodedBlockData encoded = encodeBlockDataString(string, type, material, blockKey);
        if (cache != null && encoded.resolved() && !ConfigHandler.hasStagedBlockDataOrMaterialInActiveTransaction()) {
            cache.put(cacheKey, new CachedBlockData(encoded.data()));
        }
        return encoded.data();
    }

    private static String resolveBlockKey(int type, Material material) {
        String blockKey = MaterialUtils.getBlockName(type);
        if ((blockKey == null || blockKey.isEmpty()) && material != null) {
            blockKey = material.getKey().toString();
        }
        return (blockKey == null || blockKey.isEmpty()) ? null : blockKey;
    }

    private static EncodedBlockData encodeBlockDataString(String string, int type, Material material, String blockKey) {
        BlockData defaultBlockData = createBlockData(type);
        if (hasEncodableProperties(string, material, blockKey, defaultBlockData)) {
            String substring = string.substring(blockKey.length() + 1, string.length() - 1);
            return encodeBlockProperties(substring);
        }
        if (isDecorationDataTarget(string, material)) {
            return encodeSingleBlockData(string);
        }
        return new EncodedBlockData(null, true);
    }

    private static boolean hasEncodableProperties(String string, Material material, String blockKey, BlockData defaultBlockData) {
        if (!string.startsWith(blockKey + "[") || !string.endsWith("]")) {
            return false;
        }
        boolean customBlock = material == null && !blockKey.startsWith("minecraft:");
        return customBlock || (defaultBlockData != null && !defaultBlockData.getAsString().equals(string));
    }

    private static EncodedBlockData encodeBlockProperties(String substring) {
        if (substring.isEmpty()) {
            return new EncodedBlockData(null, true);
        }
        boolean resolved = true;
        List<String> blockDataArray = new ArrayList<>();
        for (String data : substring.split(",")) {
            int id = MaterialUtils.getBlockdataId(data, true);
            if (id > -1) {
                blockDataArray.add(Integer.toString(id));
            }
            else {
                resolved = false;
            }
        }
        byte[] bytes = blockDataArray.isEmpty() ? null : String.join(",", blockDataArray).getBytes(StandardCharsets.UTF_8);
        return new EncodedBlockData(bytes, resolved);
    }

    private static boolean isDecorationDataTarget(String string, Material material) {
        return material != null && !string.contains(":") && isDecorationMaterial(material);
    }

    private static boolean isDecorationMaterial(Material material) {
        return material != null && (material == Material.PAINTING || BukkitAdapter.ADAPTER.isItemFrame(material));
    }

    private static EncodedBlockData encodeSingleBlockData(String string) {
        int id = MaterialUtils.getBlockdataId(string, true);
        if (id > -1) {
            return new EncodedBlockData(Integer.toString(id).getBytes(StandardCharsets.UTF_8), true);
        }
        return new EncodedBlockData(null, false);
    }

    // Loading the material or blockdata maps assigns new map instances, which starts a new cache
    private static Map<BlockDataCacheKey, CachedBlockData> blockDataCache() {
        BlockDataCache cache = blockDataCache;
        Map<Integer, String> materials = ConfigHandler.materialsReversed;
        Map<String, Integer> blockdata = ConfigHandler.blockdata;
        if (cache == null || cache.materials != materials || cache.blockdata != blockdata) {
            cache = new BlockDataCache(materials, blockdata);
            blockDataCache = cache;
        }
        return cache.entries;
    }

    public static void invalidateBlockDataCache() {
        blockDataCache = null;
    }

    private static final class BlockDataCache {

        private final Map<Integer, String> materials;
        private final Map<String, Integer> blockdata;
        private final Map<BlockDataCacheKey, CachedBlockData> entries = Collections.synchronizedMap(new LinkedHashMap<BlockDataCacheKey, CachedBlockData>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<BlockDataCacheKey, CachedBlockData> eldest) {
                return size() > BLOCK_DATA_CACHE_LIMIT;
            }
        });

        private BlockDataCache(Map<Integer, String> materials, Map<String, Integer> blockdata) {
            this.materials = materials;
            this.blockdata = blockdata;
        }
    }

    private static final class BlockDataCacheKey {

        private final int type;
        private final String data;

        private BlockDataCacheKey(int type, String data) {
            this.type = type;
            this.data = data;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof BlockDataCacheKey)) {
                return false;
            }
            BlockDataCacheKey that = (BlockDataCacheKey) other;
            return this.type == that.type && this.data.equals(that.data);
        }

        @Override
        public int hashCode() {
            return 31 * this.type + this.data.hashCode();
        }
    }

    private static final class CachedBlockData {

        private final byte[] data;

        private CachedBlockData(byte[] data) {
            this.data = data;
        }
    }

    public static String byteDataToString(byte[] data, int type) {
        if (data == null) {
            return "";
        }
        Material material = MaterialUtils.getType(type);
        String blockKey = resolveBlockKey(type, material);
        if (blockKey == null) {
            return "";
        }

        String raw = new String(data, StandardCharsets.UTF_8);
        if (raw.isEmpty() || CraftEngineFurnitureData.isFurnitureMarker(raw)) {
            return raw;
        }

        String normalized = isAsciiDigits(raw) ? raw + "," : raw;
        if (!normalized.contains(",")) {
            return "";
        }

        List<String> resolvedEntries = decodeBlockDataEntries(normalized);
        if (resolvedEntries.isEmpty()) {
            return "";
        }
        if (isDecorationMaterial(material)) {
            return String.join(",", resolvedEntries);
        }
        return blockKey + "[" + String.join(",", resolvedEntries) + "]";
    }

    private static List<String> decodeBlockDataEntries(String commaSeparatedIds) {
        List<String> blockDataArray = new ArrayList<>();
        for (String token : commaSeparatedIds.split(",")) {
            if (!isAsciiDigits(token)) {
                continue;
            }
            try {
                String entry = MaterialUtils.getBlockDataString(Integer.parseInt(token));
                if (!entry.isEmpty()) {
                    blockDataArray.add(entry);
                }
            }
            catch (NumberFormatException ignored) {
                // Token exceeded integer bounds; skip invalid entry
            }
        }
        return blockDataArray;
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    public static BlockData parseBlockDataFromString(String blockDataString) {
        if (blockDataString == null || blockDataString.isEmpty()) {
            return null;
        }

        BlockData blockData = BlockTypeUtils.createBlockDataFromString(blockDataString);
        if (blockData != null) {
            return blockData;
        }

        Server server = Bukkit.getServer();
        if (server != null) {
            try {
                return server.createBlockData(blockDataString);
            }
            catch (IllegalArgumentException ignored) {
                // Fall back to property-by-property parsing
            }
        }

        return parsePartialBlockData(server, blockDataString);
    }

    private static BlockData parsePartialBlockData(Server server, String blockDataString) {
        String states = BlockTypeUtils.getBlockDataStates(blockDataString);
        if (states == null || states.length() <= 2) {
            return null;
        }

        String key = BlockTypeUtils.getBlockDataKey(blockDataString);
        if (key.isEmpty()) {
            return null;
        }

        BlockData baseData = resolveBaseBlockData(server, key);
        if (baseData == null) {
            return null;
        }

        return mergeBlockProperties(server, key, baseData, states.substring(1, states.length() - 1));
    }

    private static BlockData resolveBaseBlockData(Server server, String key) {
        BlockData baseData = BlockTypeUtils.createBlockData(key);
        if (baseData != null || server == null) {
            return baseData;
        }
        try {
            return server.createBlockData(key);
        }
        catch (IllegalArgumentException ignored) {
            // Unknown block type on current server
            return null;
        }
    }

    private static BlockData mergeBlockProperties(Server server, String key, BlockData baseData, String properties) {
        BlockData merged = baseData;
        for (String property : properties.split(",")) {
            String trimmedProperty = property.trim();
            if (trimmedProperty.isEmpty()) {
                continue;
            }
            BlockData propertyData = createPropertyBlockData(server, key + "[" + trimmedProperty + "]");
            if (propertyData != null) {
                try {
                    merged = merged.merge(propertyData);
                }
                catch (IllegalArgumentException ignored) {
                    // Incompatible property; keep valid subset
                }
            }
        }
        return merged;
    }

    private static BlockData createPropertyBlockData(Server server, String propertyBlockData) {
        if (BukkitAdapter.ADAPTER != null) {
            BlockData adapterData = BukkitAdapter.ADAPTER.createBlockDataFromString(propertyBlockData);
            if (adapterData != null) {
                return adapterData;
            }
        }
        if (server != null) {
            try {
                return server.createBlockData(propertyBlockData);
            }
            catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    public static Waterlogged checkWaterlogged(BlockData blockData, BlockState blockReplacedState) {
        if (blockReplacedState.getType().equals(Material.WATER) && blockData instanceof Waterlogged) {
            if (blockReplacedState.getBlockData().equals(Material.WATER.createBlockData())) {
                Waterlogged waterlogged = (Waterlogged) blockData;
                waterlogged.setWaterlogged(true);
                return waterlogged;
            }
        }
        return null;
    }

    public static boolean isAir(Material type) {
        return (type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR);
    }

    public static boolean isSkull(Material type) {
        if (type == null) {
            return false;
        }
        switch (type.name()) {
            case "SKELETON_SKULL":
            case "SKELETON_WALL_SKULL":
            case "WITHER_SKELETON_SKULL":
            case "WITHER_SKELETON_WALL_SKULL":
            case "ZOMBIE_HEAD":
            case "ZOMBIE_WALL_HEAD":
            case "PLAYER_HEAD":
            case "PLAYER_WALL_HEAD":
            case "CREEPER_HEAD":
            case "CREEPER_WALL_HEAD":
            case "DRAGON_HEAD":
            case "DRAGON_WALL_HEAD":
            case "PIGLIN_HEAD":
            case "PIGLIN_WALL_HEAD":
                return true;
            default:
                return false;
        }
    }

    public static boolean isBlock(Material type) {
        return type != null && type.isBlock();
    }

    public static boolean solidBlock(Material type) {
        return type.isSolid();
    }

    public static boolean passableBlock(Block block) {
        return block.isPassable();
    }

    public static boolean iceBreakCheck(BlockState block, String user, Material type) {
        if (type.equals(Material.ICE)) { // Ice block
            CacheHandler.recordBlockSource(block.getWorld(), block.getX(), block.getY(), block.getZ(), user, Material.WATER);
            return true;
        }
        return false;
    }

    public static BlockData createBlockData(Material material) {
        try {
            BlockData result = material.createBlockData();
            if (result instanceof Waterlogged) {
                ((Waterlogged) result).setWaterlogged(false);
            }
            return result;
        }
        catch (Exception e) {
            return null;
        }
    }

    public static BlockData createBlockData(int type) {
        Material material = MaterialUtils.getType(type);
        if (material != null && material.isBlock()) {
            return createBlockData(material);
        }

        return BlockTypeUtils.createBlockData(MaterialUtils.getBlockName(type));
    }

    public static void prepareTypeAndData(Map<Block, PendingBlockChange> map, Block block, Material type, BlockData blockData, boolean update) {
        if (blockData == null) {
            blockData = createBlockData(type);
        }
        if (blockData == null) {
            return;
        }

        if (!update) {
            setTypeAndData(block, type, blockData, update);
            map.remove(block);
        }
        else {
            map.put(block, new PendingBlockChange(blockData, true));
        }
    }

    public static void queueTypeAndData(Map<Block, PendingBlockChange> map, Block block, Material type, BlockData blockData, boolean applyPhysics) {
        if (blockData == null) {
            blockData = createBlockData(type);
        }
        if (blockData != null) {
            map.put(block, new PendingBlockChange(blockData, applyPhysics));
        }
    }

    public static void setTypeAndData(Block block, Material type, BlockData blockData, boolean update) {
        if (blockData == null && type != null) {
            blockData = createBlockData(type);
        }

        if (blockData != null) {
            try {
                block.setBlockData(blockData, update);
            }
            catch (RuntimeException e) {
                if (!update) {
                    throw e;
                }

                try {
                    block.setBlockData(blockData, false);
                }
                catch (RuntimeException retryException) {
                    e.addSuppressed(retryException);
                    throw e;
                }
            }
        }
    }

    public static void updateBlock(final BlockState block) {
        updateBlock(block, null);
    }

    public static void updateBlock(final BlockState block, final Runnable beforeUpdate) {
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            try {
                if (beforeUpdate != null) {
                    beforeUpdate.run();
                }
                if (block.getBlockData() instanceof Waterlogged) {
                    Block currentBlock = block.getBlock();
                    if (currentBlock.getType().equals(block.getType())) {
                        block.setBlockData(currentBlock.getBlockData());
                    }
                }
                block.update();
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }, block.getLocation());
    }

    public static Inventory getContainerInventory(BlockState blockState, boolean singleBlock) {
        Inventory inventory = null;
        try {
            if (blockState instanceof BlockInventoryHolder) {
                if (singleBlock && blockState instanceof org.bukkit.block.Chest) {
                    inventory = ((org.bukkit.block.Chest) blockState).getBlockInventory();
                }
                if (inventory == null) {
                    inventory = ((BlockInventoryHolder) blockState).getInventory();
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return inventory;
    }

    public static List<Object> processMeta(BlockState block) {
        if (block instanceof WorldEditBlockState) {
            return ((WorldEditBlockState) block).getCapturedMetadata();
        }
        if (block instanceof CraftEngineMetaBlockState) {
            return ((CraftEngineMetaBlockState) block).getCapturedMetadata();
        }

        List<Object> meta = new ArrayList<>();
        try {
            if (block instanceof CommandBlock) {
                CommandBlock commandBlock = (CommandBlock) block;
                String command = commandBlock.getCommand();
                if (command != null) {
                    meta.add(command);
                }
            }
            else if (block instanceof Banner) {
                Banner banner = (Banner) block;
                meta.add(banner.getBaseColor());
                List<Pattern> patterns = banner.getPatterns();
                for (Pattern pattern : patterns) {
                    meta.add(pattern.serialize());
                }
            }
            else if (block instanceof ShulkerBox) {
                ShulkerBox shulkerBox = (ShulkerBox) block;
                ItemStack[] inventory = shulkerBox.getSnapshotInventory().getStorageContents();
                int slot = 0;
                for (ItemStack itemStack : inventory) {
                    Map<Integer, Object> itemMap = ItemUtils.serializeItemStackLegacy(itemStack, null, slot);
                    if (itemMap.size() > 0) {
                        meta.add(itemMap);
                    }
                    slot++;
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        if (meta.isEmpty()) {
            meta = null;
        }
        return meta;
    }

    public static ItemStack[] getJukeboxItem(Jukebox blockState) {
        ItemStack[] contents = null;
        try {
            contents = new ItemStack[] { blockState.getRecord() };
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return contents;
    }

    public static int getSignData(boolean frontGlowing, boolean backGlowing) {
        if (frontGlowing && backGlowing) {
            return 3;
        }
        else if (backGlowing) {
            return 2;
        }
        else if (frontGlowing) {
            return 1;
        }

        return 0;
    }

    public static boolean isSideGlowing(boolean isFront, int data) {
        return ((isFront && (data == 1 || data == 3)) || (!isFront && (data == 2 || data == 3)));
    }
}
