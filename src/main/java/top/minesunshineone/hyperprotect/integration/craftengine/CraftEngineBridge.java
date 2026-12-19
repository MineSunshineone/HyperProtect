package top.minesunshineone.hyperprotect.integration.craftengine;

import java.lang.reflect.Constructor;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import net.coreprotect.CoreProtect;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.MaterialUtils;

/**
 * Static zero-reflection facade for CraftEngine soft-dependency integration.
 *
 * <p>Contains ZERO {@code net.momirealms.*} imports. Defaults to {@link NoopCraftEngineProvider}
 * so HyperProtect boots and executes cleanly without CraftEngine on the classpath.
 */
public final class CraftEngineBridge {

    private static final String PLUGIN_NAME = "CraftEngine";
    private static final String HOOK_CLASS = "top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineHook";
    private static final String LISTENER_CLASS = "top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineListener";
    private static final long INSPECT_ABSORB_WINDOW_MS = 100L;
    private static final long REPLACED_STATE_TTL_MS = 5000L;
    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    private static volatile CraftEngineProvider provider = NoopCraftEngineProvider.INSTANCE;
    private static volatile Listener activeListener;
    private static volatile Listener lifecycleListener;

    private static final Map<UUID, Long> RECENT_INSPECTS = new ConcurrentHashMap<>();
    private static final Map<String, ReplacedStateEntry> RECENT_REPLACED_STATES = new ConcurrentHashMap<>();

    private CraftEngineBridge() {
        throw new IllegalStateException("Utility class");
    }

    public static synchronized void init(CoreProtect plugin) {
        if (plugin == null || plugin.getServer() == null) {
            return;
        }
        if (lifecycleListener == null) {
            Listener listener = new LifecycleListener(plugin);
            plugin.getServer().getPluginManager().registerEvents(listener, plugin);
            lifecycleListener = listener;
        }
        Plugin cePlugin = plugin.getServer().getPluginManager().getPlugin(PLUGIN_NAME);
        if (cePlugin != null && cePlugin.isEnabled()) {
            attach(plugin);
        }
    }

    public static synchronized void shutdown() {
        detach();
        Listener lifecycle = lifecycleListener;
        if (lifecycle != null) {
            HandlerList.unregisterAll(lifecycle);
            lifecycleListener = null;
        }
        RECENT_INSPECTS.clear();
        RECENT_REPLACED_STATES.clear();
    }

