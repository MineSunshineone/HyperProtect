package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.language.Phrase;
import net.coreprotect.listener.block.BlockBreakListener;
import net.coreprotect.listener.block.BlockUtil;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.listener.player.inspector.BlockInspector;
import net.coreprotect.listener.player.inspector.ContainerInspector;
import net.coreprotect.listener.player.inspector.InteractionInspector;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureHitEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent;
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent;
import net.momirealms.craftengine.bukkit.entity.furniture.BukkitFurniture;
import net.momirealms.craftengine.bukkit.entity.furniture.behavior.DisplayItemFurnitureBehaviorTemplate.DisplayItemFurnitureController;
import net.momirealms.craftengine.core.block.ImmutableBlockState;
import net.momirealms.craftengine.core.item.Item;

/**
 * CraftEngine 26.11 event listener handling reload cache refresh, custom blocks, custom furniture,
 * {@code /co i} inspection interception (with 100ms paired Bukkit event absorption), and display/dye tracking.
 */
public final class CraftEngineListener implements Listener {

    private final CraftEngineHook hook;
    private final BlockInspector blockInspector = new BlockInspector();
    private final ContainerInspector containerInspector = new ContainerInspector();
    private final InteractionInspector interactionInspector = new InteractionInspector();
    private final java.util.concurrent.ConcurrentHashMap<FurnitureIdentityKey, Runnable> pendingFurniturePlacements = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class FurnitureIdentityKey {
        private final BukkitFurniture furniture;

        private FurnitureIdentityKey(BukkitFurniture furniture) {
            this.furniture = furniture;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(furniture);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof FurnitureIdentityKey other && other.furniture == this.furniture;
        }
    }

