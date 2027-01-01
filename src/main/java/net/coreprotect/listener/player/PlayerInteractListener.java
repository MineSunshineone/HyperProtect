package net.coreprotect.listener.player;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Jukebox;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.Bisected.Half;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Bed.Part;
import org.bukkit.block.data.type.Cake;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.block.data.type.Scaffolding;
import org.bukkit.block.data.type.SeaPickle;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Snow;
import org.bukkit.block.data.type.TurtleEgg;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.Vector;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.language.Phrase;
import net.coreprotect.listener.block.BlockExplodeListener;
import net.coreprotect.listener.block.CampfireStartListener;
import net.coreprotect.listener.player.inspector.BlockInspector;
import net.coreprotect.listener.player.inspector.ContainerInspector;
import net.coreprotect.listener.player.inspector.InteractionInspector;
import net.coreprotect.listener.player.inspector.SignInspector;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public final class PlayerInteractListener implements Listener {

    private static final Set<Material> SIGN_DYES = EnumSet.of(Material.BLACK_DYE, Material.BLUE_DYE, Material.BROWN_DYE, Material.CYAN_DYE,
            Material.GRAY_DYE, Material.GREEN_DYE, Material.LIGHT_BLUE_DYE, Material.LIGHT_GRAY_DYE, Material.LIME_DYE,
            Material.MAGENTA_DYE, Material.ORANGE_DYE, Material.PINK_DYE, Material.PURPLE_DYE, Material.RED_DYE, Material.WHITE_DYE, Material.YELLOW_DYE);
    private static final Set<Material> ENTITY_LAUNCH_ITEMS = EnumSet.of(Material.ARMOR_STAND, Material.END_CRYSTAL, Material.BOW, Material.CROSSBOW, Material.TRIDENT,
            Material.EXPERIENCE_BOTTLE, Material.SPLASH_POTION, Material.LINGERING_POTION, Material.ENDER_PEARL, Material.FIREWORK_ROCKET, Material.EGG, Material.SNOWBALL);

    static {
        for (String name : new String[] { "WIND_CHARGE", "BLUE_EGG", "BROWN_EGG", "ICE_BALL" }) {
            Material material = Material.getMaterial(name);
            if (material != null) {
                ENTITY_LAUNCH_ITEMS.add(material);
            }
        }
    }

    public static final ConcurrentHashMap<String, Object[]> lastInspectorEvent = new ConcurrentHashMap<>();

    private final BlockInspector blockInspector = new BlockInspector();
    private final SignInspector signInspector = new SignInspector();
    private final ContainerInspector containerInspector = new ContainerInspector();
    private final InteractionInspector interactionInspector = new InteractionInspector();

    public static void clearInspectorEvent(UUID playerId) {
        lastInspectorEvent.remove(playerId.toString());
    }

    public static void clearExpiredInspectorEvents(long now) {
        lastInspectorEvent.values().removeIf(event -> now - (long) event[0] > 1000L);
    }

    static boolean hasInspectPermission(Player player) {
        if (player.hasPermission("coreprotect.inspect")) {
            return true;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
        ConfigHandler.inspecting.put(player.getName(), false);
        return false;
    }

    static boolean beginEntityInspection(Player player, EquipmentSlot hand) {
        String id = player.getUniqueId().toString();
        long now = System.currentTimeMillis();
        Object[] previous = lastInspectorEvent.get(id);
        if (previous != null && now - (long) previous[0] < 100L) {
            return false;
        }
        lastInspectorEvent.put(id, new Object[] { now, hand });
        return true;
    }

    private static boolean shouldInspect(PlayerInteractEvent event) {
        EquipmentSlot eventHand = event.getHand();
        String uuid = event.getPlayer().getUniqueId().toString();
        long systemTime = System.currentTimeMillis();
        Object[] lastEvent = lastInspectorEvent.get(uuid);

        if (lastEvent != null) {
            long lastTime = (long) lastEvent[0];
            EquipmentSlot lastHand = (EquipmentSlot) lastEvent[1];

            if (systemTime - lastTime < 50 && eventHand != lastHand) {
                return false;
            }
        }

        lastInspectorEvent.put(uuid, new Object[] { systemTime, eventHand });
        return true;
    }

    static boolean containsItem(ItemStack itemStack) {
        return itemStack != null && itemStack.getType() != Material.AIR;
    }

    static ItemStack getHandItem(Player player, EquipmentSlot hand) {
        if (hand == EquipmentSlot.HAND) {
            return player.getInventory().getItemInMainHand();
        }
        else if (hand == EquipmentSlot.OFF_HAND) {
            return player.getInventory().getItemInOffHand();
        }

        return null;
    }

    private static boolean isSuppressingBlockUse(Player player) {
        if (!player.isSneaking()) {
            return false;
        }
        PlayerInventory inventory = player.getInventory();
        if (inventory == null) {
            return false;
        }
        return containsItem(inventory.getItemInMainHand()) || containsItem(inventory.getItemInOffHand());
    }

    private static boolean isHoldingMaterial(Player player, Material material) {
        PlayerInventory inventory = player.getInventory();
        if (inventory == null) {
            return false;
        }
        ItemStack mainHand = inventory.getItemInMainHand();
        if (containsItem(mainHand) && mainHand.getType() == material) {
            return true;
        }
        ItemStack offHand = inventory.getItemInOffHand();
        return containsItem(offHand) && offHand.getType() == material;
    }

    private static void handleRespawnAnchorInteract(Player player, World world, Block interactBlock) {
        if (isSuppressingBlockUse(player)) {
            return;
        }
        Config config = Config.getConfig(world);
        BlockData blockData = interactBlock.getBlockData();
        if (config.PLAYER_INTERACTIONS && FarmControlEngine.active().shouldLogPlayerInteraction(
                world, interactBlock.getX(), interactBlock.getY(), interactBlock.getZ(), player.getName(), Material.RESPAWN_ANCHOR)) {
            Queue.queuePlayerInteraction(player.getName(), interactBlock.getLocation(), Material.RESPAWN_ANCHOR, blockData.getAsString());
        }
        if (config.EXPLOSIONS && (!(blockData instanceof RespawnAnchor) || ((RespawnAnchor) blockData).getCharges() > 0)) {
            BlockExplodeListener.recordBlockDetonator(interactBlock, player.getName());
        }
        if (config.BLOCK_PLACE && blockData instanceof RespawnAnchor) {
            scheduleRespawnAnchorChargeLog(player, interactBlock, (RespawnAnchor) blockData);
        }
    }

    private static void scheduleRespawnAnchorChargeLog(Player player, Block interactBlock, RespawnAnchor anchor) {
        int beforeCharges = anchor.getCharges();
        if (beforeCharges >= anchor.getMaximumCharges() || !isHoldingMaterial(player, Material.GLOWSTONE)) {
            return;
        }
        BlockState before = interactBlock.getState();
        String user = player.getName();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = interactBlock.getState();
            BlockData afterData = after.getBlockData();
            if (after.getType() == Material.RESPAWN_ANCHOR && afterData instanceof RespawnAnchor
                    && ((RespawnAnchor) afterData).getCharges() == beforeCharges + 1) {
                Queue.queueBlockPlace(user, before, Material.RESPAWN_ANCHOR, before, Material.RESPAWN_ANCHOR, -1, 0, afterData.getAsString());
            }
        }, before.getLocation());
    }

    private static boolean isLecternBook(ItemStack itemStack) {
        if (!containsItem(itemStack)) {
            return false;
        }

        Material type = itemStack.getType();
        return type == Material.WRITABLE_BOOK || type == Material.WRITTEN_BOOK;
    }

    private static boolean containsLecternBook(ItemStack[] contents) {
        return contents != null && contents.length > 0 && isLecternBook(contents[0]);
    }

    private static void logLecternBookPlacement(Player player, Block block, ItemStack[] oldContents) {
        Location location = block.getLocation();
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> {
            BlockState blockState = location.getBlock().getState();
            if (blockState.getType() == Material.LECTERN && blockState instanceof InventoryHolder) {
                InventoryHolder inventoryHolder = (InventoryHolder) blockState;
                if (containsLecternBook(inventoryHolder.getInventory().getContents())) {
                    InventoryChangeListener.inventoryTransaction(player.getName(), location, oldContents);
                }
            }
        }, location, 1);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    protected void onPlayerInspect(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        World world = player.getWorld();

        if (!Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName()))) {
            return;
        }

        if (shouldCancelCustomInspect(player, event.getClickedBlock())) {
            event.setCancelled(true);
            return;
        }

        if (!hasInspectPermission(player)) {
            return;
        }

        Action action = event.getAction();
        if (action.equals(Action.LEFT_CLICK_BLOCK)) {
            handleLeftClickInspect(event, player, world);
        }
        else if (action.equals(Action.RIGHT_CLICK_BLOCK)) {
            handleRightClickInspect(event, player, world);
        }
    }

    private static boolean shouldCancelCustomInspect(Player player, Block clickedBlock) {
        if (top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge.isWithinRecentInspectWindow(player.getUniqueId())) {
            return true;
        }
        return clickedBlock != null
                && top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge.isCustomBlock(clickedBlock);
    }

    private void handleLeftClickInspect(PlayerInteractEvent event, Player player, World world) {
        Block clickedBlock = event.getClickedBlock();
        BlockState checkBlock = clickedBlock.getState();
        int y = checkBlock.getY();

        /* Check if clicking top half of double plant */
        BlockData checkBlockData = checkBlock.getBlockData();
        if (checkBlockData instanceof Bisected && !(checkBlockData instanceof Waterlogged)) {
            if (((Bisected) checkBlockData).getHalf().equals(Half.TOP) && y > BukkitAdapter.ADAPTER.getMinHeight(world)) {
                checkBlock = world.getBlockAt(checkBlock.getX(), checkBlock.getY() - 1, checkBlock.getZ()).getState();
            }
        }
        /* Check if clicking top half of bed */
        if (checkBlockData instanceof Bed) {
            Bed bed = (Bed) checkBlockData;
            if (bed.getPart().equals(Part.HEAD)) {
                checkBlock = clickedBlock.getRelative(bed.getFacing().getOppositeFace()).getState();
            }
        }

        blockInspector.performBlockLookup(player, checkBlock);

        if (checkBlockData instanceof Bisected) {
            PlayerInteractUtils.handleBisectedBlockVisualization(player, clickedBlock, world);
        }
        else {
            PlayerInteractUtils.refreshHorizontalNeighbors(player, clickedBlock, world);
        }

        event.setCancelled(true);
    }

    private void handleRightClickInspect(PlayerInteractEvent event, Player player, World world) {
        Block block = event.getClickedBlock();
        if (block == null) {
            return;
        }
        if (!tryInspectSpecialBlock(event, player, world, block)) {
            inspectPlacementBlock(event, player, world, block);
        }
        event.setCancelled(true);
    }

    private boolean tryInspectSpecialBlock(PlayerInteractEvent event, Player player, World world, Block clickedBlock) {
        Material type = clickedBlock.getType();
        boolean isInteractBlock = BlockGroup.INTERACT_BLOCKS.contains(type);
        boolean isContainerBlock = BlockGroup.CONTAINERS.contains(type);
        boolean isSignBlock = BukkitAdapter.ADAPTER.isSign(type);
        if (!isInteractBlock && !isContainerBlock && !isSignBlock) {
            return false;
        }

        if (isSignBlock) {
            if (shouldInspect(event)) {
                signInspector.performSignLookup(player, clickedBlock.getLocation());
            }
        }
        else if (isContainerBlock && Config.getConfig(world).CONTAINER_TRANSACTIONS) {
            Location location = resolveContainerInspectLocation(clickedBlock, type);
            if (shouldInspect(event)) {
                containerInspector.performContainerLookup(player, location);
            }
        }
        else if (isInteractBlock) {
            Block interactBlock = resolveDoorBaseBlock(clickedBlock, type);
            if (shouldInspect(event)) {
                interactionInspector.performInteractionLookup(player, interactBlock);
            }
        }
        return true;
    }

    private static Location resolveContainerInspectLocation(Block clickedBlock, Material type) {
        Location location = null;
        if (type.equals(Material.CHEST) || type.equals(Material.TRAPPED_CHEST) || BukkitAdapter.ADAPTER.isCopperChest(type)) {
            Chest chest = (Chest) clickedBlock.getState();
            InventoryHolder inventoryHolder = chest.getInventory().getHolder();
            if (inventoryHolder instanceof DoubleChest) {
                location = ((DoubleChest) inventoryHolder).getLocation();
            }
            else {
                location = chest.getLocation();
            }
        }
        return location != null ? location : clickedBlock.getLocation();
    }

    private void inspectPlacementBlock(PlayerInteractEvent event, Player player, World world, Block clickedBlock) {
        if (!shouldInspect(event)) {
            return;
        }
        BlockFace face = event.getBlockFace();
        Block fallbackBlock = face == null ? clickedBlock : clickedBlock.getRelative(face);
        Block targetBlock = resolveInspectPlacementTarget(event, clickedBlock);
        BlockState finalBlock = targetBlock.getState();
        blockInspector.performAirBlockLookup(player, finalBlock);

        ItemUtils.updateInventory(player);
        if (!targetBlock.equals(clickedBlock) && !targetBlock.equals(fallbackBlock)) {
            player.sendBlockChange(targetBlock.getLocation(), targetBlock.getBlockData());
        }
        if (event.hasItem()) {
            refreshBisectedPlacementPreview(player, world, event.getItem().getType(), finalBlock);
        }
    }

    private static void refreshBisectedPlacementPreview(Player player, World world, Material eventItem, BlockState finalBlock) {
        if (!BlockUtils.isBlock(eventItem) || !(eventItem.createBlockData() instanceof Bisected)) {
            return;
        }
        int x = finalBlock.getX();
        int y = finalBlock.getY();
        int z = finalBlock.getZ();
        if (y < (world.getMaxHeight() - 1)) {
            Block blockAbove = world.getBlockAt(x, y + 1, z);
            player.sendBlockChange(blockAbove.getLocation(), blockAbove.getBlockData());
        }
        int worldMinHeight = BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getMinHeight(world) : 0;
        if (y > worldMinHeight) {
            Block blockBelow = world.getBlockAt(x, y - 1, z);
            player.sendBlockChange(blockBelow.getLocation(), blockBelow.getBlockData());
        }
    }

    private static Block resolveDoorBaseBlock(Block interactBlock, Material type) {
        if (BlockGroup.DOORS.contains(type)) {
            int y = interactBlock.getY() - 1;
            Block blockUnder = interactBlock.getWorld().getBlockAt(interactBlock.getX(), y, interactBlock.getZ());
            if (blockUnder.getType().equals(type)) {
                return blockUnder;
            }
        }
        return interactBlock;
    }

    private static Block resolveInspectPlacementTarget(PlayerInteractEvent event, Block clickedBlock) {
        BlockFace face = event.getBlockFace();
        Block fallback = face == null ? clickedBlock : clickedBlock.getRelative(face);
        if (!event.hasItem()) {
            return fallback;
        }

        ItemStack item = event.getItem();
        if (item == null) {
            return fallback;
        }

        Material heldType = item.getType();
        if (BlockUtils.isAir(heldType) || !BlockUtils.isBlock(heldType)) {
            return fallback;
        }

        if ((heldType == Material.LILY_PAD || "FROGSPAWN".equals(heldType.name())) && clickedBlock.isLiquid()) {
            return clickedBlock.getRelative(BlockFace.UP);
        }

        if (heldType == Material.SCAFFOLDING && clickedBlock.getType() == Material.SCAFFOLDING) {
            return resolveScaffoldingPlacementTarget(event.getPlayer(), clickedBlock, face, fallback);
        }

        if (isBlockReplaceable(clickedBlock)) {
            return clickedBlock;
        }

        if (canMergeIntoClickedBlock(event, clickedBlock, heldType, face)) {
            return clickedBlock;
        }

        return fallback;
    }

    private static Block resolveScaffoldingPlacementTarget(Player player, Block clickedBlock, BlockFace face, Block fallback) {
        BlockFace direction = resolveScaffoldingDirection(player, face);
        if (direction == null) {
            return fallback;
        }

        int maxDist = getScaffoldingMaxDistance(clickedBlock);
        World world = clickedBlock.getWorld();
        int minHeight = world != null && BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getMinHeight(world) : 0;
        int maxHeight = world != null ? world.getMaxHeight() : 320;
        int maxSteps = direction.getModY() == 0 ? maxDist : Math.max(1, maxHeight - minHeight);
        Block cursor = clickedBlock.getRelative(direction);
        for (int step = 0; step < maxSteps; step++) {
            int y = cursor.getY();
            if (y < minHeight || y >= maxHeight) {
                return fallback;
            }
            if (cursor.getType() != Material.SCAFFOLDING) {
                return isBlockReplaceable(cursor) ? cursor : fallback;
            }
            cursor = cursor.getRelative(direction);
        }
        return fallback;
    }

    private static BlockFace resolveScaffoldingDirection(Player player, BlockFace face) {
        if (player != null && player.isSneaking()) {
            return face;
        }
        if (face == BlockFace.UP) {
            return player != null ? player.getFacing() : BlockFace.UP;
        }
        return BlockFace.UP;
    }

    private static int getScaffoldingMaxDistance(Block clickedBlock) {
        BlockData clickedData = clickedBlock.getBlockData();
        if (clickedData instanceof Scaffolding) {
            int dataMax = ((Scaffolding) clickedData).getMaximumDistance();
            if (dataMax > 0) {
                return dataMax;
            }
        }
        return 7;
    }

    private static boolean canMergeIntoClickedBlock(PlayerInteractEvent event, Block clickedBlock, Material heldType, BlockFace face) {
        if (heldType != clickedBlock.getType()) {
            return false;
        }
        BlockData data = clickedBlock.getBlockData();
        if (heldType == Material.SNOW && data instanceof Snow) {
            Snow snow = (Snow) data;
            return face == BlockFace.UP && snow.getLayers() < snow.getMaximumLayers();
        }
        if (data instanceof Slab) {
            return canMergeIntoSlab(event, clickedBlock, (Slab) data, face);
        }
        if (data instanceof SeaPickle) {
            SeaPickle pickle = (SeaPickle) data;
            return pickle.getPickles() < pickle.getMaximumPickles();
        }
        if (data instanceof TurtleEgg) {
            TurtleEgg egg = (TurtleEgg) data;
            return egg.getEggs() < egg.getMaximumEggs();
        }
        return BukkitAdapter.ADAPTER != null && BukkitAdapter.ADAPTER.canIncrementBlockCount(data);
    }

    private static boolean canMergeIntoSlab(PlayerInteractEvent event, Block clickedBlock, Slab slab, BlockFace face) {
        if (slab.getType() == Slab.Type.DOUBLE) {
            return false;
        }
        if (face == BlockFace.UP) {
            return slab.getType() == Slab.Type.BOTTOM;
        }
        if (face == BlockFace.DOWN) {
            return slab.getType() == Slab.Type.TOP;
        }
        Vector clickedPos = BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getClickedPosition(event) : null;
        if (clickedPos == null) {
            return false;
        }
        double y = clickedPos.getY();
        double hitY = (y >= 0.0 && y <= 1.0) ? y : y - clickedBlock.getY();
        return slab.getType() == Slab.Type.BOTTOM ? hitY > 0.5 : hitY <= 0.5;
    }

    private static boolean isBlockReplaceable(Block block) {
        if (PaperAdapter.ADAPTER != null) {
            return PaperAdapter.ADAPTER.isReplaceable(block);
        }
        if (BukkitAdapter.ADAPTER != null) {
            return BukkitAdapter.ADAPTER.isReplaceable(block);
        }
        return BukkitAdapter.isBasicReplaceable(block);
    }

    private record SignDecorationContext(
            Player player,
            Block block,
            BlockState blockState,
            Config config,
            SignState oldSign,
            boolean changingColor,
            boolean changingGlow,
            Boolean interactionFront) {
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onPlayerInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        /* Logging for players punching out fire blocks. */
        if (action.equals(Action.LEFT_CLICK_BLOCK)) {
            handleLeftClickBlock(event);
        }
        else if (action.equals(Action.RIGHT_CLICK_BLOCK) || action.equals(Action.RIGHT_CLICK_AIR)) {
            handleRightClick(event, action);
        }
        else if (action == Action.PHYSICAL && event.useInteractedBlock() != Event.Result.DENY) {
            handlePhysicalInteract(event);
        }
    }

    private static void handleLeftClickBlock(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        World world = block.getWorld();
        if (event.useInteractedBlock() == Event.Result.DENY) {
            return;
        }
        if (block.getType() == Material.DRAGON_EGG) {
            PlayerInteractUtils.clickedDragonEgg(event.getPlayer(), block);
        }
        if (Config.getConfig(world).BLOCK_BREAK) {
            Block relativeBlock = block.getRelative(event.getBlockFace());
            if (BlockGroup.FIRE.contains(relativeBlock.getType())) {
                Player player = event.getPlayer();
                Material type = relativeBlock.getType();
                Queue.queueBlockBreak(player.getName(), relativeBlock.getState(), type, relativeBlock.getBlockData().getAsString(), 0);
            }
        }
    }

    private static void handleRightClick(PlayerInteractEvent event, Action action) {
        Player player = event.getPlayer();
        Block block = event.getClickedBlock();
        World world = player.getWorld();

        if (action.equals(Action.RIGHT_CLICK_BLOCK) && block != null && event.useInteractedBlock() != Event.Result.DENY) {
            if (!handleRightClickBlock(event, player, block, world)) {
                return;
            }
        }

        if (event.useItemInHand() != Event.Result.DENY) {
            handleRightClickItem(event, player, block, world);
        }
    }

    private static boolean handleRightClickBlock(PlayerInteractEvent event, Player player, Block block, World world) {
        Material type = block.getType();
        if (type.name().endsWith("_BED")) {
            BlockExplodeListener.recordBlockDetonator(block, player.getName());
        }

        boolean isCake = false;
        if (BukkitAdapter.ADAPTER.isSign(type)) {
            handleSignRightClick(event, player, block, world);
        }
        else if (type == Material.RESPAWN_ANCHOR) {
            if (event.getHand() == EquipmentSlot.HAND) {
                handleRespawnAnchorInteract(player, world, block);
            }
        }
        else if (BlockGroup.INTERACT_BLOCKS.contains(type)) {
            handleStandardBlockInteract(event, player, block, world, type);
        }
        else if (BlockGroup.LIGHTABLES.contains(type)) {
            handleLightableInteract(event, player, block, world, type);
            isCake = type.name().endsWith("_CANDLE_CAKE");
        }
        else if (!handleContainerOrEggRightClick(event, player, block, world, type)) {
            return false;
        }

        if (isCake || type == Material.CAKE) {
            handleCakeInteract(event, player, block, world, type);
        }
        return true;
    }

    private static boolean handleContainerOrEggRightClick(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        if (type == Material.JUKEBOX) {
            handleJukeboxInteract(event, player, block, world, type);
        }
        else if (type == Material.LECTERN) {
            handleLecternInteract(event, player, block, world);
        }
        else if (BukkitAdapter.ADAPTER.isChiseledBookshelf(type)) {
            return handleChiseledBookshelfInteract(event, player, block, world, type);
        }
        else if (BukkitAdapter.ADAPTER.isShelf(type)) {
            handleShelfInteract(event, player, block, world, type);
        }
        else if (BukkitAdapter.ADAPTER.isDecoratedPot(type)) {
            InventoryChangeListener.inventoryTransaction(player.getName(), block.getState().getLocation(), null);
        }
        else if (type == Material.DRAGON_EGG) {
            PlayerInteractUtils.clickedDragonEgg(player, block);
        }
        return true;
    }

    private static void handleSignRightClick(PlayerInteractEvent event, Player player, Block block, World world) {
        ItemStack hand = getHandItem(player, event.getHand());
        Material handType = containsItem(hand) ? hand.getType() : null;
        Config config = Config.getConfig(world);
        if (handType == null || !config.SIGN_TEXT || !isSignDecorationItem(handType)) {
            return;
        }
        BlockState blockState = block.getState();
        Sign sign = (Sign) blockState;
        SignState oldSign = SignState.capture(sign);
        if (oldSign.isWaxed()) {
            return;
        }
        SignDecorationContext ctx = new SignDecorationContext(
                player,
                block,
                blockState,
                config,
                oldSign,
                SIGN_DYES.contains(handType),
                handType.name().endsWith("INK_SAC"),
                PaperAdapter.ADAPTER.getSignInteractionSide(sign, player));
        Scheduler.runTask(CoreProtect.getInstance(), () -> logSignDecorationIfChanged(ctx), block.getLocation());
    }

    private static boolean isSignDecorationItem(Material handType) {
        return SIGN_DYES.contains(handType) || handType.name().endsWith("INK_SAC") || handType == Material.HONEYCOMB;
    }

    private static void logSignDecorationIfChanged(SignDecorationContext ctx) {
        BlockState newState = ctx.block().getState();
        if (!(newState instanceof Sign)) {
            return;
        }
        Sign newSign = (Sign) newState;
        SignState oldSign = ctx.oldSign();
        SignState after = oldSign.withDecoration(
                BukkitAdapter.ADAPTER.getColor(newSign, true),
                BukkitAdapter.ADAPTER.getColor(newSign, false),
                BukkitAdapter.ADAPTER.isGlowing(newSign, true),
                BukkitAdapter.ADAPTER.isGlowing(newSign, false),
                BukkitAdapter.ADAPTER.isWaxed(newSign));
        Boolean modifyingFront = resolveModifiedSignSide(ctx, oldSign, after);
        if (modifyingFront == null) {
            return;
        }
        SignState before = buildSignBeforeDecoration(ctx, oldSign, after, modifyingFront);
        BlockState blockState = ctx.blockState();
        Location location = blockState.getLocation();
        String user = ctx.player().getName();
        Queue.queueSignText(user, location, SignActions.BEFORE, before, modifyingFront, 1);
        if (ctx.config().BLOCK_PLACE) {
            Queue.queueBlockPlace(user, blockState, blockState.getType(), blockState, blockState.getType(), -1, 0, blockState.getBlockData().getAsString());
        }
        Queue.queueSignText(user, location, SignActions.EDIT, after, modifyingFront, 0);
    }

    private static Boolean resolveModifiedSignSide(SignDecorationContext ctx, SignState oldSign, SignState after) {
        Boolean interactionFront = ctx.interactionFront();
        if (!ctx.changingColor() && !ctx.changingGlow()) {
            if (oldSign.isWaxed() == after.isWaxed()) {
                return null;
            }
            return interactionFront != null ? interactionFront : Boolean.TRUE;
        }
        boolean frontChanged = isSignSideDecorationChanged(ctx, oldSign, after, true);
        boolean backChanged = isSignSideDecorationChanged(ctx, oldSign, after, false);
        if (interactionFront == null && frontChanged == backChanged) {
            return null;
        }
        boolean modifyingFront = interactionFront != null ? interactionFront : !backChanged;
        boolean propertyChanged = modifyingFront ? frontChanged : backChanged;
        return propertyChanged ? modifyingFront : null;
    }

    private static boolean isSignSideDecorationChanged(SignDecorationContext ctx, SignState oldSign, SignState after, boolean front) {
        if (ctx.changingColor()) {
            return oldSign.getColor(front) != after.getColor(front);
        }
        return ctx.changingGlow() && oldSign.isGlowing(front) != after.isGlowing(front);
    }

    private static SignState buildSignBeforeDecoration(SignDecorationContext ctx, SignState oldSign, SignState after, boolean modifyingFront) {
        SignState colorFront = (ctx.changingColor() && modifyingFront) ? oldSign : after;
        SignState colorBack = (ctx.changingColor() && !modifyingFront) ? oldSign : after;
        SignState glowFront = (ctx.changingGlow() && modifyingFront) ? oldSign : after;
        SignState glowBack = (ctx.changingGlow() && !modifyingFront) ? oldSign : after;
        boolean waxed = (ctx.changingColor() || ctx.changingGlow()) ? after.isWaxed() : oldSign.isWaxed();
        return oldSign.withDecoration(
                colorFront.getColor(true),
                colorBack.getColor(false),
                glowFront.isGlowing(true),
                glowBack.isGlowing(false),
                waxed);
    }

    private static void handleStandardBlockInteract(PlayerInteractEvent event, Player player, Block clickedBlock, World world, Material type) {
        if (event.getHand() != EquipmentSlot.HAND || !Config.getConfig(world).PLAYER_INTERACTIONS) {
            return;
        }
        Block interactBlock = resolveDoorBaseBlock(clickedBlock, type);
        if (FarmControlEngine.active().shouldLogPlayerInteraction(
                world, interactBlock.getX(), interactBlock.getY(), interactBlock.getZ(), player.getName(), type)) {
            Queue.queuePlayerInteraction(player.getName(), interactBlock.getLocation(), type, interactBlock.getBlockData().getAsString());
        }
    }

    private static void handleLightableInteract(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        BlockData blockData = block.getBlockData();
        ItemStack hand = getHandItem(player, event.getHand());
        if (isExtinguishingLightable(event.getHand(), hand, type) && blockData instanceof Lightable && ((Lightable) blockData).isLit()) {
            if (Config.getConfig(world).BLOCK_PLACE) {
                scheduleExtinguishLog(player.getName(), block, type);
            }
        }
        else if (shouldCacheCampfireInteract(player, type, hand)) {
            Location location = block.getLocation();
            int wid = WorldUtils.getWorldId(world.getName());
            String coordinates = location.getBlockX() + "." + location.getBlockY() + "." + location.getBlockZ() + "." + wid + "." + type.name();
            CacheHandler.interactCache.put(coordinates, new Object[] { System.currentTimeMillis(), hand.clone(), player.getName() });
        }
    }

    private static boolean isExtinguishingLightable(EquipmentSlot handSlot, ItemStack hand, Material blockType) {
        if (handSlot != EquipmentSlot.HAND && handSlot != EquipmentSlot.OFF_HAND) {
            return false;
        }
        if (BlockGroup.CANDLES.contains(blockType)) {
            return !containsItem(hand);
        }
        return containsItem(hand) && hand.getType().name().endsWith("_SHOVEL");
    }

    private static boolean shouldCacheCampfireInteract(Player player, Material type, ItemStack hand) {
        if (!CampfireStartListener.useCampfireStartEvent) {
            return false;
        }
        if (type != Material.CAMPFIRE && type != Material.SOUL_CAMPFIRE) {
            return false;
        }
        return containsItem(hand) && hand.getType() != Material.BUCKET && player.getGameMode() != GameMode.CREATIVE;
    }

    private static void scheduleExtinguishLog(String user, Block block, Material type) {
        BlockState before = block.getState();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = block.getState();
            BlockData afterData = after.getBlockData();
            if (after.getType() == type && afterData instanceof Lightable && !((Lightable) afterData).isLit()) {
                Queue.queueBlockPlace(user, before, type, before, type, -1, 0, afterData.getAsString());
            }
        }, before.getLocation());
    }

    private static void handleJukeboxInteract(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        ItemStack hand = getHandItem(player, event.getHand());
        // Sneaking while holding an item/block places the block instead of interacting with the Jukebox
        if (player.isSneaking() && containsItem(hand)) {
            return;
        }
        BlockState blockState = block.getState();
        if (!(blockState instanceof Jukebox)) {
            return;
        }
        ItemStack record = ((Jukebox) blockState).getRecord();
        boolean ejecting = containsItem(record);
        boolean inserting = !ejecting && event.useItemInHand() != Event.Result.DENY && isMusicDisc(hand);
        if (ejecting || inserting) {
            ItemStack beforeSnapshot = ejecting ? record.clone() : new ItemStack(Material.AIR);
            scheduleJukeboxTransactionLog(player.getName(), world, blockState, type, beforeSnapshot);
        }
    }

    private static boolean isMusicDisc(ItemStack hand) {
        return containsItem(hand) && hand.getType().name().startsWith("MUSIC_DISC_");
    }

    private static void scheduleJukeboxTransactionLog(String user, World world, BlockState blockState, Material type, ItemStack beforeSnapshot) {
        Config config = Config.getConfig(world);
        Location location = blockState.getLocation();
        String beforeBlockData = blockState.getBlockData().getAsString();
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> {
            BlockState afterState = location.getBlock().getState();
            if (!(afterState instanceof Jukebox)) {
                return;
            }
            ItemStack afterRecord = ((Jukebox) afterState).getRecord();
            ItemStack afterSnapshot = containsItem(afterRecord) ? afterRecord.clone() : new ItemStack(Material.AIR);
            if (ItemUtils.compareContainers(new ItemStack[] { beforeSnapshot }, new ItemStack[] { afterSnapshot })) {
                return;
            }
            boolean didEject = beforeSnapshot.getType() != Material.AIR && afterSnapshot.getType() == Material.AIR;
            if (config.PLAYER_INTERACTIONS && FarmControlEngine.active().shouldLogPlayerInteraction(
                    world, location.getBlockX(), location.getBlockY(), location.getBlockZ(), user, type)) {
                Queue.queuePlayerInteraction(user, location, type, beforeBlockData);
            }
            if (config.CONTAINER_TRANSACTIONS) {
                PlayerInteractEntityListener.queueContainerSpecifiedItems(user, Material.JUKEBOX,
                        new Object[] { new ItemStack[] { beforeSnapshot }, new ItemStack[] { afterSnapshot } }, location, didEject);
            }
        }, location, 1);
    }

    private static void handleLecternInteract(PlayerInteractEvent event, Player player, Block block, World world) {
        if (!Config.getConfig(world).CONTAINER_TRANSACTIONS || event.useItemInHand() == Event.Result.DENY) {
            return;
        }
        BlockState blockState = block.getState();
        if (!(blockState instanceof InventoryHolder)) {
            return;
        }
        InventoryHolder inventoryHolder = (InventoryHolder) blockState;
        ItemStack[] oldContents = ItemUtils.getContainerState(inventoryHolder.getInventory().getContents());
        ItemStack handItem = getHandItem(player, event.getHand());
        if (!containsLecternBook(oldContents) && isLecternBook(handItem)) {
            logLecternBookPlacement(player, block, oldContents);
        }
    }

    private static boolean handleChiseledBookshelfInteract(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        BlockState blockState = block.getState();
        if (!(blockState instanceof BlockInventoryHolder)) {
            return true;
        }
        ItemStack book = BukkitAdapter.ADAPTER.getChiseledBookshelfBook(blockState, event);
        if (book == null) {
            // fallback if unable to determine bookshelf slot
            InventoryChangeListener.inventoryTransaction(player.getName(), blockState.getLocation(), null);
            return true;
        }
        ItemStack oldItemState = book.clone();
        ItemStack newItemState = new ItemStack(Material.AIR);
        if (book.getType() == Material.AIR) {
            ItemStack handItem = getHandItem(player, event.getHand());
            if (!containsItem(handItem) || !BukkitAdapter.ADAPTER.isBookshelfBook(handItem.getType())) {
                return false;
            }
            oldItemState = new ItemStack(Material.AIR);
            newItemState = handItem.clone();
        }
        if (!oldItemState.equals(newItemState)) {
            if (Config.getConfig(world).PLAYER_INTERACTIONS && FarmControlEngine.active().shouldLogPlayerInteraction(
                    world, blockState.getX(), blockState.getY(), blockState.getZ(), player.getName(), type)) {
                Queue.queuePlayerInteraction(player.getName(), blockState.getLocation(), type, blockState.getBlockData().getAsString());
            }
            InventoryChangeListener.inventoryTransaction(player.getName(), blockState.getLocation(), null);
        }
        return true;
    }

    private static void handleShelfInteract(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        List<Location> shelves = BukkitAdapter.ADAPTER.getShelfInteractionLocations(block, event.getBlockFace());
        if (!shelves.isEmpty() && event.getHand() == EquipmentSlot.HAND && Config.getConfig(world).PLAYER_INTERACTIONS
                && FarmControlEngine.active().shouldLogPlayerInteraction(world, block.getX(), block.getY(), block.getZ(), player.getName(), type)) {
            Queue.queuePlayerInteraction(player.getName(), block.getLocation(), type, block.getBlockData().getAsString());
        }
        for (Location location : shelves) {
            InventoryChangeListener.inventoryTransaction(player.getName(), location, null);
        }
    }

    private static void handleCakeInteract(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        if (!tryLogCandleCakePlacement(event, player, block, world, type)) {
            Config config = Config.getConfig(world);
            if (config.BLOCK_BREAK || config.BLOCK_PLACE) {
                FoodLevelChangeListener.recordCakeUse(player, block.getState());
            }
        }
    }

    private static boolean tryLogCandleCakePlacement(PlayerInteractEvent event, Player player, Block block, World world, Material type) {
        if (type != Material.CAKE || event.useItemInHand() == Event.Result.DENY) {
            return false;
        }
        ItemStack hand = getHandItem(player, event.getHand());
        if (!containsItem(hand) || !BlockGroup.CANDLES.contains(hand.getType())) {
            return false;
        }
        BlockState before = block.getState();
        Material expected = Material.getMaterial(hand.getType().name() + "_CAKE");
        if (expected == null || !(before.getBlockData() instanceof Cake) || ((Cake) before.getBlockData()).getBites() != 0) {
            return false;
        }
        if (Config.getConfig(world).BLOCK_PLACE) {
            String user = player.getName();
            Scheduler.runTask(CoreProtect.getInstance(), () -> {
                BlockState after = block.getState();
                if (after.getType() == expected) {
                    Queue.queueBlockPlace(user, before, type, before, expected, -1, 0, after.getBlockData().getAsString());
                }
            }, before.getLocation());
        }
        return true;
    }

    private static void handleRightClickItem(PlayerInteractEvent event, Player player, Block block, World world) {
        ItemStack handItem = getHandItem(player, event.getHand());
        if (!containsItem(handItem) || !ENTITY_LAUNCH_ITEMS.contains(handItem.getType())) {
            return;
        }
        if (handItem.getType().equals(Material.END_CRYSTAL)) {
            handleEndCrystalPlacement(player, block, world);
        }
        else {
            recordEntityBlockMapper(event, player, block, world, handItem);
        }
    }

    private static void handleEndCrystalPlacement(Player player, Block block, World world) {
        if (block == null || !Config.getConfig(world).BLOCK_PLACE) {
            return;
        }
        Material blockType = block.getType();
        if (!blockType.equals(Material.OBSIDIAN) && !blockType.equals(Material.BEDROCK)) {
            return;
        }
        Location crystalLocation = block.getLocation().clone();
        crystalLocation.setY(crystalLocation.getY() + 1);
        if (findEnderCrystalAt(crystalLocation) != null) {
            return;
        }
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            try {
                EnderCrystal enderCrystal = findEnderCrystalAt(crystalLocation);
                if (enderCrystal != null) {
                    int showingBottom = enderCrystal.isShowingBottom() ? 1 : 0;
                    Block targetBlock = crystalLocation.getBlock();
                    Queue.queueBlockPlace(player.getName(), targetBlock.getState(), targetBlock.getType(), targetBlock.getState(), Material.END_CRYSTAL, showingBottom, 1, null);
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }, crystalLocation);
    }

    private static EnderCrystal findEnderCrystalAt(Location location) {
        int blockX = location.getBlockX();
        int blockY = location.getBlockY();
        int blockZ = location.getBlockZ();
        for (Entity entity : location.getChunk().getEntities()) {
            if (entity instanceof EnderCrystal && isAtBlockCoords(entity.getLocation(), blockX, blockY, blockZ)) {
                return (EnderCrystal) entity;
            }
        }
        return null;
    }

    private static boolean isAtBlockCoords(Location loc, int blockX, int blockY, int blockZ) {
        return loc.getBlockX() == blockX && loc.getBlockY() == blockY && loc.getBlockZ() == blockZ;
    }

    private static void recordEntityBlockMapper(PlayerInteractEvent event, Player player, Block block, World world, ItemStack handItem) {
        Material itemType = handItem.getType();
        if (itemType == Material.ARMOR_STAND && block == null) {
            return;
        }
        Location relativeBlockLocation = player.getLocation().clone();
        relativeBlockLocation.setY(relativeBlockLocation.getY() + 1);
        Location blockLocation = relativeBlockLocation.clone();
        blockLocation.setY(blockLocation.getY() + 1);

        if (block != null && (itemType == Material.ARMOR_STAND || itemType == Material.FIREWORK_ROCKET)) {
            Block relativeBlock = block.getRelative(event.getBlockFace());
            relativeBlockLocation = relativeBlock.getLocation();
            blockLocation = block.getLocation();
        }

        String relativeBlockKey = world.getName() + "-" + relativeBlockLocation.getBlockX() + "-" + relativeBlockLocation.getBlockY() + "-" + relativeBlockLocation.getBlockZ();
        String blockKey = world.getName() + "-" + blockLocation.getBlockX() + "-" + blockLocation.getBlockY() + "-" + blockLocation.getBlockZ();
        Object[] keys = new Object[] { System.currentTimeMillis(), relativeBlockKey, blockKey, handItem.clone(), world.getUID() };
        ConfigHandler.entityBlockMapper.put(player.getName(), keys);
    }

    private static void handlePhysicalInteract(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.TURTLE_EGG) {
            return;
        }
        Config config = Config.getConfig(block.getWorld());
        if (!config.BLOCK_BREAK && !config.BLOCK_PLACE) {
            return;
        }
        BlockState before = block.getState();
        if (!(before.getBlockData() instanceof TurtleEgg)) {
            return;
        }
        int eggs = ((TurtleEgg) before.getBlockData()).getEggs();
        String user = event.getPlayer().getName();
        scheduleTurtleEggTrampleLog(user, block, before, eggs, config);
    }

    private static void scheduleTurtleEggTrampleLog(String user, Block block, BlockState before, int eggs, Config config) {
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = block.getState();
            BlockData afterData = after.getBlockData();
            boolean removedLast = eggs == 1 && BlockUtils.isAir(after.getType());
            boolean lostOne = afterData instanceof TurtleEgg && ((TurtleEgg) afterData).getEggs() == eggs - 1;
            if (removedLast || lostOne) {
                if (config.BLOCK_BREAK) {
                    Queue.queueBlockBreak(user, before, Material.TURTLE_EGG, before.getBlockData().getAsString(), 0);
                }
                if (config.BLOCK_PLACE && lostOne) {
                    Queue.queueBlockPlace(user, after, after.getType(), null, null, -1, 0, afterData.getAsString());
                }
            }
        }, before.getLocation());
    }
}