    private static synchronized void attach(CoreProtect plugin) {
        if (provider != NoopCraftEngineProvider.INSTANCE && activeListener != null) {
            return;
        }
        try {
            Class<?> hookClass = Class.forName(HOOK_CLASS);
            CraftEngineProvider hook = (CraftEngineProvider) hookClass.getDeclaredConstructor().newInstance();

            Class<?> listenerClass = Class.forName(LISTENER_CLASS);
            Constructor<?> listenerCtor = listenerClass.getDeclaredConstructor(hookClass);
            Listener listener = (Listener) listenerCtor.newInstance(hook);

            plugin.getServer().getPluginManager().registerEvents(listener, plugin);
            provider = hook;
            activeListener = listener;
            hook.refreshLocaleSnapshot();
            Chat.console(Phrase.build(Phrase.INTEGRATION_SUCCESS, PLUGIN_NAME, Selector.FIRST));
        }
        catch (Throwable t) {
            provider = NoopCraftEngineProvider.INSTANCE;
            activeListener = null;
            Chat.console(Phrase.build(Phrase.INTEGRATION_ERROR, PLUGIN_NAME, Selector.FIRST));
            LOGGER.warning(PLUGIN_NAME + " integration error details: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static synchronized void detach() {
        Listener listener = activeListener;
        if (listener != null) {
            try {
                HandlerList.unregisterAll(listener);
            }
            catch (Throwable ignored) {
            }
            activeListener = null;
        }
        provider = NoopCraftEngineProvider.INSTANCE;
    }

    /**
     * Test seam for injecting a fake {@link CraftEngineProvider} in unit tests without requiring CraftEngine runtime.
     */
    public static void setProviderForTest(CraftEngineProvider testProvider) {
        provider = testProvider == null ? NoopCraftEngineProvider.INSTANCE : testProvider;
        RECENT_INSPECTS.clear();
        RECENT_REPLACED_STATES.clear();
    }

    public static void resetForTest() {
        provider = NoopCraftEngineProvider.INSTANCE;
        RECENT_INSPECTS.clear();
        RECENT_REPLACED_STATES.clear();
    }

    public static boolean isAvailable() {
        return provider.isAvailable();
    }

    // --- Custom Items ---

    public static String getCustomItemId(ItemStack item) {
        if (item == null || !provider.isAvailable()) {
            return null;
        }
        return provider.getCustomItemId(item);
    }

    public static ItemStack buildCustomItem(String customId, int amount) {
        if (customId == null || customId.isEmpty() || amount <= 0 || !provider.isAvailable()) {
            return null;
        }
        return provider.buildCustomItem(customId, amount);
    }

    public static boolean isCustomItemId(String id) {
        return id != null && !id.isEmpty() && provider.isCustomItemId(id);
    }

    // --- Custom Blocks ---

    public static boolean isCustomBlock(Block block) {
        return block != null && provider.isAvailable() && provider.isCustomBlock(block);
    }

    public static boolean isCustomBlockId(String id) {
        return id != null && !id.isEmpty() && provider.isCustomBlockId(id);
    }

    public static String getCustomBlockStateString(Block block) {
        if (block == null || !provider.isAvailable()) {
            return null;
        }
        return provider.getCustomBlockStateString(block);
    }

    public static BlockData getCustomBlockBukkitData(String blockStateString, String blockId) {
        if (!provider.isAvailable()) {
            return null;
        }
        return provider.getCustomBlockBukkitData(blockStateString, blockId);
    }

    public static boolean placeCustomBlock(Location location, String blockStateString, String blockId) {
        if (location == null || !provider.isAvailable()) {
            return false;
        }
        return provider.placeCustomBlock(location, blockStateString, blockId);
    }

    public static boolean removeCustomBlock(Block block, boolean clearInventories) {
        if (block == null || !provider.isAvailable()) {
            return false;
        }
        return provider.removeCustomBlock(block, clearInventories);
    }

    public static ItemStack[] getCustomBlockStorageContents(Block block) {
        if (block == null || !provider.isAvailable()) {
            return null;
        }
        return provider.getCustomBlockStorageContents(block);
    }

    // --- Custom Furniture ---

    public static boolean isCustomFurnitureId(String id) {
        return id != null && !id.isEmpty() && provider.isCustomFurnitureId(id);
    }

    public static boolean placeFurniture(Location location, String furnitureId, String variant, byte[] pdcBytes) {
        if (location == null || furnitureId == null || furnitureId.isEmpty() || !provider.isAvailable()) {
            return false;
        }
        return provider.placeFurniture(location, furnitureId, variant, pdcBytes);
    }

    public static boolean removeFurniture(Location location, String furnitureId, boolean clearInventories) {
        if (location == null || furnitureId == null || furnitureId.isEmpty() || !provider.isAvailable()) {
            return false;
        }
        return provider.removeFurniture(location, furnitureId, clearInventories);
    }

    public static boolean isFurnitureEntity(Entity entity) {
        return entity != null && provider.isAvailable() && provider.isFurnitureEntity(entity);
    }

    // --- Virtual Containers ---

    public static boolean isVirtualContainer(InventoryHolder holder) {
        return holder != null && provider.isAvailable() && provider.isVirtualContainer(holder);
    }

    public static Location resolveContainerLocation(Inventory inventory) {
        if (inventory == null || !provider.isAvailable()) {
            return null;
        }
        return provider.resolveContainerLocation(inventory);
    }

    public static Inventory resolveBlockOrFurnitureInventory(Block block) {
        if (block == null || !provider.isAvailable()) {
            return null;
        }
        return provider.resolveBlockOrFurnitureInventory(block);
    }

    public static void markContainerChanged(Block block, Inventory inventory) {
        if (provider.isAvailable()) {
            provider.markContainerChanged(block, inventory);
        }
    }

    public static boolean hasDisplayFurniture(Block block) {
        return block != null && provider.isAvailable() && provider.hasDisplayFurniture(block);
    }

    public static ItemStack getDisplayFurnitureItem(Block block) {
        if (block == null || !provider.isAvailable()) {
            return null;
        }
        return provider.getDisplayFurnitureItem(block);
    }

    public static boolean setDisplayFurnitureItem(Block block, ItemStack item) {
        if (block == null || !provider.isAvailable()) {
            return false;
        }
        return provider.setDisplayFurnitureItem(block, item);
    }

    // --- Localization & Completion ---

    public static CraftEngineLocaleSnapshot localeSnapshot() {
        CraftEngineLocaleSnapshot snapshot = provider.localeSnapshot();
        return snapshot == null ? CraftEngineLocaleSnapshot.EMPTY : snapshot;
    }

    public static String getClientTranslationKey(String identifier) {
        return localeSnapshot().getClientTranslationKey(identifier);
    }

    public static String getChineseName(String identifier) {
        return localeSnapshot().getChineseName(identifier);
    }

    public static String resolveChineseAlias(String input) {
        return localeSnapshot().resolveChineseAlias(input);
    }

    public static Set<String> loadedIds() {
        return provider.loadedIds();
    }

    public static CraftEngineProvider.LoadedCounts loadedCounts() {
        if (!provider.isAvailable()) {
            return CraftEngineProvider.LoadedCounts.EMPTY;
        }
        CraftEngineProvider.LoadedCounts counts = provider.loadedCounts();
        return counts == null ? CraftEngineProvider.LoadedCounts.EMPTY : counts;
    }

    public static Set<String> loadedChineseNames() {
        return localeSnapshot().chineseNames();
    }

    /**
     * Checks whether {@code identifier} is a known CraftEngine ID — either currently loaded
     * in CraftEngine or historically present in {@code co_material_map} under a non-{@code minecraft:} namespace.
     */
    public static boolean isKnownId(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return false;
        }
        String normalized = identifier.trim().toLowerCase(Locale.ROOT);
        int colon = normalized.indexOf(':');
        if (colon <= 0 || colon >= normalized.length() - 1 || normalized.indexOf(':', colon + 1) >= 0) {
            return false;
        }
        if (normalized.startsWith("minecraft:")) {
            return false;
        }
        if (provider.isKnownLoadedId(normalized) || localeSnapshot().containsLoadedId(normalized)) {
            return true;
        }
        return MaterialUtils.getBlockId(normalized, false) > 0;
    }

    public static boolean isCustomNamespace(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return false;
        }
        int colon = identifier.indexOf(':');
        return colon > 0 && colon < identifier.length() - 1 && !identifier.toLowerCase(Locale.ROOT).startsWith("minecraft:");
    }

