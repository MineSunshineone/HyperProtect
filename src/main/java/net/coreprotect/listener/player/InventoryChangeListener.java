package net.coreprotect.listener.player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Hopper;
import org.bukkit.entity.ChestedHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.consumer.ContainerSnapshots;
import net.coreprotect.database.logger.ContainerLogger;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.listener.entity.EntityDeathListener;
import net.coreprotect.utility.HorseContainerUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.Validate;
import us.lynuxcraft.deadsilenceiv.advancedchests.AdvancedChestsAPI;
import us.lynuxcraft.deadsilenceiv.advancedchests.chest.AdvancedChest;

public final class InventoryChangeListener implements Listener {

    private static final Map<UUID, PendingEntityContainerTransaction> pendingEntityTransactions = new HashMap<>();

    public static void wireCoalescerSinks() {
        wireCoalescerSinks(MachineContainerCoalescer.active());
    }

    public static void wireCoalescerSinks(MachineContainerCoalescer coalescer) {
        coalescer.setSinks(
                InventoryChangeListener::queueContainerTransaction,
                Queue::queueEntityContainerTransaction);
    }

    public static boolean inventoryTransaction(String user, Location location, ItemStack[] inventoryData) {
        if (location != null) {
            return inventoryTransaction(user, location.getBlock().getState(), inventoryData);
        }
        return false;
    }

    public static boolean inventoryTransaction(String user, BlockState blockState, ItemStack[] inventoryData) {
        return inventoryTransaction(user, blockState, inventoryData, null);
    }

    public static boolean inventoryTransaction(String user, BlockState blockState, ItemStack[] inventoryData, ItemStack extraAdded) {
        if (user != null && blockState != null) {
            if (user.length() > 0) {
                Material type = blockState.getType();

                if (BlockGroup.CONTAINERS.contains(type) && blockState instanceof InventoryHolder) {
                    InventoryHolder inventoryHolder = (InventoryHolder) blockState;
                    return onInventoryInteract(user, inventoryHolder.getInventory(), inventoryData, null, blockState.getLocation(), false, extraAdded);
                }
            }
        }
        return false;
    }

    public static void queueContainerSnapshots(String user, Location location, Material type, ItemStack[] before, ItemStack[] after) {
        if (user == null || user.isEmpty() || location == null || location.getWorld() == null || type == null || before == null || after == null
                || !Config.getConfig(location.getWorld()).CONTAINER_TRANSACTIONS || ItemUtils.compareContainers(before, after)) {
            return;
        }

        Location capturedLocation = location.clone();
        ItemStack[] capturedBefore = ItemUtils.getContainerState(before);
        ItemStack[] capturedAfter = ItemUtils.getContainerState(after);
        if (type != Material.ENDER_CHEST) {
            HopperPullListener.flushPendingPull(capturedLocation, capturedBefore);
        }
        publishCapturedContainer(user, capturedLocation, type, capturedBefore, capturedAfter);
    }

    static void publishCapturedContainer(String user, Location location, Material type, ItemStack[] before, ItemStack[] after) {
        publishCapturedContainer(user, location, type, before, after, null);
    }

    static void publishCapturedContainer(String user, Location location, Material type, ItemStack[] before, ItemStack[] after, Player owner) {
        if (after == null) {
            return;
        }
        if (ItemUtils.compareContainers(before, after)) {
            if (("#dispenser".equals(user) || "#dropper".equals(user)) && Config.getConfig(location.getWorld()).DUPLICATE_SUPPRESSION) {
                ContainerLogger.recordDispenserUnchanged(location);
            }
            return;
        }
        ContainerTransactionDispatcher.submit(user, type, location, () -> ContainerTransactionDispatcher.queueSnapshot(user, type, location, before, after, owner));
    }

    public static void queueContainerBreak(String user, Location location, Material type, ItemStack[] contents) {
        if (user == null || user.isEmpty() || location == null || location.getWorld() == null || type == null || contents == null) {
            return;
        }

        Location capturedLocation = location.clone();
        Location boundaryLocation = getCanonicalContainerLocation(location);
        ItemStack[] capturedContents = ItemUtils.getContainerState(contents);
        String transactionId = HopperTransactionUtils.getTransactionId(boundaryLocation);
        ContainerCapture.finishAt(boundaryLocation);
        HopperPullListener.flushPendingPull(boundaryLocation);
        ContainerTransactionDispatcher.submitBoundary(boundaryLocation, () -> HopperTransactionUtils.synchronizeTransaction(transactionId, () -> {
            Queue.queueContainerBreak(user, capturedLocation, type, capturedContents);
        }));
    }

    public static void flushPendingContainer(Location location, ItemStack[] contents) {
        if (location == null || location.getWorld() == null || contents == null) {
            return;
        }

        Location canonical = getCanonicalContainerLocation(location);
        ContainerCapture.finishAt(canonical);
        HopperPullListener.flushPendingPull(canonical, ItemUtils.getContainerState(contents));
        ContainerTransactionDispatcher.submitBoundary(canonical, null);
    }

    public static void flushPendingContainer(Inventory inventory, Location location) {
        if (inventory == null || location == null || location.getWorld() == null) {
            return;
        }

        Location inventoryLocation = inventory.getLocation();
        if (inventoryLocation == null) {
            inventoryLocation = CraftEngineBridge.resolveContainerLocation(inventory);
        }
        Location canonical = inventoryLocation == null ? location : inventoryLocation;
        ContainerCapture.finishAt(canonical);
        HopperPullListener.flushPendingPull(canonical, inventory);
        ContainerTransactionDispatcher.submitBoundary(canonical, null);
    }