    public CraftEngineListener(CraftEngineHook hook) {
        this.hook = hook;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCraftEngineReload(CraftEngineReloadEvent event) {
        hook.refreshLocaleSnapshot();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        CraftEngineBridge.clearRecentInspect(event.getPlayer().getUniqueId());
    }

    // --- /co i Inspection Interception (LOWEST) + 100ms Paired Bukkit Event Absorption ---

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerInteractAbsorb(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName()))
                && CraftEngineBridge.isWithinRecentInspectWindow(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCustomBlockInteractInspect(CustomBlockInteractEvent event) {
        Player player = event.player();
        if (!isInspecting(player)) {
            return;
        }
        event.setCancelled(true);
        CraftEngineBridge.markRecentInspect(player.getUniqueId());

        Block block = event.bukkitBlock();
        if (block == null || block.getWorld() == null) {
            return;
        }
        if (event.action() == CustomBlockInteractEvent.Action.RIGHT_CLICK) {
            Config config = Config.getConfig(block.getWorld());
            if (config.CONTAINER_TRANSACTIONS && hook.getBlockStorageInventory(block) != null) {
                containerInspector.performContainerLookup(player, block.getLocation());
            }
            else if (config.PLAYER_INTERACTIONS) {
                interactionInspector.performInteractionLookup(player, block);
            }
            else {
                blockInspector.performBlockLookup(player, block.getState());
            }
        }
        else {
            blockInspector.performBlockLookup(player, block.getState());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onFurnitureHitInspect(FurnitureHitEvent event) {
        Player player = event.player();
        if (!isInspecting(player)) {
            return;
        }
        // Cancel at LOWEST so multi-hit furniture is never damaged or broken while inspecting
        event.setCancelled(true);
        CraftEngineBridge.markRecentInspect(player.getUniqueId());

        Location loc = event.location();
        if (loc != null && loc.getWorld() != null) {
            blockInspector.performBlockLookup(player, loc.getBlock().getState());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onFurnitureInteractInspect(FurnitureInteractEvent event) {
        Player player = event.player();
        if (!isInspecting(player)) {
            return;
        }
        event.setCancelled(true);
        CraftEngineBridge.markRecentInspect(player.getUniqueId());

        BukkitFurniture furniture = event.furniture();
        Location loc = event.location();
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        boolean hasContainer = hook.getFurnitureStorageInventory(furniture) != null
                || hook.findDisplayController(furniture) != null;
        Config config = Config.getConfig(loc.getWorld());
        if (hasContainer && config.CONTAINER_TRANSACTIONS) {
            containerInspector.performContainerLookup(player, loc.getBlock().getLocation());
        }
        else if (config.PLAYER_INTERACTIONS) {
            interactionInspector.performInteractionLookup(player, loc.getBlock());
        }
        else {
            blockInspector.performBlockLookup(player, loc.getBlock().getState());
        }
    }

    // --- Custom Block Logging ---

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCustomBlockPlace(CustomBlockPlaceEvent event) {
        Block block = event.bukkitBlock();
        World world = block.getWorld();
        BlockState replacedState = CraftEngineBridge.consumeReplacedBlockState(block.getLocation());
        if (!Config.getConfig(world).BLOCK_PLACE) {
            return;
        }
        Player player = event.player();
        FarmControlEngine.active().onPlayerBlockMutation(world, block.getX(), block.getY(), block.getZ());

        ImmutableBlockState state = event.blockState();
        String stateString = state.toString();
        BlockState snapshot = block.getState();
        Queue.queueBlockPlace(player.getName(), snapshot, null, replacedState, null, -1, 0, stateString);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCustomBlockBreak(CustomBlockBreakEvent event) {
        Block block = event.bukkitBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        Player player = event.getPlayer();
        String user = player.getName();

        FarmControlEngine.active().onPlayerBlockMutation(world, block.getX(), block.getY(), block.getZ());

        if (config.CONTAINER_TRANSACTIONS) {
            Inventory storage = hook.getBlockStorageInventory(block);
            if (storage != null) {
                ItemStack[] contents = ItemUtils.getContainerState(storage.getContents());
                if (hasNonEmptyItem(contents)) {
                    InventoryChangeListener.queueContainerBreak(user, block.getLocation(), Material.CHEST, contents);
                }
            }
        }

        if (config.BLOCK_BREAK) {
            ImmutableBlockState state = event.blockState();
            String stateString = state.toString();
            Queue.queueBlockBreak(user, block.getState(), null, stateString, 0);
        }

        // Scan adjacent attached blocks (torches/signs/rails/etc.) and seed gravity column attribution above
        // without re-logging the base custom block's vanilla backing material.
        BlockBreakListener.processBlockBreak(player, user, block, false, BlockUtil.NONE);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCustomBlockInteract(CustomBlockInteractEvent event) {
        if (event.action() != CustomBlockInteractEvent.Action.RIGHT_CLICK) {
            return;
        }
        Block block = event.bukkitBlock();
        World world = block.getWorld();
        if (!Config.getConfig(world).PLAYER_INTERACTIONS) {
            return;
        }
        Player player = event.player();
        if (isInspecting(player)) {
            return;
        }
        String user = player.getName();
        if (FarmControlEngine.active().shouldLogPlayerInteraction(
                world, block.getX(), block.getY(), block.getZ(), user, block.getType())) {
            String stateString = event.blockState() != null ? event.blockState().toString() : block.getBlockData().getAsString();
            Queue.queuePlayerInteraction(user, block.getLocation(), block.getType(), stateString);
        }
    }

    // --- Custom Furniture Logging ---

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFurniturePlace(FurniturePlaceEvent event) {
        Location loc = event.location();
        if (loc == null || loc.getWorld() == null || !Config.getConfig(loc.getWorld()).BLOCK_PLACE) {
            return;
        }
        Player player = event.player();
        String user = player.getName();
        BukkitFurniture furniture = event.furniture();
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null) {
            logFurniturePlace(user, furniture, loc);
            return;
        }
        Location fallbackLoc = loc.clone();
        String fallbackMarker = encodeFurnitureMarker(furniture, fallbackLoc);
        FurnitureIdentityKey key = new FurnitureIdentityKey(furniture);
        pendingFurniturePlacements.put(key, () -> {
            Location current = (furniture.isValid() && furniture.location() != null) ? furniture.location() : fallbackLoc;
            String marker = furniture.isValid() ? encodeFurnitureMarker(furniture, current) : fallbackMarker;
            byte[] pdcBytes = hook.captureStrippedFurniturePdcBytes(furniture);
            Location blockLoc = current.getBlock().getLocation();
            CraftEngineMetaBlockState state = new CraftEngineMetaBlockState(blockLoc, null, null, CraftEngineFurnitureData.wrapPdcMeta(pdcBytes));
            Queue.queueBlockPlace(user, state, null, null, null, -1, 0, marker);
        });
        // Defer 1 tick on the same region so CE's post-event loadCustomDataFromItem() and EventTrigger.PLACE complete
        Scheduler.scheduleSyncDelayedTask(plugin, () -> {
            Runnable pending = pendingFurniturePlacements.remove(key);
            if (pending == null) {
                return;
            }
            try {
                if (furniture.isValid()) {
                    pending.run();
                }
            }
            catch (RuntimeException e) {
                ErrorReporter.report(e);
            }
        }, () -> pendingFurniturePlacements.remove(key), loc, 0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFurnitureBreak(FurnitureBreakEvent event) {
        BukkitFurniture furniture = event.furniture();
        Location loc = event.location();
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        // Flush same-tick pending placement before logging break to prevent 0-tick place+break rollback duplication.
        Runnable pendingPlace = pendingFurniturePlacements.remove(new FurnitureIdentityKey(furniture));
        if (pendingPlace != null) {
            try {
                pendingPlace.run();
            }
            catch (RuntimeException e) {
                ErrorReporter.report(e);
            }
        }
        World world = loc.getWorld();
        Config config = Config.getConfig(world);
        String user = event.player().getName();
        Location blockLocation = loc.getBlock().getLocation();

        if (config.CONTAINER_TRANSACTIONS) {
            Inventory storage = hook.getFurnitureStorageInventory(furniture);
            if (storage != null) {
                ItemStack[] contents = ItemUtils.getContainerState(storage.getContents());
                if (hasNonEmptyItem(contents)) {
                    InventoryChangeListener.queueContainerBreak(user, blockLocation, Material.CHEST, contents);
                }
            }
            DisplayItemFurnitureController display = hook.findDisplayController(furniture);
            if (display != null) {
                ItemStack displayed = hook.getDisplayItem(display);
                if (displayed != null && !displayed.getType().isAir() && displayed.getAmount() > 0) {
                    InventoryChangeListener.queueContainerBreak(user, blockLocation, Material.CHEST, new ItemStack[] { displayed });
                }
            }
        }

        if (config.BLOCK_BREAK) {
            String marker = encodeFurnitureMarker(furniture, loc);
            byte[] pdcBytes = hook.captureStrippedFurniturePdcBytes(furniture);
            List<Object> meta = CraftEngineFurnitureData.wrapPdcMeta(pdcBytes);
            CraftEngineMetaBlockState state = new CraftEngineMetaBlockState(blockLocation, null, null, meta);
            Queue.queueBlockBreak(user, state, null, marker, 0);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFurnitureInteract(FurnitureInteractEvent event) {
        if (isInspecting(event.player())) {
            return;
        }
        BukkitFurniture furniture = event.furniture();
        Location loc = event.location();
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null) {
            return;
        }

        World world = loc.getWorld();
        Config config = Config.getConfig(world);
        String user = event.player().getName();
        Location blockLocation = loc.getBlock().getLocation();

        if (config.PLAYER_INTERACTIONS && FarmControlEngine.active().shouldLogPlayerInteraction(
                world, blockLocation.getBlockX(), blockLocation.getBlockY(), blockLocation.getBlockZ(), user, Material.ARMOR_STAND)) {
            Queue.queuePlayerInteraction(user, blockLocation, Material.ARMOR_STAND, encodeFurnitureMarker(furniture, loc));
        }

        // 1. Track DisplayItemFurnitureController 1-tick single-slot diff
        DisplayItemFurnitureController display = hook.findDisplayController(furniture);
        if (display != null && config.CONTAINER_TRANSACTIONS) {
            trackDisplayItemDiff(plugin, furniture, display, user, loc, blockLocation);
        }

        // 2. Track furniture dyeing / sourceItem mutation (1-tick diff)
        if (config.BLOCK_PLACE && config.BLOCK_BREAK) {
            trackFurnitureSourceMutation(plugin, furniture, user, loc);
        }
    }

    private void trackDisplayItemDiff(
            CoreProtect plugin,
            BukkitFurniture furniture,
            DisplayItemFurnitureController display,
            String user,
            Location loc,
            Location blockLocation) {
        ItemStack beforeItem = hook.getDisplayItem(display);
        Scheduler.scheduleSyncDelayedTask(plugin, () -> {
            try {
                if (!furniture.isValid()) {
                    return;
                }
                ItemStack afterItem = hook.getDisplayItem(display);
                ItemStack[] beforeArr = toSingleSlotContainer(beforeItem);
                ItemStack[] afterArr = toSingleSlotContainer(afterItem);
                if (!ItemUtils.compareContainers(
                        toComparableSlot(beforeItem, beforeArr),
                        toComparableSlot(afterItem, afterArr))) {
                    Queue.queueSpecifiedContainerTransaction(user, blockLocation, Material.CHEST, null, beforeArr, afterArr);
                }
            }
            catch (RuntimeException e) {
                ErrorReporter.report(e);
            }
        }, loc, 1);
    }

    private static ItemStack[] toSingleSlotContainer(ItemStack item) {
        return item == null ? new ItemStack[0] : new ItemStack[] { item };
    }

    private static ItemStack[] toComparableSlot(ItemStack item, ItemStack[] nonEmptyArr) {
        return item == null ? new ItemStack[] { null } : nonEmptyArr;
    }

    private void trackFurnitureSourceMutation(
            CoreProtect plugin,
            BukkitFurniture furniture,
            String user,
            Location loc) {
        byte[] beforeSourceBytes = captureSourceItemBytes(furniture);
        byte[] beforePdcBytes = hook.captureStrippedFurniturePdcBytes(furniture);
        String beforeMarker = encodeFurnitureMarker(furniture, loc);
        Scheduler.scheduleSyncDelayedTask(plugin, () -> {
            try {
                if (!furniture.isValid()) {
                    return;
                }
                byte[] afterSourceBytes = captureSourceItemBytes(furniture);
                if (!Arrays.equals(beforeSourceBytes, afterSourceBytes)) {
                    Location current = furniture.location() != null ? furniture.location() : loc;
                    Location currentBlockLoc = current.getBlock().getLocation();
                    String afterMarker = encodeFurnitureMarker(furniture, current);
                    byte[] afterPdcBytes = hook.captureStrippedFurniturePdcBytes(furniture);
                    CraftEngineMetaBlockState oldState = new CraftEngineMetaBlockState(
                            currentBlockLoc, null, null, CraftEngineFurnitureData.wrapPdcMeta(beforePdcBytes));
                    CraftEngineMetaBlockState newState = new CraftEngineMetaBlockState(
                            currentBlockLoc, null, null, CraftEngineFurnitureData.wrapPdcMeta(afterPdcBytes));
                    Queue.queueBlockBreak(user, oldState, null, beforeMarker, 0);
                    Queue.queueBlockPlace(user, newState, null, null, null, -1, 0, afterMarker);
                }
            }
            catch (RuntimeException e) {
                ErrorReporter.report(e);
            }
        }, loc, 1);
    }

    private void logFurniturePlace(String user, BukkitFurniture furniture, Location loc) {
        Location blockLocation = loc.getBlock().getLocation();
        String marker = encodeFurnitureMarker(furniture, loc);
        byte[] pdcBytes = hook.captureStrippedFurniturePdcBytes(furniture);
        List<Object> meta = CraftEngineFurnitureData.wrapPdcMeta(pdcBytes);
        CraftEngineMetaBlockState state = new CraftEngineMetaBlockState(blockLocation, null, null, meta);
        Queue.queueBlockPlace(user, state, null, null, null, -1, 0, marker);
    }

    private static String encodeFurnitureMarker(BukkitFurniture furniture, Location loc) {
        String id = furniture.id().asString().toLowerCase(Locale.ROOT);
        String variant = furniture.currentVariant() != null ? furniture.currentVariant().name() : "";
        return CraftEngineFurnitureData.encode(id, variant, loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), loc.getPitch());
    }

    private static byte[] captureSourceItemBytes(BukkitFurniture furniture) {
        try {
            Item sourceItem = furniture.sourceItem();
            return sourceItem == null ? null : sourceItem.toBytes();
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasNonEmptyItem(ItemStack[] items) {
        if (items == null) {
            return false;
        }
        for (ItemStack item : items) {
            if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInspecting(Player player) {
        if (player == null || !Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName()))) {
            return false;
        }
        if (player.hasPermission("coreprotect.inspect")) {
            return true;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
        ConfigHandler.inspecting.put(player.getName(), false);
        return false;
    }
}
