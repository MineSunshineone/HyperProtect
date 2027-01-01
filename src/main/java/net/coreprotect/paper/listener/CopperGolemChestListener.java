package net.coreprotect.paper.listener;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.GameEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.CopperGolem;
import org.bukkit.entity.Entity;
import org.bukkit.block.BlockFace;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.GenericGameEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import io.papermc.paper.event.entity.EntityEquipmentChangedEvent;
import io.papermc.paper.event.entity.ItemTransportingEntityValidateTargetEvent;
import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ChestTool;
import net.coreprotect.utility.ItemUtils;

public final class CopperGolemChestListener implements Listener {

    private static final String USERNAME = "#copper_golem";
    private static final long OPEN_INTERACTION_TIMEOUT_MILLIS = 20000L;
    private static final long CLEANUP_INTERVAL_MILLIS = 60000L;
    private static final long EMPTY_COPPER_CHEST_SKIP_TTL_MILLIS = 6000L;
    private static final long RECENT_CLOSE_TTL_MILLIS = 1500L;
    private static final long SAME_TICK_OPEN_COALESCE_MILLIS = 50L;
    private static final long CLOSE_FINALIZE_DELAY_TICKS = 1L;
    private static final int CLOSE_FINALIZE_MAX_ATTEMPTS = 3;
    private static final int CLOSE_FALLBACK_MAX_ATTEMPTS = 2;

    private final CoreProtect plugin;
    private final Map<UUID, OpenInteraction> openInteractions = new ConcurrentHashMap<>();
    private final Map<UUID, TransportTarget> transportTargets = new ConcurrentHashMap<>();
    private final Map<UUID, RecentEmptyCopperChestSkip> recentEmptyCopperChestSkips = new ConcurrentHashMap<>();
    private final Map<TransactionKey, Map<UUID, OpenInteraction>> openInteractionIndexByContainerKey = new ConcurrentHashMap<>();
    private final Map<TransactionKey, Set<UUID>> emptySkipGolemsByContainerKey = new ConcurrentHashMap<>();
    private final Map<GolemContainerKey, Long> recentClosedInteractions = new ConcurrentHashMap<>();
    private final AtomicLong nextCleanupMillis = new AtomicLong();