    public static int flushPendingTransactionsForShutdown() {
        ContainerCapture.finishForShutdown();
        int incomplete = flushPendingEntityTransactionsForShutdown(ConfigHandler.isFolia);
        HopperPullListener.flushPendingPullsForShutdown();
        MachineContainerCoalescer.active().flushAll();
        ContainerTransactionDispatcher.drainForShutdown();
        // Flush once more in case any in-flight dispatcher task populated a coalescer bucket before drain completed
        MachineContainerCoalescer.active().flushAll();
        return incomplete;
    }

    static int flushPendingEntityTransactionsForShutdown(boolean regionThreaded) {
        Map<UUID, PendingEntityContainerTransaction> pending;
        synchronized (pendingEntityTransactions) {
            // Claim the pending work once; a previously scheduled tick must not log it again.
            pending = new HashMap<>(pendingEntityTransactions);
            pendingEntityTransactions.clear();
        }
        int incomplete = 0;
        for (var entry : pending.entrySet()) {
            PendingEntityContainerTransaction transaction = entry.getValue();
            Entity entity = transaction.entity;
            try {
                // onDisable cannot depend on another region ticking again. The captured before-image
                // alone isn't a transaction, so never guess its delta or read a foreign inventory.
                if (regionThreaded && !org.bukkit.Bukkit.isOwnedByCurrentRegion(entity)) {
                    incomplete++;
                    continue;
                }
                MachineContainerCoalescer.active().flushEntity(entry.getKey());
                Inventory inventory = ((InventoryHolder) entity).getInventory();
                transaction.log(entity, HorseContainerUtils.getContents(entity, inventory.getContents()));
            }
            catch (Exception e) {
                incomplete++;
                ErrorReporter.report(e);
            }
        }
        return incomplete;
    }

    public static void flushCapturedContainerTransactions(Location location) {
        if (location != null && location.getWorld() != null) {
            ContainerTransactionDispatcher.flushContainerBatch(location);
        }
    }

    static boolean onInventoryInteract(String user, final Inventory inventory, ItemStack[] inventoryData, Material containerType, Location location, boolean aSync) {
        return onInventoryInteract(user, inventory, inventoryData, containerType, location, aSync, null);
    }

    static boolean onInventoryInteract(String user, final Inventory inventory, ItemStack[] inventoryData, Material containerType, Location location, boolean aSync, ItemStack extraAdded) {
        if (inventory == null || location == null) {
            return false;
        }
        World world = location.getWorld();
        if (!Config.getConfig(world).CONTAINER_TRANSACTIONS) {
            return false;
        }

        ContainerTarget target = aSync
                ? new ContainerTarget(containerType != null ? containerType : Material.CHEST, location)
                : resolveSyncContainerTarget(inventory);
        if (target == null || target.location() == null) {
            return false;
        }

        ItemStack[] capturedState = prepareInteractContainerState(inventory, inventoryData, aSync);
        Location capturedLocation = target.location().clone();
        Material capturedType = target.type();
        if (capturedType != Material.ENDER_CHEST) {
            HopperPullListener.flushPendingPull(capturedLocation, capturedState);
        }
        if (extraAdded != null) {
            return ContainerCapture.begin(user, capturedType, capturedLocation, inventory, capturedState, null, extraAdded);
        }
        return ContainerCapture.begin(user, capturedType, capturedLocation, inventory, capturedState, null);
    }

    private static ContainerTarget resolveSyncContainerTarget(Inventory inventory) {
        InventoryHolder inventoryHolder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        if (inventoryHolder == null) {
            Location advLocation = resolveAdvancedChestLocation(inventory);
            return advLocation != null ? new ContainerTarget(Material.CHEST, advLocation) : null;
        }
        if (inventoryHolder instanceof BlockState state) {
            Material type = state.getType();
            return BlockGroup.CONTAINERS.contains(type) ? new ContainerTarget(type, state.getLocation()) : null;
        }
        if (inventoryHolder instanceof DoubleChest doubleChest) {
            return new ContainerTarget(resolveContainerType(doubleChest), doubleChest.getLocation());
        }
        if (CraftEngineBridge.isVirtualContainer(inventoryHolder)) {
            Location ceLocation = CraftEngineBridge.resolveContainerLocation(inventory);
            return ceLocation != null ? new ContainerTarget(Material.CHEST, ceLocation) : null;
        }
        return null;
    }

    private static Location resolveAdvancedChestLocation(Inventory inventory) {
        if (!CoreProtect.getInstance().isAdvancedChestsEnabled()) {
            return null;
        }
        AdvancedChest<?, ?> advancedChest = AdvancedChestsAPI.getInventoryManager().getAdvancedChest(inventory);
        return advancedChest != null ? advancedChest.getLocation() : null;
    }

    private static ItemStack[] prepareInteractContainerState(Inventory inventory, ItemStack[] inventoryData, boolean aSync) {
        if (inventoryData == null) {
            return ItemUtils.getContainerState(inventory.getContents());
        }
        return aSync ? inventoryData : ItemUtils.getContainerState(inventoryData);
    }

    private record ContainerTarget(Material type, Location location) {
    }