    // --- Inspect Dedup & Replaced Block State Handoff ---

    public static void markRecentInspect(UUID playerId) {
        if (playerId != null) {
            long now = System.currentTimeMillis();
            RECENT_INSPECTS.put(playerId, now);
            if (RECENT_INSPECTS.size() > 256) {
                RECENT_INSPECTS.values().removeIf(ts -> now - ts > 1000L);
            }
        }
    }

    public static boolean isWithinRecentInspectWindow(UUID playerId) {
        if (playerId == null) {
            return false;
        }
        Long ts = RECENT_INSPECTS.get(playerId);
        if (ts == null) {
            return false;
        }
        long elapsed = System.currentTimeMillis() - ts;
        if (elapsed >= 0L && elapsed <= INSPECT_ABSORB_WINDOW_MS) {
            return true;
        }
        RECENT_INSPECTS.remove(playerId, ts);
        return false;
    }

    public static void clearRecentInspect(UUID playerId) {
        if (playerId != null) {
            RECENT_INSPECTS.remove(playerId);
        }
    }

    public static void recordReplacedBlockState(Location location, BlockState replacedState) {
        if (location == null || location.getWorld() == null || replacedState == null) {
            return;
        }
        long now = System.currentTimeMillis();
        RECENT_REPLACED_STATES.put(locationKey(location), new ReplacedStateEntry(replacedState, now));
        if (RECENT_REPLACED_STATES.size() > 256) {
            RECENT_REPLACED_STATES.values().removeIf(entry -> now - entry.timestamp > REPLACED_STATE_TTL_MS);
        }
    }

    public static BlockState consumeReplacedBlockState(Location location) {
        if (location == null || location.getWorld() == null) {
            return null;
        }
        ReplacedStateEntry entry = RECENT_REPLACED_STATES.remove(locationKey(location));
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() - entry.timestamp > REPLACED_STATE_TTL_MS) {
            return null;
        }
        return entry.state;
    }

    public static void clearWorld(UUID worldUid) {
        if (worldUid == null) {
            return;
        }
        String prefix = worldUid.toString() + ":";
        RECENT_REPLACED_STATES.keySet().removeIf(key -> key != null && key.startsWith(prefix));
    }

    private static String locationKey(Location location) {
        World world = location.getWorld();
        return (world == null ? "" : world.getUID().toString())
                + ":" + location.getBlockX() + ":" + location.getBlockY() + ":" + location.getBlockZ();
    }

    private record ReplacedStateEntry(BlockState state, long timestamp) {
    }

    private static final class LifecycleListener implements Listener {
        private final CoreProtect plugin;

        private LifecycleListener(CoreProtect plugin) {
            this.plugin = plugin;
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginEnable(PluginEnableEvent event) {
            if (PLUGIN_NAME.equals(event.getPlugin().getName())) {
                attach(plugin);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginDisable(PluginDisableEvent event) {
            if (PLUGIN_NAME.equals(event.getPlugin().getName())) {
                detach();
            }
        }
    }
}