    public CopperGolemChestListener(CoreProtect plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onValidateTarget(ItemTransportingEntityValidateTargetEvent event) {
        if (event == null || !event.isAllowed() || !(event.getEntity() instanceof CopperGolem)
                || event.getBlock() == null || event.getBlock().getWorld() == null) {
            return;
        }

        Config config = Config.getConfig(event.getBlock().getWorld());
        if (config == null || !config.CONTAINER_TRANSACTIONS || !FarmControlConfig.active().isCopperGolemTransactions()) {
            return;
        }

        long now = System.currentTimeMillis();
        cleanupOpenInteractions(now);
        CopperGolem golem = (CopperGolem) event.getEntity();
        transportTargets.put(golem.getUniqueId(), new TransportTarget(TransactionKey.of(event.getBlock().getLocation()), new WeakReference<>(golem), now));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGenericGameEvent(GenericGameEvent event) {
        if (event == null || PaperAdapter.ADAPTER == null) {
            return;
        }

        GameEvent gameEvent = event.getEvent();
        if (gameEvent != GameEvent.CONTAINER_OPEN && gameEvent != GameEvent.CONTAINER_CLOSE) {
            return;
        }

        // Fix B5: short-circuit early when copper-golem-transactions is disabled
        if (!FarmControlConfig.active().isCopperGolemTransactions()) {
            return;
        }

        Entity entity = event.getEntity();
        if (!shouldInspectContainerGameEvent(gameEvent, entity)) {
            return;
        }

        Location eventLocation = event.getLocation();
        BlockState blockState = resolveEventContainerState(eventLocation);
        if (blockState == null) {
            return;
        }

        Location containerLocation = blockState.getLocation();
        if (containerLocation == null || containerLocation.getWorld() == null) {
            return;
        }

        long now = System.currentTimeMillis();
        cleanupOpenInteractions(now);

        dispatchContainerGameEvent(gameEvent, entity, eventLocation, containerLocation, blockState.getType(), (InventoryHolder) blockState, now);
    }

    private boolean shouldInspectContainerGameEvent(GameEvent gameEvent, Entity entity) {
        if (entity instanceof CopperGolem) {
            return PaperAdapter.ADAPTER.isOwnedByCurrentRegion((CopperGolem) entity);
        }
        if (gameEvent == GameEvent.CONTAINER_OPEN) {
            return entity == null;
        }
        // Hot-path: for CONTAINER_CLOSE without a CopperGolem entity, short-circuit when no golem has open/skip state
        // (preserving CONTAINER_OPEN's findOpeningGolem() lookup when entity == null).
        return !openInteractionIndexByContainerKey.isEmpty() || !emptySkipGolemsByContainerKey.isEmpty();
    }

    private static BlockState resolveEventContainerState(Location eventLocation) {
        if (eventLocation == null || eventLocation.getWorld() == null
                || !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(eventLocation.getWorld(), eventLocation.getBlockX() >> 4, eventLocation.getBlockZ() >> 4)) {
            return null;
        }

        Config config = Config.getConfig(eventLocation.getWorld());
        if (config == null || !config.CONTAINER_TRANSACTIONS) {
            return null;
        }

        Block eventBlock = eventLocation.getBlock();
        if (!isChest(eventBlock.getType()) || !ownsPartnerHalfIfAny(eventBlock)) {
            return null;
        }

        BlockState blockState = PaperAdapter.ADAPTER.getBlockState(eventBlock, false);
        return blockState instanceof InventoryHolder ? blockState : null;
    }

    private void dispatchContainerGameEvent(GameEvent gameEvent, Entity entity, Location eventLocation, Location containerLocation, Material containerType, InventoryHolder inventoryHolder, long now) {
        Inventory inventory = inventoryHolder.getInventory();
        Location canonicalLocation = getCanonicalContainerLocation(containerLocation, inventory);
        TransactionKey containerKey = TransactionKey.of(canonicalLocation);

        if (gameEvent == GameEvent.CONTAINER_OPEN) {
            Entity resolvedEntity = entity != null ? entity : findOpeningGolem(eventLocation, inventory);
            if (resolvedEntity instanceof CopperGolem) {
                handleContainerOpen((CopperGolem) resolvedEntity, canonicalLocation, containerKey, containerType, inventoryHolder, now);
            }
            return;
        }

        if (entity instanceof CopperGolem) {
            handleContainerClose((CopperGolem) entity, canonicalLocation, containerKey, containerType, now);
        }
        else if (entity == null || openInteractionIndexByContainerKey.containsKey(containerKey)) {
            handleContainerCloseWithoutEntity(containerKey, containerType, entity == null, now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        if (event != null && event.getWorld() != null) {
            clearWorld(event.getWorld().getUID());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityEquipmentChanged(EntityEquipmentChangedEvent event) {
        if (event == null || PaperAdapter.ADAPTER == null || !(event.getEntity() instanceof CopperGolem)) {
            return;
        }

        CopperGolem golem = (CopperGolem) event.getEntity();
        if (!PaperAdapter.ADAPTER.isOwnedByCurrentRegion(golem)) {
            return;
        }

        EntityEquipmentChangedEvent.EquipmentChange mainHandChange = extractChangedMainHand(event);
        if (mainHandChange == null) {
            return;
        }

        Location golemLocation = golem.getLocation();
        if (golemLocation == null || !isCopperGolemTrackingEnabled(golemLocation.getWorld())) {
            return;
        }

        long now = System.currentTimeMillis();
        cleanupOpenInteractions(now);
        handleEquipmentChangeForGolem(golem, golemLocation, isCopperChestPickupChange(mainHandChange), now);
    }

    private static EntityEquipmentChangedEvent.EquipmentChange extractChangedMainHand(EntityEquipmentChangedEvent event) {
        Map<EquipmentSlot, EntityEquipmentChangedEvent.EquipmentChange> changes = event.getEquipmentChanges();
        EntityEquipmentChangedEvent.EquipmentChange mainHandChange = changes == null ? null : changes.get(EquipmentSlot.HAND);
        if (mainHandChange == null || Objects.equals(mainHandChange.oldItem(), mainHandChange.newItem())) {
            return null;
        }
        return mainHandChange;
    }

    private static boolean isCopperGolemTrackingEnabled(World world) {
        if (world == null) {
            return false;
        }
        Config config = Config.getConfig(world);
        return config != null && config.CONTAINER_TRANSACTIONS && FarmControlConfig.active().isCopperGolemTransactions();
    }

    private boolean isCopperChestPickupChange(EntityEquipmentChangedEvent.EquipmentChange mainHandChange) {
        ItemStack oldItem = mainHandChange.oldItem();
        ItemStack newItem = mainHandChange.newItem();
        return isEmptyItem(oldItem) && !isEmptyItem(newItem) && newItem.getAmount() <= 16;
    }

    private void handleEquipmentChangeForGolem(CopperGolem golem, Location golemLocation, boolean isCopperPickup, long now) {
        UUID golemId = golem.getUniqueId();
        OpenInteraction interaction = openInteractions.get(golemId);
        ResolvedCopperChestTarget overridingTarget = null;
        if (interaction != null) {
            boolean expiredOrOutOfRange = isInteractionExpiredOrOutOfRange(interaction, golemLocation, now);
            if (!expiredOrOutOfRange && isCopperPickup && isCopperChest(interaction.containerType) && interaction.heldMaterial == null) {
                overridingTarget = resolveOverridingTarget(golemId, golemLocation, interaction, now);
            }
            if (!expiredOrOutOfRange && overridingTarget == null) {
                probeInteractionOnEquipmentChange(golemId, interaction, now);
                return;
            }
            if (openInteractions.remove(golemId, interaction)) {
                unindexInteraction(golemId, interaction);
            }
        }

        if (isCopperPickup) {
            finalizeUntrackedPickupTarget(golem, golemId, golemLocation, overridingTarget, now);
        }
    }

    private static boolean isInteractionExpiredOrOutOfRange(OpenInteraction interaction, Location golemLocation, long now) {
        return now - interaction.openedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS
                || !interaction.bounds.isWithinRange(golemLocation);
    }

    private ResolvedCopperChestTarget resolveOverridingTarget(UUID golemId, Location golemLocation, OpenInteraction interaction, long now) {
        ResolvedCopperChestTarget target = resolveInRangeCopperChestTarget(golemId, golemLocation, now);
        if (target != null && !interaction.bounds.containsKey(target.rawKey) && !interaction.bounds.containsKey(target.canonicalKey)) {
            return target;
        }
        return null;
    }

    private void probeInteractionOnEquipmentChange(UUID golemId, OpenInteraction interaction, long now) {
        if (!isRecentlyClosed(new GolemContainerKey(golemId, interaction.containerKey), now)
                && interaction.probing.compareAndSet(false, true)) {
            scheduleCloseFinalize(golemId, interaction, true, 1);
        }
    }

    private void finalizeUntrackedPickupTarget(CopperGolem golem, UUID golemId, Location golemLocation, ResolvedCopperChestTarget preResolvedTarget, long now) {
        ResolvedCopperChestTarget resolvedTarget = preResolvedTarget != null
                ? preResolvedTarget
                : resolveInRangeCopperChestTarget(golemId, golemLocation, now);
        if (resolvedTarget == null) {
            return;
        }

        GolemContainerKey closedKey = new GolemContainerKey(golemId, resolvedTarget.canonicalKey);
        if (isRecentlyClosed(closedKey, now)) {
            return;
        }

        recentClosedInteractions.put(closedKey, now);
        scheduleUntrackedCopperChestCloseFinalize(new WeakReference<>(golem), resolvedTarget.canonicalLocation.clone(), resolvedTarget.blockType, 1);
    }

    void captureSortBaseline(CopperGolem golem, Inventory inventory, ItemStack heldStack) {
        if (golem == null || inventory == null || isEmptyItem(heldStack) || PaperAdapter.ADAPTER == null
                || !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(golem)) {
            return;
        }

        SortContainerInfo containerInfo = resolveSortContainerInfo(PaperAdapter.ADAPTER.getHolder(inventory, false));
        if (containerInfo == null || !isCopperGolemTrackingEnabled(containerInfo.location().getWorld())) {
            return;
        }

        Location canonicalLocation = getCanonicalContainerLocation(containerInfo.location(), inventory);
        if (canonicalLocation == null || canonicalLocation.getWorld() == null) {
            return;
        }

        ItemStack[] contents = inventory.getContents();
        if (contents == null || !hasSpaceForItem(contents, heldStack)) {
            return;
        }

        long now = System.currentTimeMillis();
        cleanupOpenInteractions(now);
        recordSortBaselineInteraction(golem, inventory, canonicalLocation, containerInfo.type(), contents, heldStack, now);
    }

    private record SortContainerInfo(Location location, Material type) {
    }

    private static SortContainerInfo resolveSortContainerInfo(InventoryHolder holder) {
        Location containerLocation = null;
        Material containerType = null;
        if (holder instanceof BlockState) {
            BlockState state = (BlockState) holder;
            containerLocation = state.getLocation();
            containerType = state.getType();
        }
        else if (holder instanceof DoubleChest) {
            DoubleChest doubleChest = (DoubleChest) holder;
            containerLocation = doubleChest.getLocation();
            BlockState sideState = resolveDoubleChestSideState(doubleChest);
            containerType = sideState != null ? sideState.getType() : Material.CHEST;
            if (containerLocation == null && sideState != null) {
                containerLocation = sideState.getLocation();
            }
        }

        if (containerLocation == null || containerLocation.getWorld() == null || containerType == null
                || !isChest(containerType) || isCopperChest(containerType)) {
            return null;
        }
        return new SortContainerInfo(containerLocation, containerType);
    }

    private static BlockState resolveDoubleChestSideState(DoubleChest doubleChest) {
        if (doubleChest.getLeftSide() instanceof BlockState) {
            return (BlockState) doubleChest.getLeftSide();
        }
        if (doubleChest.getRightSide() instanceof BlockState) {
            return (BlockState) doubleChest.getRightSide();
        }
        return null;
    }

    private void recordSortBaselineInteraction(CopperGolem golem, Inventory inventory, Location canonicalLocation, Material containerType, ItemStack[] contents, ItemStack heldStack, long now) {
        UUID golemId = golem.getUniqueId();
        TransactionKey containerKey = TransactionKey.of(canonicalLocation);
        if (isRecentlyClosed(new GolemContainerKey(golemId, containerKey), now)) {
            return;
        }

        OpenInteraction existing = openInteractions.get(golemId);
        if (existing != null && existing.probing.get() && existing.containerKey.equals(containerKey)) {
            return;
        }

        ItemStack[] baseline = ItemUtils.getContainerState(contents);
        if (baseline == null) {
            return;
        }

        ContainerBounds bounds = ContainerBounds.resolve(canonicalLocation, inventory);
        OpenInteraction interaction = new OpenInteraction(containerKey, canonicalLocation.clone(), bounds, containerType, baseline, HeldItemSnapshot.of(heldStack), now, golem);
        registerOpenInteraction(golemId, interaction);
    }

    private void registerOpenInteraction(UUID golemId, OpenInteraction interaction) {
        OpenInteraction previous = openInteractions.put(golemId, interaction);
        if (previous != null) {
            unindexInteraction(golemId, previous);
        }
        openInteractionIndexByContainerKey.compute(interaction.containerKey, (key, entries) -> {
            Map<UUID, OpenInteraction> open = entries == null ? new ConcurrentHashMap<>() : entries;
            open.put(golemId, interaction);
            return open;
        });
    }

    private CopperGolem findOpeningGolem(Location location, Inventory inventory) {
        if (PaperAdapter.ADAPTER == null || inventory == null || !inventory.getViewers().isEmpty()) {
            return null;
        }

        ContainerBounds bounds = ContainerBounds.resolve(location, inventory);
        CopperGolem openingGolem = null;
        long now = System.currentTimeMillis();
        for (TransportTarget target : transportTargets.values()) {
            if (now - target.selectedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS
                    || !bounds.containsKey(target.containerKey)) {
                continue;
            }
            CopperGolem nearby = getOwnedGolem(target.golem);
            if (nearby == null || !PaperAdapter.ADAPTER.isCopperGolemInteracting(nearby)) {
                continue;
            }
            Location golemLocation = nearby.getLocation();
            if (!bounds.isWithinRange(golemLocation)) {
                continue;
            }
            if (openingGolem != null) {
                return null;
            }
            openingGolem = nearby;
        }
        return openingGolem;
    }

    static Location getCanonicalContainerLocation(Location containerLocation, Inventory inventory) {
        if (PaperAdapter.ADAPTER == null || containerLocation == null || containerLocation.getWorld() == null || inventory == null) {
            return containerLocation;
        }

        InventoryHolder holder = PaperAdapter.ADAPTER.getHolder(inventory, false);
        if (!(holder instanceof DoubleChest)) {
            return containerLocation;
        }

        Location doubleChestLocation = ((DoubleChest) holder).getLocation();
        if (doubleChestLocation == null) {
            return containerLocation;
        }

        Location canonical = new Location(containerLocation.getWorld(), doubleChestLocation.getBlockX(), doubleChestLocation.getBlockY(), doubleChestLocation.getBlockZ());
        if (canonical.getWorld() == null) {
            return containerLocation;
        }

        return canonical;
    }

    private static boolean isChest(Material material) {
        return isCopperChest(material) || material == Material.CHEST || material == Material.TRAPPED_CHEST;
    }

    private static boolean isCompatibleContainerType(Material expected, Material actual) {
        if (expected == actual) {
            return true;
        }
        return isCopperChest(expected) && isCopperChest(actual);
    }

    private ResolvedCopperChestTarget resolveInRangeCopperChestTarget(UUID golemId, Location golemLocation, long now) {
        TransportTarget target = transportTargets.get(golemId);
        if (target == null || now - target.selectedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS
                || !isGolemWithinCoarseRange(golemLocation, target.containerKey)) {
            return null;
        }

        World targetWorld = golemLocation.getWorld();
        if (targetWorld == null || !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(targetWorld, target.containerKey.x >> 4, target.containerKey.z >> 4)) {
            return null;
        }

        Block block = targetWorld.getBlockAt(target.containerKey.x, target.containerKey.y, target.containerKey.z);
        if (!isCopperChest(block.getType()) || !ownsPartnerHalfIfAny(block)) {
            return null;
        }

        BlockState blockState = PaperAdapter.ADAPTER.getBlockState(block, false);
        if (!(blockState instanceof InventoryHolder) || !isCopperChest(blockState.getType())) {
            return null;
        }

        Inventory inventory = ((InventoryHolder) blockState).getInventory();
        Location canonicalLocation = getCanonicalContainerLocation(blockState.getLocation(), inventory);
        if (canonicalLocation == null || canonicalLocation.getWorld() == null) {
            return null;
        }

        ContainerBounds bounds = ContainerBounds.resolve(canonicalLocation, inventory);
        if (!bounds.isWithinRange(golemLocation)) {
            return null;
        }

        return new ResolvedCopperChestTarget(target.containerKey, TransactionKey.of(canonicalLocation), canonicalLocation, blockState.getType());
    }

    private static boolean isGolemWithinCoarseRange(Location golemLocation, TransactionKey key) {
        if (golemLocation == null || golemLocation.getWorld() == null || key == null) {
            return false;
        }
        return Objects.equals(golemLocation.getWorld().getUID(), key.worldId)
                && Math.abs(golemLocation.getX() - key.x) <= 4
                && Math.abs(golemLocation.getY() - key.y) <= 2
                && Math.abs(golemLocation.getZ() - key.z) <= 4;
    }

    private static boolean ownsPartnerHalfIfAny(Block block) {
        if (block == null || block.getWorld() == null || PaperAdapter.ADAPTER == null) {
            return true;
        }
        try {
            BlockFace partnerFace = ChestTool.resolveDoubleChestPartnerFace(block.getBlockData());
            if (partnerFace != null) {
                int partnerChunkX = (block.getX() + partnerFace.getModX()) >> 4;
                int partnerChunkZ = (block.getZ() + partnerFace.getModZ()) >> 4;
                return PaperAdapter.ADAPTER.isOwnedByCurrentRegion(block.getWorld(), partnerChunkX, partnerChunkZ);
            }
        }
        catch (Throwable ignored) {
        }
        return true;
    }

    private boolean hasMatchingHeldItem(CopperGolem golem, OpenInteraction interaction) {
        HeldItemSnapshot heldNow = getHeldItemSnapshot(golem);
        return heldNow.matchesSnapshot(interaction.heldBefore);
    }

    private static CopperGolem getOwnedGolem(WeakReference<CopperGolem> reference) {
        CopperGolem golem = reference.get();
        return golem != null && PaperAdapter.ADAPTER != null && PaperAdapter.ADAPTER.isOwnedByCurrentRegion(golem) && golem.isValid() ? golem : null;
    }

    private static boolean isCopperChest(Material material) {
        return BukkitAdapter.ADAPTER != null && BukkitAdapter.ADAPTER.isCopperChest(material);
    }

    private void handleContainerOpen(CopperGolem golem, Location containerLocation, TransactionKey containerKey, Material containerType, InventoryHolder inventoryHolder, long nowMillis) {
        Inventory inventory = inventoryHolder.getInventory();
        if (inventory == null) {
            return;
        }

        HeldItemSnapshot held = getHeldItemSnapshot(golem);
        boolean isCopperChest = isCopperChest(containerType);
        if (isCopperChest == (held.stack != null)) {
            return;
        }

        UUID golemId = golem.getUniqueId();
        HeldItemSnapshot heldBefore = isCopperChest ? HeldItemSnapshot.EMPTY : held;
        if (shouldCoalesceExistingOpen(golemId, containerKey, heldBefore, nowMillis)) {
            return;
        }

        ItemStack[] contents = inventory.getContents();
        if (contents == null) {
            return;
        }

        if (isCopperChest) {
            if (isInventoryEmpty(contents)) {
                recordEmptyCopperChestSkip(golemId, containerKey, nowMillis);
                return;
            }
        }
        else if (!hasSpaceForItem(contents, held.stack)) {
            return;
        }

        ItemStack[] baseline = ItemUtils.getContainerState(contents);
        if (baseline == null) {
            return;
        }

        recentClosedInteractions.remove(new GolemContainerKey(golemId, containerKey));
        ContainerBounds bounds = ContainerBounds.resolve(containerLocation, inventory);
        OpenInteraction interaction = new OpenInteraction(containerKey, containerLocation.clone(), bounds, containerType, baseline, heldBefore, nowMillis, golem);
        RecentEmptyCopperChestSkip removedSkip = recentEmptyCopperChestSkips.remove(golemId);
        if (removedSkip != null) {
            unindexEmptySkip(removedSkip.containerKey, golemId);
        }

        registerOpenInteraction(golemId, interaction);
    }

    private boolean shouldCoalesceExistingOpen(UUID golemId, TransactionKey containerKey, HeldItemSnapshot heldBefore, long nowMillis) {
        OpenInteraction existing = openInteractions.get(golemId);
        if (existing == null) {
            return false;
        }
        if (!existing.containerKey.equals(containerKey)) {
            if (openInteractions.remove(golemId, existing)) {
                unindexInteraction(golemId, existing);
            }
            return false;
        }
        return !existing.probing.get()
                && existing.heldBefore.matchesSnapshot(heldBefore)
                && nowMillis - existing.openedAtMillis <= SAME_TICK_OPEN_COALESCE_MILLIS;
    }

    private void recordEmptyCopperChestSkip(UUID golemId, TransactionKey containerKey, long nowMillis) {
        recentClosedInteractions.remove(new GolemContainerKey(golemId, containerKey));
        RecentEmptyCopperChestSkip previous = recentEmptyCopperChestSkips.put(golemId, new RecentEmptyCopperChestSkip(containerKey, nowMillis));
        if (previous != null) {
            unindexEmptySkip(previous.containerKey, golemId);
        }
        indexEmptySkip(containerKey, golemId);
    }

    private void unindexInteraction(UUID golemId, OpenInteraction interaction) {
        openInteractionIndexByContainerKey.computeIfPresent(interaction.containerKey, (key, entries) -> {
            entries.remove(golemId, interaction);
            return entries.isEmpty() ? null : entries;
        });
    }

    private void handleContainerClose(CopperGolem golem, Location containerLocation, TransactionKey containerKey, Material containerType, long nowMillis) {
        UUID golemId = golem.getUniqueId();
        GolemContainerKey closedKey = new GolemContainerKey(golemId, containerKey);
        OpenInteraction interaction = openInteractions.get(golemId);
        if (interaction != null && !interaction.containerKey.equals(containerKey)) {
            if (openInteractions.remove(golemId, interaction)) {
                unindexInteraction(golemId, interaction);
            }
            interaction = null;
        }
        if (interaction == null) {
            if (isCopperChest(containerType)) {
                if (isRecentlyClosed(closedKey, nowMillis)) {
                    return;
                }
                RecentEmptyCopperChestSkip emptySkip = recentEmptyCopperChestSkips.get(golemId);
                if (emptySkip != null && emptySkip.containerKey.equals(containerKey) && nowMillis - emptySkip.skippedAtMillis <= EMPTY_COPPER_CHEST_SKIP_TTL_MILLIS) {
                    if (recentEmptyCopperChestSkips.remove(golemId, emptySkip)) {
                        unindexEmptySkip(emptySkip.containerKey, golemId);
                        recentClosedInteractions.put(closedKey, nowMillis);
                    }
                    return;
                }

                recentClosedInteractions.put(closedKey, nowMillis);
                scheduleUntrackedCopperChestCloseFinalize(new WeakReference<>(golem), containerLocation.clone(), containerType, 1);
            }
            return;
        }

        if (openInteractions.remove(golemId, interaction)) {
            unindexInteraction(golemId, interaction);
            recentClosedInteractions.put(closedKey, nowMillis);
            if (nowMillis - interaction.openedAtMillis <= OPEN_INTERACTION_TIMEOUT_MILLIS) {
                scheduleCloseFinalize(golemId, interaction, false, 1);
            }
        }
    }

    private boolean isRecentlyClosed(GolemContainerKey key, long nowMillis) {
        Long closedAt = recentClosedInteractions.get(key);
        return closedAt != null && nowMillis - closedAt <= RECENT_CLOSE_TTL_MILLIS;
    }

    private void handleContainerCloseWithoutEntity(TransactionKey containerKey, Material containerType, boolean clearEmptySkips, long nowMillis) {
        if (clearEmptySkips && isCopperChest(containerType)) {
            clearRecentEmptyCopperChestSkipsByKey(containerKey);
        }

        Map<UUID, OpenInteraction> candidates = openInteractionIndexByContainerKey.get(containerKey);
        if (candidates == null) {
            return;
        }
        candidates.forEach((golemId, interaction) -> {
            if (nowMillis - interaction.openedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS) {
                if (openInteractions.remove(golemId, interaction)) {
                    unindexInteraction(golemId, interaction);
                }
            }
            else if (interaction.probing.compareAndSet(false, true)) {
                scheduleCloseFinalize(golemId, interaction, true, 1);
            }
        });
    }

    private void clearRecentEmptyCopperChestSkipsByKey(TransactionKey containerKey) {
        Set<UUID> golemIds = emptySkipGolemsByContainerKey.remove(containerKey);
        if (golemIds == null || golemIds.isEmpty()) {
            return;
        }

        for (UUID golemId : golemIds) {
            RecentEmptyCopperChestSkip skip = recentEmptyCopperChestSkips.get(golemId);
            if (skip != null && skip.containerKey.equals(containerKey)) {
                recentEmptyCopperChestSkips.remove(golemId, skip);
            }
        }
    }

    private void indexEmptySkip(TransactionKey containerKey, UUID golemId) {
        emptySkipGolemsByContainerKey.computeIfAbsent(containerKey, key -> ConcurrentHashMap.newKeySet()).add(golemId);
    }

    private void unindexEmptySkip(TransactionKey containerKey, UUID golemId) {
        if (containerKey == null || golemId == null) {
            return;
        }
        Set<UUID> golemIds = emptySkipGolemsByContainerKey.get(containerKey);
        if (golemIds == null) {
            return;
        }
        golemIds.remove(golemId);
        if (golemIds.isEmpty()) {
            emptySkipGolemsByContainerKey.remove(containerKey, golemIds);
        }
    }

    private void scheduleCloseFinalize(UUID golemId, OpenInteraction interaction, boolean probe, int attempt) {
        Scheduler.scheduleSyncDelayedTask(plugin, () -> finalizeContainerClose(golemId, interaction, probe, attempt), interaction.location, (int) CLOSE_FINALIZE_DELAY_TICKS);
    }

    private void scheduleUntrackedCopperChestCloseFinalize(WeakReference<CopperGolem> golem, Location containerLocation, Material containerType, int attempt) {
        Scheduler.scheduleSyncDelayedTask(plugin, () -> finalizeUntrackedCopperChestClose(golem, containerLocation, containerType, attempt), containerLocation, (int) CLOSE_FINALIZE_DELAY_TICKS);
    }

    private record ActiveContainerSnapshot(Material actualType, ItemStack[] contents) {
    }

    private static ActiveContainerSnapshot resolveActiveContainerSnapshot(Location location, Material expectedType) {
        Block block = location.getBlock();
        if (!ownsPartnerHalfIfAny(block)) {
            return null;
        }
        BlockState blockState = PaperAdapter.ADAPTER.getBlockState(block, false);
        if (!(blockState instanceof InventoryHolder) || !isCompatibleContainerType(expectedType, blockState.getType())) {
            return null;
        }
        Inventory inventory = ((InventoryHolder) blockState).getInventory();
        if (inventory == null) {
            return null;
        }
        ItemStack[] currentContents = inventory.getContents();
        return currentContents != null ? new ActiveContainerSnapshot(blockState.getType(), currentContents) : null;
    }

    private void finalizeContainerClose(UUID golemId, OpenInteraction interaction, boolean probe, int attempt) {
        if (probe && openInteractions.get(golemId) != interaction) {
            return;
        }

        CopperGolem golem = getOwnedGolem(interaction.golem);
        if (golem == null || PaperAdapter.ADAPTER == null || (probe && !interaction.bounds.isWithinRange(golem.getLocation()))) {
            evictFailedProbe(golemId, interaction, probe);
            return;
        }

        ActiveContainerSnapshot snapshot = resolveActiveContainerSnapshot(interaction.location, interaction.containerType);
        if (snapshot == null) {
            evictFailedProbe(golemId, interaction, probe);
            return;
        }

        ItemStack[] currentContents = snapshot.contents();
        if (!hasInventoryChanged(interaction.baselineState, currentContents) || !isAttributableToGolem(golem, interaction, currentContents)) {
            handleUnattributableCloseAttempt(golemId, golem, interaction, probe, attempt);
            return;
        }

        ItemStack[] effectiveBaseline = resolveAttributableBaseline(golem, interaction, currentContents);
        if (effectiveBaseline == null) {
            evictFailedProbe(golemId, interaction, probe);
            return;
        }

        commitContainerCloseSnapshot(golemId, interaction, snapshot.actualType(), effectiveBaseline, currentContents, probe);
    }

    private void handleUnattributableCloseAttempt(UUID golemId, CopperGolem golem, OpenInteraction interaction, boolean probe, int attempt) {
        if (attempt < CLOSE_FINALIZE_MAX_ATTEMPTS) {
            scheduleCloseFinalize(golemId, interaction, probe, attempt + 1);
        }
        else if (System.currentTimeMillis() - interaction.openedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS
                || (probe && !hasMatchingHeldItem(golem, interaction))) {
            evictFailedProbe(golemId, interaction, probe);
        }
        else {
            interaction.probing.set(false);
        }
    }

    private void commitContainerCloseSnapshot(UUID golemId, OpenInteraction interaction, Material actualType, ItemStack[] effectiveBaseline, ItemStack[] currentContents, boolean probe) {
        if (!probe || openInteractions.remove(golemId, interaction)) {
            if (probe) {
                unindexInteraction(golemId, interaction);
                recentClosedInteractions.put(new GolemContainerKey(golemId, interaction.containerKey), System.currentTimeMillis());
            }
            InventoryChangeListener.queueContainerSnapshots(USERNAME, interaction.location, actualType, effectiveBaseline, currentContents);
            updateOtherBaselines(interaction, currentContents);
        }
    }

    private void evictFailedProbe(UUID golemId, OpenInteraction interaction, boolean probe) {
        interaction.probing.set(false);
        if (probe && openInteractions.remove(golemId, interaction)) {
            unindexInteraction(golemId, interaction);
        }
    }

    private void updateOtherBaselines(OpenInteraction completed, ItemStack[] contents) {
        Map<UUID, OpenInteraction> others = openInteractionIndexByContainerKey.get(completed.containerKey);
        if (others == null) {
            return;
        }
        ItemStack[] snapshot = ItemUtils.getContainerState(contents);
        for (OpenInteraction other : others.values()) {
            if (other == completed || hasInventoryChanged(completed.baselineState, other.baselineState)) {
                continue;
            }
            CopperGolem golem = getOwnedGolem(other.golem);
            if (golem != null) {
                HeldItemSnapshot held = getHeldItemSnapshot(golem);
                if (held.matchesSnapshot(other.heldBefore)) {
                    other.baselineState = snapshot;
                }
            }
        }
    }

    private void finalizeUntrackedCopperChestClose(WeakReference<CopperGolem> reference, Location containerLocation, Material containerType, int attempt) {
        CopperGolem golem = getOwnedGolem(reference);
        if (golem == null || PaperAdapter.ADAPTER == null || !isCopperChest(containerType)) {
            return;
        }

        ItemStack heldNowStack = getHeldItemStack(golem);
        if (isEmptyItem(heldNowStack)) {
            if (attempt < CLOSE_FALLBACK_MAX_ATTEMPTS) {
                scheduleUntrackedCopperChestCloseFinalize(reference, containerLocation, containerType, attempt + 1);
            }
            return;
        }

        if (heldNowStack.getAmount() > 16) {
            return;
        }

        ActiveContainerSnapshot snapshot = resolveActiveContainerSnapshot(containerLocation, containerType);
        if (snapshot == null) {
            return;
        }

        ItemStack[] baselineCandidate = reconstructCopperChestBaseline(snapshot.contents(), heldNowStack);
        if (baselineCandidate == null) {
            return;
        }

        InventoryChangeListener.queueContainerSnapshots(USERNAME, containerLocation, snapshot.actualType(), baselineCandidate, snapshot.contents());
    }

    private boolean isAttributableToGolem(CopperGolem golem, OpenInteraction interaction, ItemStack[] currentContents) {
        boolean isCopperChest = isCopperChest(interaction.containerType);
        HeldItemSnapshot heldNow = getHeldItemSnapshot(golem);

        if (isCopperChest) {
            if (heldNow.stack == null || heldNow.amount <= 0) {
                return false;
            }
            int removedSimilar = sumSimilarAmount(interaction.baselineState, heldNow.stack) - sumSimilarAmount(currentContents, heldNow.stack);
            return removedSimilar == heldNow.amount;
        }

        ItemStack heldBeforeStack = interaction.heldBefore.stack;
        if (heldBeforeStack == null || interaction.heldBefore.amount <= 0) {
            return false;
        }

        int baselineCount = sumSimilarAmount(interaction.baselineState, heldBeforeStack);
        int currentCount = sumSimilarAmount(currentContents, heldBeforeStack);
        int added = currentCount - baselineCount;
        if (added <= 0) {
            return false;
        }

        int heldAfter = (heldNow.stack != null && heldNow.stack.isSimilar(heldBeforeStack)) ? heldNow.amount : 0;
        int removedFromGolem = interaction.heldBefore.amount - heldAfter;
        return added == removedFromGolem;
    }

    private ItemStack[] resolveAttributableBaseline(CopperGolem golem, OpenInteraction interaction, ItemStack[] currentContents) {
        boolean isCopperChest = isCopperChest(interaction.containerType);
        HeldItemSnapshot heldNow = getHeldItemSnapshot(golem);
        if (isCopperChest) {
            if (heldNow.stack == null || heldNow.amount <= 0) {
                return null;
            }
            if (otherNonSimilarSlotsUnchanged(interaction.baselineState, currentContents, heldNow.stack)
                    && sumAllItems(interaction.baselineState) - sumAllItems(currentContents) == heldNow.amount) {
                return interaction.baselineState;
            }
            return reconstructCopperChestBaseline(currentContents, heldNow.stack);
        }

        ItemStack heldBeforeStack = interaction.heldBefore.stack;
        if (heldBeforeStack == null || interaction.heldBefore.amount <= 0) {
            return null;
        }
        int heldAfter = (heldNow.stack != null && heldNow.stack.isSimilar(heldBeforeStack)) ? heldNow.amount : 0;
        int deposited = interaction.heldBefore.amount - heldAfter;
        if (deposited <= 0) {
            return null;
        }
        if (otherNonSimilarSlotsUnchanged(interaction.baselineState, currentContents, heldBeforeStack)
                && sumAllItems(currentContents) - sumAllItems(interaction.baselineState) == deposited) {
            return interaction.baselineState;
        }
        return reconstructChestDepositBaseline(currentContents, heldBeforeStack, deposited);
    }

    private ItemStack getHeldItemStack(CopperGolem copperGolem) {
        if (copperGolem == null) {
            return null;
        }
        EntityEquipment equipment = copperGolem.getEquipment();
        if (equipment == null) {
            return null;
        }
        ItemStack mainHand = equipment.getItemInMainHand();
        if (isEmptyItem(mainHand)) {
            return null;
        }
        return mainHand.clone();
    }

    private ItemStack[] reconstructCopperChestBaseline(ItemStack[] currentContents, ItemStack heldNowStack) {
        if (currentContents == null || isEmptyItem(heldNowStack)) {
            return null;
        }

        ItemStack[] baseline = ItemUtils.getContainerState(currentContents);
        if (baseline == null) {
            return null;
        }

        int addAmount = heldNowStack.getAmount();
        int rawMaxStack = heldNowStack.getMaxStackSize();
        int maxStack = rawMaxStack > 0 ? rawMaxStack : Math.max(addAmount, 64);

        int remaining = addToSimilarBaselineSlots(baseline, heldNowStack, addAmount, maxStack);
        remaining = addToEmptyBaselineSlots(baseline, heldNowStack, remaining, maxStack);
        return remaining == 0 ? baseline : null;
    }

    private int addToSimilarBaselineSlots(ItemStack[] baseline, ItemStack heldNowStack, int remaining, int maxStack) {
        for (int i = 0; i < baseline.length && remaining > 0; i++) {
            ItemStack item = baseline[i];
            if (!isEmptyItem(item) && item.isSimilar(heldNowStack)) {
                int available = maxStack - item.getAmount();
                if (available > 0) {
                    int toAdd = Math.min(remaining, available);
                    item.setAmount(item.getAmount() + toAdd);
                    remaining -= toAdd;
                }
            }
        }
        return remaining;
    }

    private int addToEmptyBaselineSlots(ItemStack[] baseline, ItemStack heldNowStack, int remaining, int maxStack) {
        for (int i = 0; i < baseline.length && remaining > 0; i++) {
            if (isEmptyItem(baseline[i])) {
                int toAdd = Math.min(remaining, maxStack);
                ItemStack placed = heldNowStack.clone();
                placed.setAmount(toAdd);
                baseline[i] = placed;
                remaining -= toAdd;
            }
        }
        return remaining;
    }

    private ItemStack[] reconstructChestDepositBaseline(ItemStack[] currentContents, ItemStack depositedPrototype, int depositedAmount) {
        if (currentContents == null || depositedPrototype == null || depositedAmount <= 0) {
            return null;
        }
        ItemStack[] baseline = ItemUtils.getContainerState(currentContents);
        if (baseline == null) {
            return null;
        }
        int remaining = depositedAmount;
        for (int i = baseline.length - 1; i >= 0 && remaining > 0; i--) {
            ItemStack item = baseline[i];
            if (!isEmptyItem(item) && item.isSimilar(depositedPrototype)) {
                int take = Math.min(remaining, item.getAmount());
                int left = item.getAmount() - take;
                if (left <= 0) {
                    baseline[i] = null;
                }
                else {
                    item.setAmount(left);
                }
                remaining -= take;
            }
        }
        return remaining == 0 ? baseline : null;
    }

    public void clearWorld(UUID worldId) {
        if (worldId == null) {
            return;
        }
        transportTargets.values().removeIf(target -> worldId.equals(target.containerKey.worldId));
        openInteractions.forEach((golemId, interaction) -> {
            if (worldId.equals(interaction.containerKey.worldId) && openInteractions.remove(golemId, interaction)) {
                unindexInteraction(golemId, interaction);
            }
        });
        openInteractionIndexByContainerKey.keySet().removeIf(key -> worldId.equals(key.worldId));
        recentEmptyCopperChestSkips.forEach((golemId, skip) -> {
            if (worldId.equals(skip.containerKey.worldId) && recentEmptyCopperChestSkips.remove(golemId, skip)) {
                unindexEmptySkip(skip.containerKey, golemId);
            }
        });
        emptySkipGolemsByContainerKey.keySet().removeIf(key -> worldId.equals(key.worldId));
        recentClosedInteractions.keySet().removeIf(key -> worldId.equals(key.containerKey.worldId));
    }

    private void cleanupOpenInteractions(long nowMillis) {
        long next = nextCleanupMillis.get();
        if (nowMillis < next || !nextCleanupMillis.compareAndSet(next, nowMillis + CLEANUP_INTERVAL_MILLIS)) {
            return;
        }
        transportTargets.values().removeIf(target -> nowMillis - target.selectedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS || target.golem.get() == null);
        openInteractions.forEach((golemId, interaction) -> {
            if ((nowMillis - interaction.openedAtMillis > OPEN_INTERACTION_TIMEOUT_MILLIS || interaction.golem.get() == null)
                    && openInteractions.remove(golemId, interaction)) {
                unindexInteraction(golemId, interaction);
            }
        });
        recentEmptyCopperChestSkips.forEach((golemId, skip) -> {
            if (nowMillis - skip.skippedAtMillis > EMPTY_COPPER_CHEST_SKIP_TTL_MILLIS && recentEmptyCopperChestSkips.remove(golemId, skip)) {
                unindexEmptySkip(skip.containerKey, golemId);
            }
        });
        recentClosedInteractions.entrySet().removeIf(entry -> nowMillis - entry.getValue() > RECENT_CLOSE_TTL_MILLIS);
    }

    private boolean hasInventoryChanged(ItemStack[] previousState, ItemStack[] currentState) {
        if (previousState == null || currentState == null) {
            return true;
        }
        if (previousState.length != currentState.length) {
            return true;
        }

        for (int i = 0; i < previousState.length; i++) {
            ItemStack previousItem = previousState[i];
            ItemStack currentItem = currentState[i];

            if (previousItem == null && currentItem == null) {
                continue;
            }

            if (previousItem == null || currentItem == null) {
                return true;
            }

            if (!previousItem.equals(currentItem)) {
                return true;
            }
        }

        return false;
    }

    private boolean isInventoryEmpty(ItemStack[] state) {
        if (state == null) {
            return true;
        }

        for (ItemStack item : state) {
            if (!isEmptyItem(item)) {
                return false;
            }
        }

        return true;
    }

    private boolean isEmptyItem(ItemStack item) {
        return item == null || BlockUtils.isAir(item.getType()) || item.getAmount() <= 0;
    }

    private boolean otherNonSimilarSlotsUnchanged(ItemStack[] before, ItemStack[] after, ItemStack prototype) {
        if (before.length != after.length || prototype == null) {
            return false;
        }
        for (int slot = 0; slot < before.length; slot++) {
            ItemStack oldItem = before[slot];
            ItemStack newItem = after[slot];
            if (Objects.equals(oldItem, newItem)) {
                continue;
            }
            if ((!isEmptyItem(oldItem) && !oldItem.isSimilar(prototype))
                    || (!isEmptyItem(newItem) && !newItem.isSimilar(prototype))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasSpaceForItem(ItemStack[] state, ItemStack prototype) {
        if (state == null || prototype == null) {
            return false;
        }

        for (ItemStack item : state) {
            if (isEmptyItem(item)) {
                return true;
            }
            if (item.isSimilar(prototype) && item.getAmount() < item.getMaxStackSize()) {
                return true;
            }
        }

        return false;
    }

    private int sumSimilarAmount(ItemStack[] state, ItemStack prototype) {
        if (state == null || prototype == null) {
            return 0;
        }
        int total = 0;
        for (ItemStack item : state) {
            if (!isEmptyItem(item) && item.isSimilar(prototype)) {
                total += item.getAmount();
            }
        }
        return total;
    }

    private int sumAllItems(ItemStack[] state) {
        if (state == null) {
            return 0;
        }
        int total = 0;
        for (ItemStack item : state) {
            if (!isEmptyItem(item)) {
                total += item.getAmount();
            }
        }
        return total;
    }

    private HeldItemSnapshot getHeldItemSnapshot(CopperGolem copperGolem) {
        if (copperGolem == null) {
            return HeldItemSnapshot.EMPTY;
        }
        EntityEquipment equipment = copperGolem.getEquipment();
        if (equipment == null) {
            return HeldItemSnapshot.EMPTY;
        }
        ItemStack mainHand = equipment.getItemInMainHand();
        if (isEmptyItem(mainHand)) {
            return HeldItemSnapshot.EMPTY;
        }
        ItemStack cloned = mainHand.clone();
        return new HeldItemSnapshot(cloned, cloned.getType(), cloned.getAmount());
    }

    private static final class OpenInteraction {

        private final TransactionKey containerKey;
        private final Location location;
        private final ContainerBounds bounds;
        private final Material containerType;
        private ItemStack[] baselineState;
        private final HeldItemSnapshot heldBefore;
        private final Material heldMaterial;
        private final int heldAmount;
        private final long openedAtMillis;
        private final WeakReference<CopperGolem> golem;
        private final AtomicBoolean probing = new AtomicBoolean();

        private OpenInteraction(TransactionKey containerKey, Location location, ContainerBounds bounds, Material containerType, ItemStack[] baselineState, HeldItemSnapshot heldBefore, long openedAtMillis, CopperGolem golem) {
            this.containerKey = containerKey;
            this.location = location;
            this.bounds = bounds;
            this.containerType = containerType;
            this.baselineState = baselineState;
            this.heldBefore = heldBefore != null ? heldBefore : HeldItemSnapshot.EMPTY;
            this.heldMaterial = this.heldBefore.material;
            this.heldAmount = this.heldBefore.amount;
            this.openedAtMillis = openedAtMillis;
            this.golem = new WeakReference<>(golem);
        }
    }

    private static final class ContainerBounds {

        private final UUID worldId;
        private final int minX;
        private final int maxX;
        private final int y;
        private final int minZ;
        private final int maxZ;

        private ContainerBounds(UUID worldId, int minX, int maxX, int y, int minZ, int maxZ) {
            this.worldId = worldId;
            this.minX = minX;
            this.maxX = maxX;
            this.y = y;
            this.minZ = minZ;
            this.maxZ = maxZ;
        }

        private static ContainerBounds resolve(Location fallbackLocation, Inventory inventory) {
            UUID worldId = fallbackLocation.getWorld().getUID();
            int x = fallbackLocation.getBlockX();
            int y = fallbackLocation.getBlockY();
            int z = fallbackLocation.getBlockZ();
            ContainerBounds bounds = new ContainerBounds(worldId, x, x, y, z, z);

            if (PaperAdapter.ADAPTER == null || inventory == null) {
                return bounds;
            }
            InventoryHolder holder = PaperAdapter.ADAPTER.getHolder(inventory, false);
            if (!(holder instanceof DoubleChest)) {
                return bounds;
            }
            return bounds.expandForDoubleChest((DoubleChest) holder);
        }

        private ContainerBounds expandForDoubleChest(DoubleChest doubleChest) {
            ContainerBounds expanded = expandWithSide(doubleChest.getLeftSide()).expandWithSide(doubleChest.getRightSide());
            if (expanded.minX == expanded.maxX && expanded.minZ == expanded.maxZ) {
                return expanded.expandWithMidpoint(doubleChest.getLocation());
            }
            return expanded;
        }

        private ContainerBounds expandWithSide(InventoryHolder side) {
            if (!(side instanceof BlockState)) {
                return this;
            }
            Location sideLoc = ((BlockState) side).getLocation();
            if (sideLoc == null || sideLoc.getWorld() == null || !worldId.equals(sideLoc.getWorld().getUID())) {
                return this;
            }
            return new ContainerBounds(
                    worldId,
                    Math.min(minX, sideLoc.getBlockX()),
                    Math.max(maxX, sideLoc.getBlockX()),
                    y,
                    Math.min(minZ, sideLoc.getBlockZ()),
                    Math.max(maxZ, sideLoc.getBlockZ()));
        }

        private ContainerBounds expandWithMidpoint(Location dcLoc) {
            if (dcLoc == null) {
                return this;
            }
            int nextMinX = minX;
            int nextMaxX = maxX;
            int nextMinZ = minZ;
            int nextMaxZ = maxZ;
            if (isHalfBlockCoordinate(dcLoc.getX())) {
                int baseX = (int) Math.floor(dcLoc.getX());
                nextMinX = Math.min(nextMinX, baseX);
                nextMaxX = Math.max(nextMaxX, baseX + 1);
            }
            if (isHalfBlockCoordinate(dcLoc.getZ())) {
                int baseZ = (int) Math.floor(dcLoc.getZ());
                nextMinZ = Math.min(nextMinZ, baseZ);
                nextMaxZ = Math.max(nextMaxZ, baseZ + 1);
            }
            return new ContainerBounds(worldId, nextMinX, nextMaxX, y, nextMinZ, nextMaxZ);
        }

        private static boolean isHalfBlockCoordinate(double value) {
            return Math.abs(value - Math.floor(value) - 0.5) < 0.01;
        }

        private boolean containsKey(TransactionKey key) {
            return key != null
                    && worldId.equals(key.worldId)
                    && key.y == y
                    && key.x >= minX && key.x <= maxX
                    && key.z >= minZ && key.z <= maxZ;
        }

        private boolean isWithinRange(Location golemLocation) {
            if (golemLocation == null || golemLocation.getWorld() == null) {
                return false;
            }
            return Objects.equals(golemLocation.getWorld().getUID(), worldId)
                    && golemLocation.getX() >= minX - 3.0 && golemLocation.getX() <= maxX + 3.0
                    && Math.abs(golemLocation.getY() - y) <= 2.0
                    && golemLocation.getZ() >= minZ - 3.0 && golemLocation.getZ() <= maxZ + 3.0;
        }
    }

    private static final class ResolvedCopperChestTarget {

        private final TransactionKey rawKey;
        private final TransactionKey canonicalKey;
        private final Location canonicalLocation;
        private final Material blockType;

        private ResolvedCopperChestTarget(TransactionKey rawKey, TransactionKey canonicalKey, Location canonicalLocation, Material blockType) {
            this.rawKey = rawKey;
            this.canonicalKey = canonicalKey;
            this.canonicalLocation = canonicalLocation;
            this.blockType = blockType;
        }
    }

    private static final class RecentEmptyCopperChestSkip {

        private final TransactionKey containerKey;
        private final long skippedAtMillis;

        private RecentEmptyCopperChestSkip(TransactionKey containerKey, long skippedAtMillis) {
            this.containerKey = containerKey;
            this.skippedAtMillis = skippedAtMillis;
        }
    }

    private static final class HeldItemSnapshot {

        private static final HeldItemSnapshot EMPTY = new HeldItemSnapshot(null, null, 0);

        private final ItemStack stack;
        private final Material material;
        private final int amount;

        private HeldItemSnapshot(ItemStack stack, Material material, int amount) {
            this.stack = stack;
            this.material = material;
            this.amount = amount;
        }

        private static HeldItemSnapshot of(ItemStack item) {
            if (item == null || item.getType() == null || BlockUtils.isAir(item.getType()) || item.getAmount() <= 0) {
                return EMPTY;
            }
            ItemStack cloned = item.clone();
            return new HeldItemSnapshot(cloned, cloned.getType(), cloned.getAmount());
        }

        private boolean matchesSnapshot(HeldItemSnapshot other) {
            if (other == null) {
                return false;
            }
            if (this.stack == null && other.stack == null) {
                return this.amount == other.amount;
            }
            return this.amount == other.amount
                    && this.stack != null
                    && other.stack != null
                    && this.stack.isSimilar(other.stack);
        }
    }

    private static final class TransactionKey {

        private final UUID worldId;
        private final int x;
        private final int y;
        private final int z;

        private TransactionKey(UUID worldId, int x, int y, int z) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        private static TransactionKey of(Location location) {
            if (location == null || location.getWorld() == null) {
                throw new IllegalArgumentException("Location must have world");
            }
            return new TransactionKey(location.getWorld().getUID(), location.getBlockX(), location.getBlockY(), location.getBlockZ());
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof TransactionKey)) {
                return false;
            }
            TransactionKey other = (TransactionKey) obj;
            return worldId.equals(other.worldId) && x == other.x && y == other.y && z == other.z;
        }

        @Override
        public int hashCode() {
            return Objects.hash(worldId, x, y, z);
        }

    }

    private static final class GolemContainerKey {

        private final UUID golemId;
        private final TransactionKey containerKey;

        private GolemContainerKey(UUID golemId, TransactionKey containerKey) {
            this.golemId = golemId;
            this.containerKey = containerKey;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof GolemContainerKey)) {
                return false;
            }
            GolemContainerKey other = (GolemContainerKey) obj;
            return golemId.equals(other.golemId) && containerKey.equals(other.containerKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(golemId, containerKey);
        }
    }

    private static final class TransportTarget {
        private final TransactionKey containerKey;
        private final WeakReference<CopperGolem> golem;
        private final long selectedAtMillis;

        private TransportTarget(TransactionKey containerKey, WeakReference<CopperGolem> golem, long selectedAtMillis) {
            this.containerKey = containerKey;
            this.golem = golem;
            this.selectedAtMillis = selectedAtMillis;
        }
    }
}