    static void queueContainerTransaction(String user, Location location, Material type, ItemStack[] before, ItemStack[] after) {
        if (before == null || after == null) return;
        String transactionId = HopperTransactionUtils.getTransactionId(user, type, location);
        HopperTransactionUtils.synchronizeTransaction(transactionId, () -> {
            String loggingId = HopperTransactionUtils.getLoggingId(user, type, location);
            ContainerSnapshots baselines = ConfigHandler.oldContainer.get(loggingId);
            boolean first = baselines == null || baselines.isEmpty();
            ItemStack[] oldSnapshot = ItemUtils.getSharedContainerState(before, first ? null : baselines.last());
            ItemStack[] afterSnapshot = ItemUtils.getSharedContainerState(after, oldSnapshot);
            int generation = ConfigHandler.loggingChest.getOrDefault(loggingId, -1) + 1;
            // Consumer processing and discard take this same transaction lock. Publish side data only
            // for accepted records, or a rejected transfer could become the next transfer's baseline.
            if (!Queue.tryQueueContainerTransaction(user, location, type, afterSnapshot, generation)) return;
            if (first) {
                Queue.removeForceContainer(loggingId);
                baselines = new ContainerSnapshots();
                ConfigHandler.oldContainer.put(loggingId, baselines);
            }
            baselines.add(oldSnapshot);
            Queue.addForceContainer(loggingId, afterSnapshot);
            ConfigHandler.loggingChest.put(loggingId, generation);
            if (type != Material.ENDER_CHEST) {
                HopperTransactionUtils.registerSnapshot(transactionId, loggingId, first);
            }
        });
    }

    static Material resolveContainerType(InventoryHolder holder) {
        if (holder instanceof BlockState) {
            Material type = ((BlockState) holder).getType();
            if (type != null) {
                return type;
            }
        }
        else if (holder instanceof DoubleChest) {
            InventoryHolder leftSide = ((DoubleChest) holder).getLeftSide();
            if (leftSide instanceof BlockState) {
                Material type = ((BlockState) leftSide).getType();
                if (type != null) {
                    return type;
                }
            }
        }
        return Material.CHEST;
    }

    static void queueHopperInventoryChange(String user, Location location, ItemStack[] before, ItemStack[] after) {
        queueHopperInventoryChange(user, location, Material.CHEST, before, after);
    }

    static void queueHopperInventoryChange(String user, Location location, Material type, ItemStack[] before, ItemStack[] after) {
        if (Config.getConfig(location.getWorld()).CONTAINER_TRANSACTIONS && !ItemUtils.compareContainers(before, after)) {
            ContainerTransactionDispatcher.queueSnapshot(user, type == null ? Material.CHEST : type, location, before, after);
        }
    }

    static void onInventoryInteractAsync(Player player, Inventory inventory, boolean enderChest) {
        if (inventory == null) {
            return;
        }

        InventoryHolder holder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        Entity entityContainer = getEntityContainer(holder);
        if (entityContainer != null) {
            if (!(entityContainer instanceof ChestedHorse)) {
                captureEntityContainerTransaction(player.getName(), entityContainer, inventory);
            }
            return;
        }

        Location location = resolveAsyncInventoryLocation(inventory);
        if (location == null || !Config.getConfig(location.getWorld()).CONTAINER_TRANSACTIONS) {
            return;
        }

        String user = player.getName();
        if (user == null) {
            return;
        }

        Location inventoryLocation = location.clone();
        ItemStack[] containerState = ItemUtils.getContainerState(inventory.getContents());
        if (!enderChest) {
            HopperPullListener.flushPendingPull(inventoryLocation, containerState);
        }

        Material containerType = enderChest ? Material.ENDER_CHEST : resolveContainerType(holder);
        ContainerCapture.begin(user, containerType, inventoryLocation, inventory, containerState, enderChest ? player : null);
    }

    private static Location resolveAsyncInventoryLocation(Inventory inventory) {
        Location location;
        try {
            location = inventory.getLocation();
        }
        catch (Exception e) {
            return null;
        }

        if (location == null) {
            location = CraftEngineBridge.resolveContainerLocation(inventory);
        }
        if (CoreProtect.getInstance().isAdvancedChestsEnabled()) {
            AdvancedChest<?, ?> chest = AdvancedChestsAPI.getInventoryManager().getAdvancedChest(inventory);
            if (chest != null) {
                location = chest.getLocation();
            }
        }
        return (location != null && location.getWorld() != null) ? location : null;
    }

