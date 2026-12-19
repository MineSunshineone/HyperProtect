package top.minesunshineone.hyperprotect.farm;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ChestTool;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * 45-second net-delta coalescer for automated machine container transactions
 * ({@code #hopper}, {@code #dropper}, {@code #dispenser}, {@code #copper_golem},
 * {@code #crafter}, {@code #furnace}) covering both block containers and entity containers.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Net-delta cancellation: {@code +N} followed by {@code -N} within the window cancels to 0 rows.</li>
 *   <li>Zero theft blind spot: first {@code burstAllow} (default 32) batches on any container are 100% exact.</li>
 *   <li>Valuable guardrail: once hot ({@code VALUABLE_ONLY}), all items with metadata or in the valuable
 *       material allowlist are 100% preserved while bulk commodity spam is suppressed.</li>
 *   <li>Strict memory bound: capped at {@code maxActiveContainers}; evicts and flushes oldest bucket on overflow.</li>
 * </ul>
 */
public final class MachineContainerCoalescer {

    @FunctionalInterface
    public interface BlockContainerSink {
        void emit(String actor, Location location, Material containerType, ItemStack[] before, ItemStack[] after);
    }

    @FunctionalInterface
    public interface EntityContainerSink {
        void emit(String actor, UUID entityUuid, EntityType entityType, Location location, ItemStack[] before, ItemStack[] after);
    }

    private static volatile MachineContainerCoalescer ACTIVE = new MachineContainerCoalescer(
            FarmControlEngine::active, System::currentTimeMillis);

    private final java.util.function.Supplier<FarmControlEngine> engine;
    private final LongSupplier clockMillis;

    // Synchronized access-ordered LinkedHashMap gives O(1) oldest-entry eviction without extra structures
    private final LinkedHashMap<BlockBucketKey, BlockBucket> blockBuckets = new LinkedHashMap<>(256, 0.75f, false);
    private final LinkedHashMap<EntityBucketKey, EntityBucket> entityBuckets = new LinkedHashMap<>(128, 0.75f, false);
    // Long-window hot bulk summary buckets (COALESCE mode: merges bulk commodities into single x9999 rows)
    private final LinkedHashMap<BlockBucketKey, BlockBucket> hotBulkBlockBuckets = new LinkedHashMap<>(128, 0.75f, false);
    private final LinkedHashMap<EntityBucketKey, EntityBucket> hotBulkEntityBuckets = new LinkedHashMap<>(64, 0.75f, false);

    private static final List<String> MACHINE_ACTORS = List.of("#hopper", "#dropper", "#dispenser", "#copper_golem", "#crafter", "#furnace");
    // Monotonic sequence numbers shared safely across normal and hot-bulk bucket maps
    private final AtomicLong blockSequence = new AtomicLong();
    private final AtomicLong entitySequence = new AtomicLong();

    private volatile BlockContainerSink blockSink;
    private volatile EntityContainerSink entitySink;

    private final AtomicLong totalCoalescedInputs = new AtomicLong();
    private final AtomicLong totalFlushedBatches = new AtomicLong();
    private final AtomicLong totalSuppressedItems = new AtomicLong();
    private final AtomicLong totalHotCoalescedItems = new AtomicLong();

    public MachineContainerCoalescer(FarmControlEngine engine, LongSupplier clockMillis) {
        this(() -> engine, clockMillis);
        Objects.requireNonNull(engine, "engine");
    }

    private MachineContainerCoalescer(java.util.function.Supplier<FarmControlEngine> engine, LongSupplier clockMillis) {
        this.engine = engine;
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public static MachineContainerCoalescer active() {
        return ACTIVE;
    }

    public static void setActive(MachineContainerCoalescer coalescer) {
        ACTIVE = Objects.requireNonNull(coalescer, "coalescer");
    }

    public void setSinks(BlockContainerSink blockSink, EntityContainerSink entitySink) {
        this.blockSink = blockSink;
        this.entitySink = entitySink;
    }

    /**
     * Checks whether a given actor should be routed through machine container coalescing.
     */
    public static boolean isCoalescedMachineActor(String actor) {
        return actor != null && MACHINE_ACTORS.contains(actor);
    }

    private static World safeWorld(Location location) {
        if (location == null) {
            return null;
        }
        try {
            return location.getWorld();
        }
        catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Records a machine delta on a block container.
     *
     * @return {@code true} if accepted by the coalescer (caller should NOT queue raw snapshot directly);
     *         {@code false} if coalescing is disabled or actor is not a machine
     */
    public boolean recordBlockDelta(String actor, Location location, Material containerType, ItemStack[] before, ItemStack[] after) {
        return recordBlockDelta(actor, location, containerType, before, after, false);
    }

    public boolean recordBlockDelta(String actor, Location location, Material containerType, ItemStack[] before, ItemStack[] after, boolean bypassActorSwitch) {
        FarmControlConfig cfg = engine.get().config();
        World world = safeWorld(location);
        if (!isCoalescedMachineActor(actor) || world == null || before == null || after == null) {
            return false;
        }
        if (!cfg.isContainerCoalescingEnabled()) {
            // A reload can disable batching while older deltas still await the idle timer.
            flushBlockLocation(location);
            return false;
        }
        if (!bypassActorSwitch && !cfg.isContainerActorAllowed(actor)) {
            return true; // suppressed by fine-grained switch
        }

        List<ItemDelta> deltas = computeDeltas(before, after);
        if (deltas.isEmpty()) {
            return true;
        }

        totalCoalescedInputs.incrementAndGet();
        long now = clockMillis.getAsLong();
        int bx = location.getBlockX();
        int by = location.getBlockY();
        int bz = location.getBlockZ();
        BlockBucketKey key = new BlockBucketKey(world.getUID(), bx, by, bz, actor);

        BlockBucket toFlush = null;
        BlockBucket evicted = null;
        synchronized (blockBuckets) {
            BlockBucket bucket = blockBuckets.get(key);
            if (bucket == null) {
                if (blockBuckets.size() >= cfg.getContainerCoalescingMaxActiveContainers()) {
                    Iterator<Map.Entry<BlockBucketKey, BlockBucket>> it = blockBuckets.entrySet().iterator();
                    if (it.hasNext()) {
                        evicted = it.next().getValue();
                        it.remove();
                    }
                }
                bucket = new BlockBucket(actor, world.getUID(), world, world.getName(), bx, by, bz,
                        containerType == null ? Material.CHEST : containerType, now);
                bucket.sequence = blockSequence.getAndIncrement();
                blockBuckets.put(key, bucket);
            }
            bucket.merge(deltas, now);
            if (bucket.totalAbsDelta >= cfg.getContainerCoalescingMaxStackPerBatch()
                    || (now - bucket.createdAtMillis) >= windowMillis(cfg)) {
                blockBuckets.remove(key);
                toFlush = bucket;
            }
        }

        if (evicted != null) {
            emitBlockBucket(evicted);
        }
        if (toFlush != null) {
            emitBlockBucket(toFlush);
        }
        return true;
    }

    /**
     * Records a machine delta on an entity container (e.g., hopper minecart, chest boat).
     */
    public boolean recordEntityDelta(String actor, UUID entityUuid, EntityType entityType, Location location, ItemStack[] before, ItemStack[] after) {
        return recordEntityDelta(actor, entityUuid, entityType, location, before, after, false);
    }

    public boolean recordEntityDelta(String actor, UUID entityUuid, EntityType entityType, Location location, ItemStack[] before, ItemStack[] after, boolean bypassActorSwitch) {
        FarmControlConfig cfg = engine.get().config();
        World world = safeWorld(location);
        if (!isCoalescedMachineActor(actor)
                || entityUuid == null || world == null || before == null || after == null) {
            return false;
        }
        if (!cfg.isContainerCoalescingEnabled()) {
            flushEntity(entityUuid);
            return false;
        }
        if (!bypassActorSwitch && !cfg.isContainerActorAllowed(actor)) {
            return true;
        }

        List<ItemDelta> deltas = computeDeltas(before, after);
        if (deltas.isEmpty()) {
            return true;
        }

        totalCoalescedInputs.incrementAndGet();
        long now = clockMillis.getAsLong();
        EntityBucketKey key = new EntityBucketKey(entityUuid, actor);

        EntityBucket toFlush = null;
        EntityBucket evicted = null;
        synchronized (entityBuckets) {
            EntityBucket bucket = entityBuckets.get(key);
            if (bucket == null) {
                int maxEntities = Math.max(512, cfg.getContainerCoalescingMaxActiveContainers() / 2);
                if (entityBuckets.size() >= maxEntities) {
                    Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = entityBuckets.entrySet().iterator();
                    if (it.hasNext()) {
                        evicted = it.next().getValue();
                        it.remove();
                    }
                }
                bucket = new EntityBucket(actor, entityUuid, entityType, location, world.getName(), now);
                bucket.sequence = entitySequence.getAndIncrement();
                entityBuckets.put(key, bucket);
            }
            else {
                bucket.updateLocation(location);
            }
            bucket.merge(deltas, now);
            if (bucket.totalAbsDelta >= cfg.getContainerCoalescingMaxStackPerBatch()
                    || (now - bucket.createdAtMillis) >= windowMillis(cfg)) {
                entityBuckets.remove(key);
                toFlush = bucket;
            }
        }

        if (evicted != null) {
            emitEntityBucket(evicted);
        }
        if (toFlush != null) {
            emitEntityBucket(toFlush);
        }
        return true;
    }

    /**
     * Flushes all buckets whose coalescing window has elapsed.
     */
    public int flushExpired() {
        long now = clockMillis.getAsLong();
        FarmControlConfig cfg = engine.get().config();
        refreshAutoWindow(cfg, now);
        long windowMillis = windowMillis(cfg);
        int[] flushed = { 0 };

        Set<BlockCoord> expiredBlockCoords = new LinkedHashSet<>();
        synchronized (blockBuckets) {
            for (BlockBucket bucket : blockBuckets.values()) {
                if ((now - bucket.createdAtMillis) >= windowMillis) {
                    expiredBlockCoords.add(new BlockCoord(bucket.worldUid, bucket.x, bucket.y, bucket.z));
                }
                else {
                    // Insertion order guarantees subsequent entries are newer
                    break;
                }
            }
        }
        for (BlockCoord coord : expiredBlockCoords) {
            try {
                HopperTransactionUtils.synchronizeLocation(coord.worldUid(), coord.x(), coord.y(), coord.z(), () -> {
                    List<BlockBucket> ready = takeExpiredBlocksAt(blockBuckets, coord, now, windowMillis);
                    flushed[0] += ready.size();
                    for (BlockBucket b : ready) {
                        safeEmitBlockBucket(b, false);
                    }
                });
            }
            catch (Throwable t) {
                ErrorReporter.report(t);
            }
        }

        List<EntityBucket> readyEntities = new ArrayList<>();
        synchronized (entityBuckets) {
            Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = entityBuckets.entrySet().iterator();
            while (it.hasNext()) {
                EntityBucket bucket = it.next().getValue();
                if ((now - bucket.createdAtMillis) >= windowMillis) {
                    readyEntities.add(bucket);
                    it.remove();
                }
                else {
                    break;
                }
            }
        }
        flushed[0] += readyEntities.size();
        for (EntityBucket b : readyEntities) {
            safeEmitEntityBucket(b, false);
        }

        long hotMaxWindowMillis = hotWindowMillis(cfg);
        long hotIdleWindowMillis = windowMillis; // flush promptly once a farm truly stops (e.g. stopped at 7000)
        Set<BlockCoord> expiredHotCoords = new LinkedHashSet<>();
        synchronized (hotBulkBlockBuckets) {
            for (Map.Entry<BlockBucketKey, BlockBucket> entry : hotBulkBlockBuckets.entrySet()) {
                BlockBucket bucket = entry.getValue();
                boolean maxAgeReached = (now - bucket.createdAtMillis) >= hotMaxWindowMillis;
                boolean trulyIdle = (now - bucket.lastUpdatedMillis) >= hotIdleWindowMillis
                        && !hasPendingNormalBlockBucket(entry.getKey());
                if (maxAgeReached || trulyIdle) {
                    expiredHotCoords.add(new BlockCoord(bucket.worldUid, bucket.x, bucket.y, bucket.z));
                }
            }
        }
        for (BlockCoord coord : expiredHotCoords) {
            try {
                HopperTransactionUtils.synchronizeLocation(coord.worldUid(), coord.x(), coord.y(), coord.z(), () -> {
                    List<BlockBucket> readyHot = takeExpiredHotBlocksAt(coord, now, hotMaxWindowMillis, hotIdleWindowMillis);
                    flushed[0] += readyHot.size();
                    for (BlockBucket b : readyHot) {
                        safeEmitBlockBucket(b, true);
                    }
                });
            }
            catch (Throwable t) {
                ErrorReporter.report(t);
            }
        }

        List<EntityBucket> readyHotEntities = new ArrayList<>();
        synchronized (hotBulkEntityBuckets) {
            Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = hotBulkEntityBuckets.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<EntityBucketKey, EntityBucket> entry = it.next();
                EntityBucket bucket = entry.getValue();
                boolean maxAgeReached = (now - bucket.createdAtMillis) >= hotMaxWindowMillis;
                boolean trulyIdle = (now - bucket.lastUpdatedMillis) >= hotIdleWindowMillis
                        && !hasPendingNormalEntityBucket(entry.getKey());
                if (maxAgeReached || trulyIdle) {
                    readyHotEntities.add(bucket);
                    it.remove();
                }
            }
        }
        flushed[0] += readyHotEntities.size();
        for (EntityBucket b : readyHotEntities) {
            safeEmitEntityBucket(b, true);
        }

        return flushed[0];
    }

    private static List<BlockBucket> takeExpiredBlocksAt(Map<BlockBucketKey, BlockBucket> buckets, BlockCoord coord, long now, long windowMillis) {
        List<BlockBucket> matching;
        synchronized (buckets) {
            if (buckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                BlockBucketKey key = new BlockBucketKey(coord.worldUid(), coord.x(), coord.y(), coord.z(), actor);
                BlockBucket bucket = buckets.get(key);
                if (bucket != null && (now - bucket.createdAtMillis) >= windowMillis) {
                    buckets.remove(key);
                    matching.add(bucket);
                }
            }
        }
        matching.sort(Comparator.comparingLong(bucket -> bucket.sequence));
        return matching;
    }

    private List<BlockBucket> takeExpiredHotBlocksAt(BlockCoord coord, long now, long hotMaxWindowMillis, long hotIdleWindowMillis) {
        List<BlockBucket> matching;
        synchronized (hotBulkBlockBuckets) {
            if (hotBulkBlockBuckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                BlockBucketKey key = new BlockBucketKey(coord.worldUid(), coord.x(), coord.y(), coord.z(), actor);
                BlockBucket bucket = hotBulkBlockBuckets.get(key);
                if (bucket != null) {
                    boolean maxAgeReached = (now - bucket.createdAtMillis) >= hotMaxWindowMillis;
                    boolean trulyIdle = (now - bucket.lastUpdatedMillis) >= hotIdleWindowMillis
                            && !hasPendingNormalBlockBucket(key);
                    if (maxAgeReached || trulyIdle) {
                        hotBulkBlockBuckets.remove(key);
                        matching.add(bucket);
                    }
                }
            }
        }
        matching.sort(Comparator.comparingLong(bucket -> bucket.sequence));
        return matching;
    }

    private void safeEmitBlockBucket(BlockBucket bucket, boolean consolidatedHot) {
        try {
            if (consolidatedHot) {
                emitConsolidatedBulkBlockBucket(bucket);
            }
            else {
                emitBlockBucket(bucket);
            }
        }
        catch (Throwable t) {
            ErrorReporter.report(t);
        }
    }

    private void safeEmitEntityBucket(EntityBucket bucket, boolean consolidatedHot) {
        try {
            if (consolidatedHot) {
                emitConsolidatedBulkEntityBucket(bucket);
            }
            else {
                emitEntityBucket(bucket);
            }
        }
        catch (Throwable t) {
            ErrorReporter.report(t);
        }
    }

    private boolean hasPendingNormalBlockBucket(BlockBucketKey key) {
        synchronized (blockBuckets) {
            return blockBuckets.containsKey(key);
        }
    }

    private boolean hasPendingNormalEntityBucket(EntityBucketKey key) {
        synchronized (entityBuckets) {
            return entityBuckets.containsKey(key);
        }
    }

    /**
     * Boundary flush for a specific block container (e.g., player opens/breaks/inspects the chest),
     * including both halves of a double chest when applicable.
     */
    public void flushBlockLocation(Location location) {
        World world = safeWorld(location);
        if (world == null) {
            return;
        }
        UUID worldUid = world.getUID();
        int x1 = (int) Math.floor(location.getX());
        int y1 = (int) Math.floor(location.getY());
        int z1 = (int) Math.floor(location.getZ());
        flushBlockCoordinates(worldUid, x1, y1, z1);

        int x2 = (int) Math.ceil(location.getX());
        int y2 = (int) Math.ceil(location.getY());
        int z2 = (int) Math.ceil(location.getZ());
        if (x2 != x1 || y2 != y1 || z2 != z1) {
            flushBlockCoordinates(worldUid, x2, y2, z2);
            return;
        }

        try {
            if (Bukkit.getServer() != null && WorldUtils.ownsBlock(world, x1, z1) && world.isChunkLoaded(x1 >> 4, z1 >> 4)) {
                Block block = world.getBlockAt(x1, y1, z1);
                if (block != null) {
                    BlockFace partnerFace = ChestTool.resolveDoubleChestPartnerFace(block.getBlockData());
                    if (partnerFace != null) {
                        flushBlockCoordinates(worldUid, x1 + partnerFace.getModX(), y1 + partnerFace.getModY(), z1 + partnerFace.getModZ());
                    }
                }
            }
        }
        catch (Throwable ignored) {
            // Mock worlds in unit tests or non-owning threads simply skip partner block inspection.
        }
    }

    public void flushBlockCoordinates(UUID worldUid, int x, int y, int z) {
        if (worldUid == null) {
            return;
        }
        HopperTransactionUtils.synchronizeLocation(worldUid, x, y, z, () -> {
            for (BlockBucket bucket : takeBlocks(blockBuckets, worldUid, x, y, z)) safeEmitBlockBucket(bucket, false);
            // Normal flushes can feed the hot map; a timer may already have emptied the normal map.
            for (BlockBucket bucket : takeBlocks(hotBulkBlockBuckets, worldUid, x, y, z)) safeEmitBlockBucket(bucket, true);
        });
    }

    private static List<BlockBucket> takeBlocks(Map<BlockBucketKey, BlockBucket> buckets, UUID world, int x, int y, int z) {
        List<BlockBucket> matching;
        synchronized (buckets) {
            if (buckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                BlockBucket bucket = buckets.remove(new BlockBucketKey(world, x, y, z, actor));
                if (bucket != null) matching.add(bucket);
            }
        }
        matching.sort(Comparator.comparingLong(bucket -> bucket.sequence));
        return matching;
    }

    /**
     * Boundary flush for a specific entity container (e.g., minecart destroyed or opened by player).
     */
    public void flushEntity(UUID entityUuid) {
        if (entityUuid == null) {
            return;
        }
        for (EntityBucket bucket : takeEntities(entityBuckets, entityUuid)) safeEmitEntityBucket(bucket, false);
        for (EntityBucket bucket : takeEntities(hotBulkEntityBuckets, entityUuid)) safeEmitEntityBucket(bucket, true);
    }

    private static List<EntityBucket> takeEntities(Map<EntityBucketKey, EntityBucket> buckets, UUID entityUuid) {
        List<EntityBucket> matching;
        synchronized (buckets) {
            if (buckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                EntityBucket bucket = buckets.remove(new EntityBucketKey(entityUuid, actor));
                if (bucket != null) matching.add(bucket);
            }
        }
        matching.sort(Comparator.comparingLong(bucket -> bucket.sequence));
        return matching;
    }

    /**
     * Flushes and evicts all buckets belonging to an unloading world so no unloaded world data or references linger.
     */
    public void flushWorld(UUID worldUid) {
        if (worldUid == null) {
            return;
        }
        Set<BlockCoord> coords = new LinkedHashSet<>();
        synchronized (blockBuckets) {
            for (BlockBucket b : blockBuckets.values()) {
                if (worldUid.equals(b.worldUid)) {
                    coords.add(new BlockCoord(b.worldUid, b.x, b.y, b.z));
                }
            }
        }
        synchronized (hotBulkBlockBuckets) {
            for (BlockBucket b : hotBulkBlockBuckets.values()) {
                if (worldUid.equals(b.worldUid)) {
                    coords.add(new BlockCoord(b.worldUid, b.x, b.y, b.z));
                }
            }
        }
        for (BlockCoord c : coords) {
            flushBlockCoordinates(c.worldUid(), c.x(), c.y(), c.z());
        }

        List<EntityBucket> worldEntities = new ArrayList<>();
        synchronized (entityBuckets) {
            Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = entityBuckets.entrySet().iterator();
            while (it.hasNext()) {
                EntityBucket b = it.next().getValue();
                if (worldUid.equals(b.worldUid)) {
                    worldEntities.add(b);
                    it.remove();
                }
            }
        }
        for (EntityBucket b : worldEntities) {
            safeEmitEntityBucket(b, false);
        }

        List<EntityBucket> worldHotEntities = new ArrayList<>();
        synchronized (hotBulkEntityBuckets) {
            Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = hotBulkEntityBuckets.entrySet().iterator();
            while (it.hasNext()) {
                EntityBucket b = it.next().getValue();
                if (worldUid.equals(b.worldUid)) {
                    worldHotEntities.add(b);
                    it.remove();
                }
            }
        }
        for (EntityBucket b : worldHotEntities) {
            safeEmitEntityBucket(b, true);
        }
    }

    /**
     * Flushes all active coalesced buckets (used on shutdown).
     */
    public void flushAll() {
        List<BlockBucket> allBlocks;
        synchronized (blockBuckets) {
            allBlocks = new ArrayList<>(blockBuckets.values());
            blockBuckets.clear();
        }
        for (BlockBucket b : allBlocks) {
            safeEmitBlockBucket(b, false);
        }

        List<EntityBucket> allEntities;
        synchronized (entityBuckets) {
            allEntities = new ArrayList<>(entityBuckets.values());
            entityBuckets.clear();
        }
        for (EntityBucket b : allEntities) {
            safeEmitEntityBucket(b, false);
        }

        List<BlockBucket> allHotBlocks;
        synchronized (hotBulkBlockBuckets) {
            allHotBlocks = new ArrayList<>(hotBulkBlockBuckets.values());
            hotBulkBlockBuckets.clear();
        }
        for (BlockBucket b : allHotBlocks) {
            safeEmitBlockBucket(b, true);
        }

        List<EntityBucket> allHotEntities;
        synchronized (hotBulkEntityBuckets) {
            allHotEntities = new ArrayList<>(hotBulkEntityBuckets.values());
            hotBulkEntityBuckets.clear();
        }
        for (EntityBucket b : allHotEntities) {
            safeEmitEntityBucket(b, true);
        }
    }

    public int activeBlockBucketCount() {
        int hot;
        synchronized (hotBulkBlockBuckets) {
            hot = hotBulkBlockBuckets.size();
        }
        synchronized (blockBuckets) {
            return blockBuckets.size() + hot;
        }
    }

    public int activeEntityBucketCount() {
        int hot;
        synchronized (hotBulkEntityBuckets) {
            hot = hotBulkEntityBuckets.size();
        }
        synchronized (entityBuckets) {
            return entityBuckets.size() + hot;
        }
    }

    public int totalActiveBuckets() {
        return activeBlockBucketCount() + activeEntityBucketCount();
    }

    private volatile int autoWindowSeconds = 30;
    private long lastSampleMillis = Long.MIN_VALUE;
    private long lastSampleInputs;

    private long windowMillis(FarmControlConfig cfg) {
        int fixed = cfg.getContainerCoalescingWindowSeconds();
        return (fixed == 0 ? autoWindowSeconds : fixed) * 1000L;
    }

    private long hotWindowMillis(FarmControlConfig cfg) {
        FarmControlConfig.RuleConfig rule = cfg.getRule(FarmControlConfig.RuleId.MACHINE_CONTAINER);
        long cap = (rule == null ? 300L : Math.max(10L, rule.sampleIntervalSeconds())) * 1000L;
        return cfg.getContainerCoalescingWindowSeconds() == 0 ? Math.min(cap, windowMillis(cfg) * 10) : cap;
    }

    // Called by the expiry worker, never by inventory events. Only the published window is read on Region threads.
    private synchronized void refreshAutoWindow(FarmControlConfig cfg, long now) {
        if (cfg.getContainerCoalescingWindowSeconds() != 0) return;
        if (lastSampleMillis != Long.MIN_VALUE && now >= lastSampleMillis && now - lastSampleMillis < 10_000) return;
        long inputs = totalCoalescedInputs.get();
        if (lastSampleMillis != Long.MIN_VALUE && now > lastSampleMillis) {
            Runtime jvm = Runtime.getRuntime();
            double used = (double) (jvm.totalMemory() - jvm.freeMemory()) / jvm.maxMemory();
            autoWindowSeconds = chooseWindowSeconds((inputs - lastSampleInputs) * 1000.0 / (now - lastSampleMillis),
                    totalActiveBuckets(), cfg.getContainerCoalescingMaxActiveContainers(), used);
        }
        lastSampleInputs = inputs;
        lastSampleMillis = now;
    }

    static int chooseWindowSeconds(double inputsPerSecond, int buckets, int capacity, double heapUsed) {
        if (heapUsed >= 0.85 || buckets >= capacity * 0.75) return 5;
        if (heapUsed >= 0.75 || buckets >= capacity * 0.5) return 10;
        return inputsPerSecond >= 200 ? 60 : inputsPerSecond >= 20 ? 30 : 10;
    }

    public int effectiveWindowSeconds() {
        return (int) (windowMillis(engine.get().config()) / 1000L);
    }

    public long totalCoalescedInputs() {
        return totalCoalescedInputs.get();
    }

    public long totalFlushedBatches() {
        return totalFlushedBatches.get();
    }

    public long totalSuppressedItems() {
        return totalSuppressedItems.get();
    }

    public long totalHotCoalescedItems() {
        return totalHotCoalescedItems.get();
    }

    private void emitBlockBucket(BlockBucket bucket) {
        if (bucket.netDeltas.isEmpty()) {
            return;
        }
        FarmControlEngine current = engine.get();
        FarmControlConfig cfg = current.config();
        Decision decision = current.evaluateMachineContainer(
                bucket.actor, bucket.worldName,
                bucket.x, bucket.y, bucket.z);
        boolean valuableOnly = (decision == Decision.SUPPRESS_VALUABLE_ONLY);
        boolean coalesceBulk = (decision == Decision.COALESCE_BULK);

        List<ItemStack> removed = new ArrayList<>();
        List<ItemStack> added = new ArrayList<>();
        List<ItemDelta> hotBulkDeltas = null;
        long suppressed = 0L;
        long hotBulkCount = 0L;

        for (Map.Entry<ItemKey, NetItemEntry> mapEntry : bucket.netDeltas.entrySet()) {
            NetItemEntry entry = mapEntry.getValue();
            long net = entry.netAmount;
            if (net == 0L) {
                continue;
            }
            if ((valuableOnly || coalesceBulk) && !cfg.isValuableItem(entry.prototype)) {
                if (valuableOnly) {
                    suppressed += Math.abs(net);
                }
                else {
                    if (hotBulkDeltas == null) {
                        hotBulkDeltas = new ArrayList<>(4);
                    }
                    hotBulkDeltas.add(new ItemDelta(mapEntry.getKey(), entry.prototype, net));
                    hotBulkCount += Math.abs(net);
                }
                continue;
            }
            if (net > 0L) {
                appendExpandedStacks(added, entry.prototype, net);
            }
            else {
                appendExpandedStacks(removed, entry.prototype, -net);
            }
        }

        if (suppressed > 0L) {
            totalSuppressedItems.addAndGet(suppressed);
            current.recordContainerSuppression(bucket.worldName,
                    bucket.x, bucket.y, bucket.z,
                    bucket.actor);
        }

        if (hotBulkDeltas != null && !hotBulkDeltas.isEmpty()) {
            totalHotCoalescedItems.addAndGet(hotBulkCount);
            current.recordContainerCoalescing(bucket.worldName,
                    bucket.x, bucket.y, bucket.z,
                    bucket.actor);
            accumulateHotBulkBlock(bucket, hotBulkDeltas, cfg);
        }

        if (removed.isEmpty() && added.isEmpty()) {
            return;
        }

        BlockContainerSink sink = this.blockSink;
        if (sink != null) {
            Location targetLocation = bucket.resolveLocation();
            if (targetLocation != null) {
                totalFlushedBatches.incrementAndGet();
                ItemStack[][] pair = alignBeforeAfter(removed, added);
                sink.emit(bucket.actor, targetLocation, bucket.containerType, pair[0], pair[1]);
            }
        }
    }

    private void accumulateHotBulkBlock(BlockBucket source, List<ItemDelta> deltas, FarmControlConfig cfg) {
        if (source.worldUid == null) {
            return;
        }
        long now = clockMillis.getAsLong();
        int maxSummary = cfg.getContainerCoalescingHotSummaryMaxAmount();
        long hotWindowMillis = hotWindowMillis(cfg);
        BlockBucketKey key = new BlockBucketKey(source.worldUid, source.x, source.y, source.z, source.actor);

        BlockBucket toFlush = null;
        BlockBucket evicted = null;
        synchronized (hotBulkBlockBuckets) {
            BlockBucket hot = hotBulkBlockBuckets.get(key);
            if (hot == null) {
                if (hotBulkBlockBuckets.size() >= cfg.getContainerCoalescingMaxActiveContainers()) {
                    Iterator<Map.Entry<BlockBucketKey, BlockBucket>> it = hotBulkBlockBuckets.entrySet().iterator();
                    if (it.hasNext()) {
                        evicted = it.next().getValue();
                        it.remove();
                    }
                }
                hot = new BlockBucket(source.actor, source.worldUid, source.worldRef != null ? source.worldRef.get() : null,
                        source.worldName, source.x, source.y, source.z, source.containerType, now);
                hot.sequence = blockSequence.getAndIncrement();
                hotBulkBlockBuckets.put(key, hot);
            }
            hot.merge(deltas, now);
            if (hasEntryAtOrAbove(hot.netDeltas, maxSummary) || (now - hot.createdAtMillis) >= hotWindowMillis) {
                hotBulkBlockBuckets.remove(key);
                toFlush = hot;
            }
        }
        if (evicted != null) {
            emitConsolidatedBulkBlockBucket(evicted);
        }
        if (toFlush != null) {
            emitConsolidatedBulkBlockBucket(toFlush);
        }
    }

    private void emitConsolidatedBulkBlockBucket(BlockBucket bucket) {
        if (bucket.netDeltas.isEmpty()) {
            return;
        }
        int maxSummary = engine.get().config().getContainerCoalescingHotSummaryMaxAmount();
        List<ItemStack> removed = new ArrayList<>();
        List<ItemStack> added = new ArrayList<>();
        for (NetItemEntry entry : bucket.netDeltas.values()) {
            long net = entry.netAmount;
            if (net == 0L) {
                continue;
            }
            if (net > 0L) {
                appendConsolidatedBulkStacks(added, entry.prototype, net, maxSummary);
            }
            else {
                appendConsolidatedBulkStacks(removed, entry.prototype, -net, maxSummary);
            }
        }
        if (removed.isEmpty() && added.isEmpty()) {
            return;
        }
        BlockContainerSink sink = this.blockSink;
        if (sink != null) {
            Location targetLocation = bucket.resolveLocation();
            if (targetLocation != null) {
                totalFlushedBatches.incrementAndGet();
                ItemStack[][] pair = alignBeforeAfter(removed, added);
                sink.emit(bucket.actor, targetLocation, bucket.containerType, pair[0], pair[1]);
            }
        }
    }

    private void emitEntityBucket(EntityBucket bucket) {
        if (bucket.netDeltas.isEmpty()) {
            return;
        }
        FarmControlEngine current = engine.get();
        FarmControlConfig cfg = current.config();
        Decision decision = current.evaluateMachineContainer(
                bucket.actor, bucket.worldName,
                bucket.blockX(), bucket.blockY(), bucket.blockZ());
        boolean valuableOnly = (decision == Decision.SUPPRESS_VALUABLE_ONLY);
        boolean coalesceBulk = (decision == Decision.COALESCE_BULK);

        List<ItemStack> removed = new ArrayList<>();
        List<ItemStack> added = new ArrayList<>();
        List<ItemDelta> hotBulkDeltas = null;
        long suppressed = 0L;
        long hotBulkCount = 0L;

        for (Map.Entry<ItemKey, NetItemEntry> mapEntry : bucket.netDeltas.entrySet()) {
            NetItemEntry entry = mapEntry.getValue();
            long net = entry.netAmount;
            if (net == 0L) {
                continue;
            }
            if ((valuableOnly || coalesceBulk) && !cfg.isValuableItem(entry.prototype)) {
                if (valuableOnly) {
                    suppressed += Math.abs(net);
                }
                else {
                    if (hotBulkDeltas == null) {
                        hotBulkDeltas = new ArrayList<>(4);
                    }
                    hotBulkDeltas.add(new ItemDelta(mapEntry.getKey(), entry.prototype, net));
                    hotBulkCount += Math.abs(net);
                }
                continue;
            }
            if (net > 0L) {
                appendExpandedStacks(added, entry.prototype, net);
            }
            else {
                appendExpandedStacks(removed, entry.prototype, -net);
            }
        }

        if (suppressed > 0L) {
            totalSuppressedItems.addAndGet(suppressed);
            current.recordContainerSuppression(bucket.worldName,
                    bucket.blockX(), bucket.blockY(), bucket.blockZ(),
                    bucket.actor);
        }

        if (hotBulkDeltas != null && !hotBulkDeltas.isEmpty()) {
            totalHotCoalescedItems.addAndGet(hotBulkCount);
            current.recordContainerCoalescing(bucket.worldName,
                    bucket.blockX(), bucket.blockY(), bucket.blockZ(),
                    bucket.actor);
            accumulateHotBulkEntity(bucket, hotBulkDeltas, cfg);
        }

        if (removed.isEmpty() && added.isEmpty()) {
            return;
        }

        EntityContainerSink sink = this.entitySink;
        if (sink != null) {
            Location targetLocation = bucket.resolveLocation();
            if (targetLocation != null) {
                totalFlushedBatches.incrementAndGet();
                ItemStack[][] pair = alignBeforeAfter(removed, added);
                sink.emit(bucket.actor, bucket.entityUuid, bucket.entityType, targetLocation, pair[0], pair[1]);
            }
        }
    }

    private void accumulateHotBulkEntity(EntityBucket source, List<ItemDelta> deltas, FarmControlConfig cfg) {
        long now = clockMillis.getAsLong();
        int maxSummary = cfg.getContainerCoalescingHotSummaryMaxAmount();
        long hotWindowMillis = hotWindowMillis(cfg);
        EntityBucketKey key = new EntityBucketKey(source.entityUuid, source.actor);

        EntityBucket toFlush = null;
        EntityBucket evicted = null;
        synchronized (hotBulkEntityBuckets) {
            EntityBucket hot = hotBulkEntityBuckets.get(key);
            if (hot == null) {
                if (hotBulkEntityBuckets.size() >= cfg.getContainerCoalescingMaxActiveContainers()) {
                    Iterator<Map.Entry<EntityBucketKey, EntityBucket>> it = hotBulkEntityBuckets.entrySet().iterator();
                    if (it.hasNext()) {
                        evicted = it.next().getValue();
                        it.remove();
                    }
                }
                hot = EntityBucket.copyCoordinates(source, now);
                hot.sequence = entitySequence.getAndIncrement();
                hotBulkEntityBuckets.put(key, hot);
            }
            else {
                hot.copyCoordinatesFrom(source);
            }
            hot.merge(deltas, now);
            if (hasEntryAtOrAbove(hot.netDeltas, maxSummary) || (now - hot.createdAtMillis) >= hotWindowMillis) {
                hotBulkEntityBuckets.remove(key);
                toFlush = hot;
            }
        }
        if (evicted != null) {
            emitConsolidatedBulkEntityBucket(evicted);
        }
        if (toFlush != null) {
            emitConsolidatedBulkEntityBucket(toFlush);
        }
    }

    private void emitConsolidatedBulkEntityBucket(EntityBucket bucket) {
        if (bucket.netDeltas.isEmpty()) {
            return;
        }
        int maxSummary = engine.get().config().getContainerCoalescingHotSummaryMaxAmount();
        List<ItemStack> removed = new ArrayList<>();
        List<ItemStack> added = new ArrayList<>();
        for (NetItemEntry entry : bucket.netDeltas.values()) {
            long net = entry.netAmount;
            if (net == 0L) {
                continue;
            }
            if (net > 0L) {
                appendConsolidatedBulkStacks(added, entry.prototype, net, maxSummary);
            }
            else {
                appendConsolidatedBulkStacks(removed, entry.prototype, -net, maxSummary);
            }
        }
        if (removed.isEmpty() && added.isEmpty()) {
            return;
        }
        EntityContainerSink sink = this.entitySink;
        if (sink != null) {
            Location targetLocation = bucket.resolveLocation();
            if (targetLocation != null) {
                totalFlushedBatches.incrementAndGet();
                ItemStack[][] pair = alignBeforeAfter(removed, added);
                sink.emit(bucket.actor, bucket.entityUuid, bucket.entityType, targetLocation, pair[0], pair[1]);
            }
        }
    }

    private static boolean hasEntryAtOrAbove(Map<ItemKey, NetItemEntry> map, int threshold) {
        for (NetItemEntry entry : map.values()) {
            if (Math.abs(entry.netAmount) >= threshold) {
                return true;
            }
        }
        return false;
    }

    private static void appendConsolidatedBulkStacks(List<ItemStack> target, ItemStack prototype, long totalAmount, int maxSummaryAmount) {
        int cap = Math.max(64, maxSummaryAmount);
        long remaining = totalAmount;
        while (remaining > 0L) {
            int chunk = (int) Math.min(remaining, cap);
            ItemStack stack = prototype.clone();
            stack.setAmount(chunk);
            target.add(stack);
            remaining -= chunk;
        }
    }

    private static ItemStack[][] alignBeforeAfter(List<ItemStack> removed, List<ItemStack> added) {
        int size = Math.max(removed.size(), added.size());
        ItemStack[] before = new ItemStack[size];
        ItemStack[] after = new ItemStack[size];
        for (int i = 0; i < removed.size(); i++) {
            before[i] = removed.get(i);
        }
        for (int i = 0; i < added.size(); i++) {
            after[i] = added.get(i);
        }
        return new ItemStack[][] { before, after };
    }

    private static void appendExpandedStacks(List<ItemStack> target, ItemStack prototype, long totalAmount) {
        int maxStack = Math.max(1, prototype.getMaxStackSize());
        long remaining = totalAmount;
        while (remaining > 0L) {
            int chunk = (int) Math.min(remaining, maxStack);
            ItemStack stack = prototype.clone();
            stack.setAmount(chunk);
            target.add(stack);
            remaining -= chunk;
        }
    }

    public static List<ItemDelta> computeDeltas(ItemStack[] before, ItemStack[] after) {
        LinkedHashMap<ItemKey, NetItemEntry> map = new LinkedHashMap<>();
        accumulate(map, before, -1L);
        accumulate(map, after, 1L);
        List<ItemDelta> deltas = new ArrayList<>(map.size());
        for (Map.Entry<ItemKey, NetItemEntry> e : map.entrySet()) {
            if (e.getValue().netAmount != 0L) {
                deltas.add(new ItemDelta(e.getKey(), unitCopy(e.getValue().prototype), e.getValue().netAmount));
            }
        }
        return deltas;
    }

    private static ItemStack unitCopy(ItemStack item) {
        ItemStack copy = item.clone();
        copy.setAmount(1);
        return copy;
    }

    private static void accumulate(Map<ItemKey, NetItemEntry> map, ItemStack[] contents, long sign) {
        if (contents == null) {
            return;
        }
        for (ItemStack item : contents) {
            if (item == null || item.getType() == null || BlockUtils.isAir(item.getType()) || item.getAmount() <= 0) {
                continue;
            }
            ItemKey key = ItemKey.of(item);
            NetItemEntry entry = map.get(key);
            if (entry == null) {
                entry = new NetItemEntry(item, 0L);
                map.put(key, entry);
            }
            entry.netAmount += sign * item.getAmount();
        }
    }

    public record ItemDelta(ItemKey key, ItemStack prototype, long delta) {
    }

    public static final class ItemKey {
        private final Material material;
        private final boolean hasMeta;
        private final ItemMeta meta;
        private final int hash;

        private ItemKey(Material material, boolean hasMeta, ItemMeta meta) {
            this.material = material;
            this.hasMeta = hasMeta;
            this.meta = meta;
            this.hash = 31 * material.hashCode() + (hasMeta && meta != null ? meta.hashCode() : 0);
        }

        public static ItemKey of(ItemStack item) {
            boolean hasMeta = safeHasMeta(item);
            ItemMeta meta = hasMeta ? safeGetMeta(item) : null;
            return new ItemKey(item.getType(), hasMeta, meta);
        }

        private static boolean safeHasMeta(ItemStack item) {
            try {
                return item.hasItemMeta();
            }
            catch (Throwable ignored) {
                return false;
            }
        }

        private static ItemMeta safeGetMeta(ItemStack item) {
            try {
                return item.getItemMeta();
            }
            catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ItemKey)) {
                return false;
            }
            ItemKey other = (ItemKey) o;
            return material == other.material && hasMeta == other.hasMeta && Objects.equals(meta, other.meta);
        }
    }

    private static final class NetItemEntry {
        final ItemStack prototype;
        long netAmount;

        NetItemEntry(ItemStack prototype, long netAmount) {
            this.prototype = prototype;
            this.netAmount = netAmount;
        }
    }

    private record BlockCoord(UUID worldUid, int x, int y, int z) {
    }

    private record BlockBucketKey(UUID worldUid, int x, int y, int z, String actor) {
    }

    private record EntityBucketKey(UUID entityUuid, String actor) {
    }

    private static final class BlockBucket {
        final String actor;
        final UUID worldUid;
        final WeakReference<World> worldRef;
        final String worldName;
        final int x;
        final int y;
        final int z;
        final Material containerType;
        final long createdAtMillis;
        long lastUpdatedMillis;
        long sequence;
        long totalAbsDelta;
        final LinkedHashMap<ItemKey, NetItemEntry> netDeltas = new LinkedHashMap<>();

        BlockBucket(String actor, UUID worldUid, World world, String worldName, int x, int y, int z, Material containerType, long now) {
            this.actor = actor;
            this.worldUid = worldUid;
            this.worldRef = world != null ? new WeakReference<>(world) : null;
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.containerType = containerType;
            this.createdAtMillis = now;
            this.lastUpdatedMillis = now;
        }

        Location resolveLocation() {
            World world = worldRef != null ? worldRef.get() : null;
            if (world == null && worldUid != null && Bukkit.getServer() != null) {
                try {
                    world = Bukkit.getWorld(worldUid);
                }
                catch (Throwable ignored) {
                }
            }
            return world != null ? new Location(world, x, y, z) : null;
        }

        void merge(List<ItemDelta> deltas, long now) {
            this.lastUpdatedMillis = now;
            for (ItemDelta d : deltas) {
                NetItemEntry entry = netDeltas.get(d.key());
                if (entry == null) {
                    netDeltas.put(d.key(), new NetItemEntry(d.prototype(), d.delta()));
                }
                else {
                    entry.netAmount += d.delta();
                    if (entry.netAmount == 0L) {
                        netDeltas.remove(d.key());
                    }
                }
                totalAbsDelta += Math.abs(d.delta());
            }
        }
    }

    private static final class EntityBucket {
        final String actor;
        final UUID entityUuid;
        final EntityType entityType;
        UUID worldUid;
        WeakReference<World> worldRef;
        String worldName;
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        final long createdAtMillis;
        long lastUpdatedMillis;
        long sequence;
        long totalAbsDelta;
        final LinkedHashMap<ItemKey, NetItemEntry> netDeltas = new LinkedHashMap<>();

        EntityBucket(String actor, UUID entityUuid, EntityType entityType, Location location, String worldName, long now) {
            this.actor = actor;
            this.entityUuid = entityUuid;
            this.entityType = entityType;
            this.worldName = worldName;
            this.createdAtMillis = now;
            this.lastUpdatedMillis = now;
            updateLocation(location);
        }

        static EntityBucket copyCoordinates(EntityBucket source, long now) {
            EntityBucket copy = new EntityBucket(source.actor, source.entityUuid, source.entityType, now, source.worldName);
            copy.copyCoordinatesFrom(source);
            return copy;
        }

        private EntityBucket(String actor, UUID entityUuid, EntityType entityType, long now, String worldName) {
            this.actor = actor;
            this.entityUuid = entityUuid;
            this.entityType = entityType;
            this.worldName = worldName;
            this.createdAtMillis = now;
            this.lastUpdatedMillis = now;
        }

        void copyCoordinatesFrom(EntityBucket source) {
            this.worldUid = source.worldUid;
            this.worldRef = source.worldRef;
            this.worldName = source.worldName;
            this.x = source.x;
            this.y = source.y;
            this.z = source.z;
            this.yaw = source.yaw;
            this.pitch = source.pitch;
        }

        void updateLocation(Location location) {
            if (location == null) {
                return;
            }
            World world = null;
            try {
                world = location.getWorld();
            }
            catch (IllegalArgumentException ignored) {
            }
            if (world != null) {
                this.worldUid = world.getUID();
                this.worldRef = new WeakReference<>(world);
                if (world.getName() != null) {
                    this.worldName = world.getName();
                }
            }
            this.x = location.getX();
            this.y = location.getY();
            this.z = location.getZ();
            this.yaw = location.getYaw();
            this.pitch = location.getPitch();
        }

        int blockX() {
            return Location.locToBlock(x);
        }

        int blockY() {
            return Location.locToBlock(y);
        }

        int blockZ() {
            return Location.locToBlock(z);
        }

        Location resolveLocation() {
            World world = worldRef != null ? worldRef.get() : null;
            if (world == null && worldUid != null && Bukkit.getServer() != null) {
                try {
                    world = Bukkit.getWorld(worldUid);
                }
                catch (Throwable ignored) {
                }
            }
            return world != null ? new Location(world, x, y, z, yaw, pitch) : null;
        }

        void merge(List<ItemDelta> deltas, long now) {
            this.lastUpdatedMillis = now;
            for (ItemDelta d : deltas) {
                NetItemEntry entry = netDeltas.get(d.key());
                if (entry == null) {
                    netDeltas.put(d.key(), new NetItemEntry(d.prototype(), d.delta()));
                }
                else {
                    entry.netAmount += d.delta();
                    if (entry.netAmount == 0L) {
                        netDeltas.remove(d.key());
                    }
                }
                totalAbsDelta += Math.abs(d.delta());
            }
        }
    }
}