    public static void flushEntityContainer(Entity entity) {
        if (!(entity instanceof InventoryHolder)) {
            return;
        }
        // Always flush coalesced machine deltas before entity removal/destruction so timestamps stay ordered
        MachineContainerCoalescer.active().flushEntity(entity.getUniqueId());
        synchronized (pendingEntityTransactions) {
            if (!pendingEntityTransactions.containsKey(entity.getUniqueId())) {
                return;
            }
        }

        try {
            flushEntityContainer(entity, ((InventoryHolder) entity).getInventory().getContents());
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    public static void flushEntityContainer(Entity entity, ItemStack[] currentContents) {
        flushEntityContainer(entity, currentContents, null);
    }

    private static void flushEntityContainer(Entity entity, ItemStack[] currentContents, Object scheduleToken) {
        if (entity == null || currentContents == null) {
            return;
        }

        currentContents = HorseContainerUtils.getContents(entity, currentContents);

        PendingEntityContainerTransaction pending;
        synchronized (pendingEntityTransactions) {
            pending = pendingEntityTransactions.get(entity.getUniqueId());
            if (pending == null || scheduleToken != null && pending.scheduleToken != scheduleToken) {
                return;
            }
            pendingEntityTransactions.remove(entity.getUniqueId());
        }

        try {
            pending.log(entity, currentContents);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static void captureEntityContainerTransaction(String user, Entity entity, Inventory inventory) {
        if (!Config.getConfig(entity.getWorld()).CONTAINER_TRANSACTIONS) {
            return;
        }

        ItemStack[] oldContents = HorseContainerUtils.getContents(entity, inventory.getContents());
        PendingEntityContainerTransaction previous = null;
        Object scheduleToken = null;
        synchronized (pendingEntityTransactions) {
            previous = pendingEntityTransactions.get(entity.getUniqueId());
            if (previous != null && previous.user.equals(user) && !(entity instanceof ChestedHorse)) {
                return;
            }
            scheduleToken = previous == null ? new Object() : previous.scheduleToken;
            pendingEntityTransactions.put(entity.getUniqueId(), new PendingEntityContainerTransaction(user, entity, oldContents, scheduleToken));
        }

        if (previous != null) {
            previous.log(entity, oldContents);
        }
        if (previous == null) {
            scheduleEntityContainerFlush(entity, scheduleToken);
        }
    }

    private static void scheduleEntityContainerFlush(Entity entity, Object scheduleToken) {
        UUID uuid = entity.getUniqueId();
        Runnable flush = () -> {
            try {
                if (entity instanceof InventoryHolder) {
                    flushEntityContainer(entity, ((InventoryHolder) entity).getInventory().getContents(), scheduleToken);
                }
            }
            catch (Exception e) {
                discardEntityContainerSchedule(uuid, scheduleToken);
                ErrorReporter.report(e);
            }
        };
        Runnable retired = () -> discardEntityContainerSchedule(uuid, scheduleToken);
        try {
            if (!PaperAdapter.ADAPTER.executeEntityTask(CoreProtect.getInstance(), entity, flush, retired, 1L)) {
                if (ConfigHandler.isFolia) {
                    retired.run();
                }
                else {
                    Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), flush, entity, 1);
                }
            }
        }
        catch (Exception e) {
            retired.run();
            ErrorReporter.report(e);
        }
    }

    private static void discardEntityContainerSchedule(UUID uuid, Object scheduleToken) {
        synchronized (pendingEntityTransactions) {
            PendingEntityContainerTransaction pending = pendingEntityTransactions.get(uuid);
            // Leave a retired callback during disable to the shutdown drain for explicit accounting.
            if (!ConfigHandler.shutdownDrainRunning && pending != null && pending.scheduleToken == scheduleToken) {
                pendingEntityTransactions.remove(uuid);
            }
        }
    }

    private static boolean recordEntityContainerRemoval(Entity entity, ItemStack item, boolean logRemoval) {
        synchronized (pendingEntityTransactions) {
            PendingEntityContainerTransaction pending = pendingEntityTransactions.get(entity.getUniqueId());
            if (pending == null) {
                return false;
            }
            ItemStack removedItem = item.clone();
            pending.removedItems.add(removedItem);
            if (logRemoval) {
                pending.loggedRemovedItems.add(removedItem);
            }
            return true;
        }
    }

    private static void queueEntityContainerDelta(String user, Entity entity, ItemStack[] oldContents, ItemStack[] newContents) {
        queueEntityContainerDelta(user, entity, oldContents, newContents, false);
    }

    private static void queueEntityContainerDelta(String user, Entity entity, ItemStack[] oldContents, ItemStack[] newContents, boolean bypassMachineSwitch) {
        if (!(entity instanceof ChestedHorse) && !isEntityContainer(entity)) {
            return;
        }
        if (oldContents == null || newContents == null || ItemUtils.compareContainers(oldContents, newContents)) {
            return;
        }
        EntityType entityType = entity.getType();
        String containerKey = (entityType == null || entityType == EntityType.UNKNOWN) ? null : entityType.getKey().toString();
        if (ConfigHandler.isBlacklisted(user) || (containerKey != null && ConfigHandler.isFilterBlacklisted(user, containerKey))) {
            return;
        }
        Location currentLocation = entity.getLocation();
        EntitySpawnTracking.checkpoint(entity, currentLocation);
        // Fix B1: route machine entity-container deltas through 45s net-delta coalescing & hot-state governance
        if (MachineContainerCoalescer.isCoalescedMachineActor(user)) {
            if (MachineContainerCoalescer.active().recordEntityDelta(user, entity.getUniqueId(), entityType, currentLocation, oldContents, newContents, bypassMachineSwitch)) {
                return;
            }
        }
        else {
            MachineContainerCoalescer.active().flushEntity(entity.getUniqueId());
        }
        Queue.queueEntityContainerTransaction(user, entity, oldContents, newContents);
    }

    private static Entity getEntityContainer(InventoryHolder holder) {
        if (!(holder instanceof Entity)) {
            return null;
        }

        Entity entity = (Entity) holder;
        return isEntityContainer(entity) ? entity : null;
    }

    public static boolean isEntityContainer(Entity entity) {
        if (!(entity instanceof InventoryHolder)) {
            return false;
        }
        if (EntitySpawnTracking.isPlacedEntity(entity)) {
            return EntitySpawnTracking.isTracked(entity);
        }
        return entity instanceof ChestedHorse && ((ChestedHorse) entity).isCarryingChest();
    }

    private static boolean isSupportedContainer(InventoryHolder holder) {
        return Validate.isContainer(holder) || getEntityContainer(holder) != null || CraftEngineBridge.isVirtualContainer(holder);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onHorseInventoryClose(InventoryCloseEvent event) {
        Inventory inventory = event.getInventory();
        InventoryHolder holder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        if (holder instanceof ChestedHorse) {
            flushEntityContainer((Entity) holder, inventory.getContents());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onHorseDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof ChestedHorse horse) {
            // Flush before damage can kill the animal and empty its inventory into drops.
            flushEntityContainer(horse);
            EntityDeathListener.captureHorseDamage(horse, event);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onHorseInventoryClick(InventoryClickEvent event) {
        if (!event.isCancelled() && event.getAction() != InventoryAction.NOTHING && event.getWhoClicked() instanceof Player) {
            captureHorseTransaction((Player) event.getWhoClicked(), event.getInventory());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onHorseInventoryDrag(InventoryDragEvent event) {
        if (event.isCancelled() || !(event.getWhoClicked() instanceof Player)) {
            return;
        }
        Inventory inventory = event.getInventory();
        Entity entity = getEntityContainer(PaperAdapter.ADAPTER.getHolder(inventory, false));
        if (!(entity instanceof ChestedHorse)) {
            return;
        }
        int viewSize = HorseContainerUtils.getViewSize(inventory);
        for (Integer slot : event.getRawSlots()) {
            if (slot >= 0 && slot < viewSize) {
                captureEntityContainerTransaction(event.getWhoClicked().getName(), entity, inventory);
                return;
            }
        }
    }

    private static void captureHorseTransaction(Player player, Inventory inventory) {
        Entity entity = getEntityContainer(PaperAdapter.ADAPTER.getHolder(inventory, false));
        if (entity instanceof ChestedHorse) {
            captureEntityContainerTransaction(player.getName(), entity, inventory);
        }
    }

    private static final class PendingEntityContainerTransaction {
        private final String user;
        private final Entity entity;
        private final ItemStack[] oldContents;
        private final Object scheduleToken;
        private final List<ItemStack> removedItems = new ArrayList<>();
        private final List<ItemStack> loggedRemovedItems = new ArrayList<>();

        private PendingEntityContainerTransaction(String user, Entity entity, ItemStack[] oldContents, Object scheduleToken) {
            this.user = user;
            this.entity = entity;
            this.oldContents = ItemUtils.getContainerState(oldContents);
            this.scheduleToken = scheduleToken;
        }

        private void log(Entity entity, ItemStack[] contents) {
            ItemStack[] beforeRemovals = contents;
            if (!removedItems.isEmpty()) {
                beforeRemovals = new ItemStack[contents.length + removedItems.size()];
                System.arraycopy(contents, 0, beforeRemovals, 0, contents.length);
                for (int i = 0; i < removedItems.size(); i++) {
                    beforeRemovals[contents.length + i] = removedItems.get(i).clone();
                }
            }
            queueEntityContainerDelta(user, entity, oldContents, beforeRemovals);
            if (!loggedRemovedItems.isEmpty()) {
                queueEntityContainerDelta("#hopper", entity, loggedRemovedItems.toArray(new ItemStack[0]), new ItemStack[0]);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    protected void onInventoryClick(InventoryClickEvent event) {
        InventoryAction inventoryAction = event.getAction();
        if (inventoryAction == InventoryAction.NOTHING) {
            return;
        }

        Inventory inventory = resolveClickedInventory(event, inventoryAction);
        if (inventory == null || !(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        InventoryHolder inventoryHolder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        boolean enderChest = inventory.equals(player.getEnderChest());
        boolean advancedChest = isAdvancedChest(inventory);
        if (!isSupportedContainer(inventoryHolder) && !enderChest && !advancedChest) {
            return;
        }
        if (advancedChest && event.getSlot() > inventory.getSize() - 10) {
            return;
        }
        onInventoryInteractAsync(player, event.getInventory(), enderChest);
    }

    private static Inventory resolveClickedInventory(InventoryClickEvent event, InventoryAction action) {
        if (action == InventoryAction.MOVE_TO_OTHER_INVENTORY
                || action == InventoryAction.COLLECT_TO_CURSOR
                || action == InventoryAction.UNKNOWN) {
            return event.getInventory();
        }
        try {
            try {
                return event.getView().getInventory(event.getRawSlot());
            }
            catch (IncompatibleClassChangeError e) {
                return event.getClickedInventory();
            }
        }
        catch (Exception e) {
            return null;
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    protected void onInventoryDragEvent(InventoryDragEvent event) {
        Inventory inventory = event.getInventory();
        if (inventory == null) {
            return;
        }
        int topSize = inventory.getSize();
        if (event.getRawSlots().stream().noneMatch(slot -> slot >= 0 && slot < topSize)) {
            return;
        }
        HumanEntity viewer = event.getWhoClicked();
        if (!(viewer instanceof Player)) {
            return;
        }

        Player player = (Player) viewer;
        InventoryHolder inventoryHolder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        boolean enderChest = inventory.equals(player.getEnderChest());
        if (!enderChest && inventoryHolder != null && inventoryHolder.equals(player)) {
            return;
        }

        if (isSupportedContainer(inventoryHolder) || enderChest || isAdvancedChest(inventory)) {
            onInventoryInteractAsync(player, inventory, enderChest);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onInventoryClose(InventoryCloseEvent event) {
        HumanEntity viewer = event.getPlayer();
        if (viewer instanceof Player) {
            ContainerCapture.finishEnderChest((Player) viewer, event.getInventory());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onPlayerQuit(PlayerQuitEvent event) {
        ContainerCapture.finishEnderChest(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onInventoryMoveItemEvent(InventoryMoveItemEvent event) {
        if (event.isCancelled()) {
            return;
        }

        MoveParticipants participants = resolveMoveParticipants(event);
        if (participants == null) {
            return;
        }

        Location location = participants.sourceLocation();
        Config sourceWorldConfig = Config.getConfig(location.getWorld());
        boolean hopperTransactions = sourceWorldConfig.HOPPER_TRANSACTIONS;
        if (!hopperTransactions && !sourceWorldConfig.CONTAINER_TRANSACTIONS) {
            return;
        }

        InventoryHolder sourceHolder = participants.sourceHolder();
        InventoryHolder destinationHolder = participants.destinationHolder();
        Entity sourceEntity = getEntityContainer(sourceHolder);
        Entity destinationEntity = getEntityContainer(destinationHolder);
        String actor = transferActor(event, sourceHolder);
        if (sourceEntity != null || destinationEntity != null) {
            processEntityInventoryMove(location, sourceHolder, destinationHolder, sourceEntity, destinationEntity, event.getItem(), hopperTransactions, actor);
            return;
        }

        dispatchBlockInventoryMove(event, location, sourceHolder, destinationHolder, actor, hopperTransactions);
    }

    private static MoveParticipants resolveMoveParticipants(InventoryMoveItemEvent event) {
        Inventory sourceInventory = event.getSource();
        if (sourceInventory == null) {
            return null;
        }
        InventoryHolder sourceHolder = PaperAdapter.ADAPTER.getHolder(sourceInventory, false);
        if (sourceHolder == null) {
            return null;
        }
        InventoryHolder destinationHolder = PaperAdapter.ADAPTER.getHolder(event.getDestination(), false);
        if (destinationHolder == null) {
            return null;
        }
        Location location = getInventoryLocation(sourceInventory, sourceHolder);
        if (location == null || location.getWorld() == null) {
            return null;
        }
        return new MoveParticipants(sourceHolder, destinationHolder, location);
    }

    private static void dispatchBlockInventoryMove(InventoryMoveItemEvent event, Location location,
            InventoryHolder sourceHolder, InventoryHolder destinationHolder, String actor, boolean hopperTransactions) {
        boolean sourceIsContainer = isBlockOrVirtualContainer(sourceHolder);
        boolean destIsContainer = isBlockOrVirtualContainer(destinationHolder);
        if ("#crafter".equals(actor) && destIsContainer) {
            // Even with logging disabled, reconcile the destination's open transaction.
            // Never subtract the recipe result from the crafter's ingredient inventory.
            HopperPushListener.processHopperPush(location, actor, sourceHolder, destinationHolder, event.getItem());
            return;
        }

        if (!hopperTransactions || (Validate.isHopper(sourceHolder) && Validate.isHopper(destinationHolder))) {
            recordUnloggedInventoryMove(location, sourceHolder, event.getDestination(), destinationHolder, event.getItem());
            return;
        }

        routeLoggedBlockInventoryMove(event, location, sourceHolder, destinationHolder, actor, sourceIsContainer, destIsContainer);
    }

    private static void routeLoggedBlockInventoryMove(InventoryMoveItemEvent event, Location location,
            InventoryHolder sourceHolder, InventoryHolder destinationHolder, String actor,
            boolean sourceIsContainer, boolean destIsContainer) {
        if (Validate.isHopper(destinationHolder) && sourceIsContainer && !"#dropper".equals(actor)) {
            HopperPullListener.processHopperPull(location, "#hopper", sourceHolder, destinationHolder, event.getItem());
        }
        else if (Validate.isHopper(sourceHolder) && destIsContainer) {
            HopperPushListener.processHopperPush(location, "#hopper", sourceHolder, destinationHolder, event.getItem());
        }
        else if (Validate.isDropper(sourceHolder) && destIsContainer) {
            HopperPullListener.processHopperPull(location, "#dropper", sourceHolder, destinationHolder, event.getItem());
            HopperPushListener.processHopperPush(location, "#dropper", sourceHolder, destinationHolder, event.getItem());
        }
    }

    private static boolean isBlockOrVirtualContainer(InventoryHolder holder) {
        return Validate.isContainer(holder) || CraftEngineBridge.isVirtualContainer(holder);
    }

    private record MoveParticipants(InventoryHolder sourceHolder, InventoryHolder destinationHolder, Location sourceLocation) {
    }

    static String transferActor(InventoryMoveItemEvent event, InventoryHolder source) {
        // Pulling ingredients out of a crafter/dropper does not make that block the initiator.
        if (event.getInitiator() == event.getSource()) {
            if (source instanceof org.bukkit.block.Crafter) return "#crafter";
            if (Validate.isDropper(source)) return "#dropper";
        }
        return "#hopper";
    }

    private static void recordUnloggedInventoryMove(Location sourceLocation, InventoryHolder sourceHolder, Inventory destination,
            InventoryHolder destinationHolder, ItemStack item) {
        if (!HopperTransactionUtils.hasAnyTransaction()) {
            return;
        }
        if ((!Validate.isContainer(sourceHolder) && !CraftEngineBridge.isVirtualContainer(sourceHolder))
                || (!Validate.isContainer(destinationHolder) && !CraftEngineBridge.isVirtualContainer(destinationHolder))
                || item == null || item.getAmount() <= 0
                || item.getType() == Material.AIR) {
            return;
        }
        Location destinationLocation = getInventoryLocation(destination, destinationHolder);
        if (destinationLocation == null || destinationLocation.getWorld() == null) {
            return;
        }
        String sourceId = HopperTransactionUtils.getTransactionId(sourceLocation);
        String destinationId = HopperTransactionUtils.getTransactionId(destinationLocation);
        if (!HopperTransactionUtils.hasTransaction(sourceId) && !HopperTransactionUtils.hasTransaction(destinationId)) {
            return;
        }
        ItemStack[] before = ItemUtils.getContainerState(destination.getContents());
        ItemStack[] after = addPickedItem(before, item, destination.getMaxStackSize());
        if (after != null) {
            ItemStack transferred = item.clone();
            transferred.setAmount(inventorySize(after) - inventorySize(before));
            HopperTransactionUtils.recordItemRemoved(sourceId, transferred);
            HopperTransactionUtils.recordItemAdded(destinationId, transferred);
        }
    }

    private static int inventorySize(ItemStack[] contents) {
        int amount = 0;
        for (ItemStack item : contents) {
            if (item != null && item.getType() != Material.AIR) {
                amount += Math.max(0, item.getAmount());
            }
        }
        return amount;
    }

    private static void processEntityInventoryMove(Location sourceLocation, InventoryHolder sourceHolder, InventoryHolder destinationHolder, Entity sourceEntity, Entity destinationEntity, ItemStack movedItem, boolean hopperTransactions, String user) {
        if (!isNonEmptyItem(movedItem)) {
            return;
        }

        Inventory destinationInventory = destinationHolder.getInventory();
        Location destinationLocation = getInventoryLocation(destinationInventory, destinationHolder);
        if (destinationLocation == null || destinationLocation.getWorld() == null) {
            return;
        }

        ItemStack moved = movedItem.clone();
        ItemStack[] destinationBefore = ItemUtils.getContainerState(destinationInventory.getContents());
        ItemStack[] destinationAfter = addPickedItem(destinationBefore, moved, destinationInventory.getMaxStackSize());
        if (destinationAfter == null) {
            return;
        }

        moved.setAmount(inventorySize(destinationAfter) - inventorySize(destinationBefore));
        // Fix B12: check destination world config for destination container logging
        Config destConfig = Config.getConfig(destinationLocation.getWorld());
        boolean logTransfer = HopperPushListener.shouldLogTransfer(user, destConfig, FarmControlConfig.active(), moved);
        boolean sourceRemovalPending = sourceEntity != null && recordEntityContainerRemoval(sourceEntity, moved, logTransfer);
        if (destinationEntity != null && destinationEntity != sourceEntity) {
            flushEntityContainer(destinationEntity, destinationBefore);
        }

        reconcileBlockSourceForEntityMove(sourceLocation, sourceHolder, destinationHolder, sourceEntity, moved, hopperTransactions, user);
        reconcileBlockDestinationForEntityMove(sourceLocation, destinationLocation, sourceHolder, destinationHolder, destinationEntity, moved, hopperTransactions, user);
        if (logTransfer) {
            logEntityMoveDeltas(user, sourceEntity, destinationEntity, sourceRemovalPending, moved, destinationBefore, destinationAfter);
        }
    }

    private static boolean isNonEmptyItem(ItemStack item) {
        return item != null && item.getAmount() > 0 && item.getType() != Material.AIR;
    }

    private static void reconcileBlockSourceForEntityMove(Location sourceLocation, InventoryHolder sourceHolder,
            InventoryHolder destinationHolder, Entity sourceEntity, ItemStack moved, boolean hopperTransactions, String user) {
        // A crafter's output is a recipe result, not an item removed from its ingredient slots.
        if ("#crafter".equals(user) || sourceEntity != null || !isBlockOrVirtualContainer(sourceHolder)) {
            return;
        }
        if (shouldProcessEntityMovePull(sourceHolder, destinationHolder, hopperTransactions)) {
            HopperPullListener.processHopperPull(sourceLocation, user, sourceHolder, destinationHolder, moved);
        }
        else {
            HopperTransactionUtils.recordItemRemoved(HopperTransactionUtils.getTransactionId(sourceLocation), moved);
        }
    }

    private static boolean shouldProcessEntityMovePull(InventoryHolder sourceHolder, InventoryHolder destinationHolder, boolean hopperTransactions) {
        return !hopperTransactions
                || Validate.isDropper(sourceHolder)
                || (Validate.isHopper(destinationHolder) && !Validate.isHopper(sourceHolder));
    }

    private static void reconcileBlockDestinationForEntityMove(Location sourceLocation, Location destinationLocation,
            InventoryHolder sourceHolder, InventoryHolder destinationHolder, Entity destinationEntity,
            ItemStack moved, boolean hopperTransactions, String user) {
        if (destinationEntity != null || !isBlockOrVirtualContainer(destinationHolder)) {
            return;
        }
        if (hopperTransactions && (Validate.isHopper(sourceHolder) || Validate.isDropper(sourceHolder)) && !Validate.isHopper(destinationHolder)) {
            HopperPushListener.processHopperPush(sourceLocation, user, sourceHolder, destinationHolder, moved);
        }
        else {
            HopperTransactionUtils.recordItemAdded(HopperTransactionUtils.getTransactionId(destinationLocation), moved);
        }
    }

    private static void logEntityMoveDeltas(String user, Entity sourceEntity, Entity destinationEntity,
            boolean sourceRemovalPending, ItemStack moved, ItemStack[] destinationBefore, ItemStack[] destinationAfter) {
        if (sourceEntity != null && !sourceRemovalPending) {
            queueEntityContainerDelta(user, sourceEntity, new ItemStack[] { moved }, new ItemStack[0]);
        }
        if (destinationEntity != null) {
            queueEntityContainerDelta(user, destinationEntity, destinationBefore, destinationAfter);
        }
    }

    private static Location getInventoryLocation(Inventory inventory, InventoryHolder holder) {
        Location location = inventory.getLocation();
        if (location == null && holder instanceof Entity) {
            location = ((Entity) holder).getLocation();
        }
        else if (location == null && holder instanceof BlockState) {
            location = ((BlockState) holder).getLocation();
        }
        else if (location == null && holder instanceof DoubleChest) {
            location = ((DoubleChest) holder).getLocation();
        }
        else if (location == null && CraftEngineBridge.isVirtualContainer(holder)) {
            location = CraftEngineBridge.resolveContainerLocation(inventory);
        }
        return location;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onInventoryPickupItem(InventoryPickupItemEvent event) {
        Inventory inventory = event.getInventory();
        if (inventory == null) {
            return;
        }

        InventoryHolder holder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        Entity entityContainer = getEntityContainer(holder);
        if (!isSupportedPickupHopper(holder, entityContainer)) {
            return;
        }

        Location location = getInventoryLocation(inventory, holder);
        if (location == null || location.getWorld() == null) {
            return;
        }
        Config worldConfig = Config.getConfig(location.getWorld());
        if (!worldConfig.CONTAINER_TRANSACTIONS) {
            return;
        }

        Item item = event.getItem();
        ItemStack pickedStack = item != null ? item.getItemStack() : null;
        if (!isNonEmptyItem(pickedStack)) {
            return;
        }

        // Fix B1: enforce hopper-pickup, player-drop preservation, valuable/meta preservation,
        // HOPPER_TRANSACTIONS, and HOPPER_FILTER_META BEFORE cloning container contents!
        String droppedBy = PlayerDropItemListener.getDroppedItemUser(item.getUniqueId());
        if (!shouldLogHopperPickup(worldConfig, FarmControlConfig.active(), droppedBy, pickedStack)) {
            return;
        }

        ItemStack[] oldContents = ItemUtils.getContainerState(inventory.getContents());
        ItemStack[] newContents = addPickedItem(oldContents, pickedStack, inventory.getMaxStackSize());
        if (newContents != null) {
            String user = droppedBy != null ? droppedBy : "#hopper";
            recordHopperPickupTransaction(user, location, entityContainer, oldContents, newContents);
        }
    }

    private static boolean isSupportedPickupHopper(InventoryHolder holder, Entity entityContainer) {
        return holder instanceof Hopper || (entityContainer != null && Validate.isHopper(holder));
    }

    private static void recordHopperPickupTransaction(String user, Location location, Entity entityContainer,
            ItemStack[] oldContents, ItemStack[] newContents) {
        if (entityContainer != null) {
            flushEntityContainer(entityContainer);
            queueEntityContainerDelta(user, entityContainer, oldContents, newContents, true);
            return;
        }
        Location inventoryLocation = location.clone();
        ContainerCapture.finishAt(inventoryLocation);
        if ("#hopper".equals(user)) {
            // Ground pickup already passed shouldLogHopperPickup(); bypass hopper-container-transfer switch
            if (MachineContainerCoalescer.active().recordBlockDelta(user, inventoryLocation, Material.HOPPER, oldContents, newContents, true)) {
                return;
            }
            Queue.queueSpecifiedContainerTransaction(user, inventoryLocation, Material.HOPPER, null, oldContents, newContents);
        }
        else {
            publishCapturedContainer(user, inventoryLocation, Material.HOPPER, oldContents, newContents);
        }
    }

    /**
     * Evaluates B1 hopper-pickup policy:
     * - Real player drops are preserved whenever {@code hopper-pickup-keep-player-drops} is true.
     * - Valuable / metadata-bearing items are preserved whenever {@code hopper-pickup-keep-valuable-meta} is true.
     * - Ownerless ground drops respect {@code hopper-pickup}, {@code HOPPER_TRANSACTIONS}, and {@code HOPPER_FILTER_META}.
     */
    public static boolean shouldLogHopperPickup(Config worldConfig, FarmControlConfig farmConfig, String droppedByPlayer, ItemStack pickedStack) {
        if (worldConfig == null || !worldConfig.CONTAINER_TRANSACTIONS || pickedStack == null) {
            return false;
        }
        FarmControlConfig fc = farmConfig == null ? FarmControlConfig.defaults() : farmConfig;
        if (isPlayerDropper(droppedByPlayer)) {
            return fc.isHopperPickupKeepPlayerDrops() || isStandardHopperPickupEnabled(worldConfig, fc);
        }
        if (fc.isHopperPickupKeepValuableMeta() && fc.isValuableItem(pickedStack)) {
            return true;
        }
        return isStandardHopperPickupEnabled(worldConfig, fc)
                && (!worldConfig.HOPPER_FILTER_META || pickedStack.hasItemMeta());
    }

    private static boolean isPlayerDropper(String droppedByPlayer) {
        return droppedByPlayer != null && !droppedByPlayer.isEmpty() && !droppedByPlayer.startsWith("#");
    }

    private static boolean isStandardHopperPickupEnabled(Config worldConfig, FarmControlConfig fc) {
        return worldConfig.HOPPER_TRANSACTIONS && fc.isHopperPickup();
    }

    private static Location getCanonicalContainerLocation(Location location) {
        try {
            BlockState state = location.getBlock().getState();
            if (state instanceof InventoryHolder) {
                Location inventoryLocation = ((InventoryHolder) state).getInventory().getLocation();
                if (inventoryLocation != null && inventoryLocation.getWorld() != null) {
                    return inventoryLocation.clone();
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return location.clone();
    }

    private static ItemStack[] addPickedItem(ItemStack[] contents, ItemStack itemStack, int inventoryMaxStackSize) {
        if (contents == null || itemStack == null || itemStack.getAmount() <= 0 || itemStack.getType() == Material.AIR) {
            return null;
        }

        ItemStack[] result = contents.clone();
        int amount = itemStack.getAmount();
        long remaining = ItemUtils.insertIntoContainerSnapshot(result, itemStack, amount, inventoryMaxStackSize);
        return remaining == amount ? null : result;
    }

    private static boolean isAdvancedChest(Inventory inventory) {
        return CoreProtect.getInstance().isAdvancedChestsEnabled() && AdvancedChestsAPI.getInventoryManager().getAdvancedChest(inventory) != null;
    }

}
