package top.minesunshineone.hyperprotect.farm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import net.coreprotect.utility.ChestTool;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.utility.WorldUtils;

import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;

/**
 * Windowed net-delta coalescer for automated machine container transactions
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

    private final Supplier<FarmControlEngine> engine;
    private final LongSupplier clockMillis;

    // Insertion-ordered LinkedHashMap gives O(1) oldest-entry eviction without extra structures
    private final LinkedHashMap<BlockBucketKey, MachineBucket> blockBuckets = new LinkedHashMap<>(256, 0.75f, false);
    private final LinkedHashMap<EntityBucketKey, MachineBucket> entityBuckets = new LinkedHashMap<>(128, 0.75f, false);
    // Long-window hot bulk summary buckets (COALESCE mode: merges bulk commodities into single x9999 rows)
    private final LinkedHashMap<BlockBucketKey, MachineBucket> hotBulkBlockBuckets = new LinkedHashMap<>(128, 0.75f, false);
    private final LinkedHashMap<EntityBucketKey, MachineBucket> hotBulkEntityBuckets = new LinkedHashMap<>(64, 0.75f, false);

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

    MachineContainerCoalescer(Supplier<FarmControlEngine> engine, LongSupplier clockMillis) {
        this.engine = engine;
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public static MachineContainerCoalescer active() {
        return RuntimeFarmControl.active().coalescer();
    }

    public static void setActive(MachineContainerCoalescer coalescer) {
        RuntimeFarmControl.active().setCoalescer(coalescer);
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

    private static boolean isValidSnapshotPair(String actor, World world, ItemStack[] before, ItemStack[] after) {
        return isCoalescedMachineActor(actor) && world != null && before != null && after != null;
    }

    private static <K, V> V evictOldestIfFull(LinkedHashMap<K, V> map, int maxCapacity) {
        if (map.size() < maxCapacity) {
            return null;
        }
        return map.pollFirstEntry().getValue();
    }

    private boolean shouldFlushImmediate(long totalAbsDelta, long createdAtMillis, long now, FarmControlConfig cfg) {
        return totalAbsDelta >= cfg.getContainerCoalescingMaxStackPerBatch()
                || (now - createdAtMillis) >= windowMillis(cfg);
    }

    public boolean recordBlockDelta(String actor, Location location, Material containerType, ItemStack[] before, ItemStack[] after, boolean bypassActorSwitch) {
        FarmControlConfig cfg = engine.get().config();
        World world = safeWorld(location);
        if (!isValidSnapshotPair(actor, world, before, after)) {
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

        MachineBucket toFlush = null;
        MachineBucket evicted = null;
        synchronized (blockBuckets) {
            MachineBucket bucket = blockBuckets.get(key);
            if (bucket == null) {
                evicted = evictOldestIfFull(blockBuckets, cfg.getContainerCoalescingMaxActiveContainers());
                bucket = MachineBucket.block(actor, containerType, world, bx, by, bz, now, blockSequence.getAndIncrement());
                blockBuckets.put(key, bucket);
            }
            bucket.merge(deltas, now);
            if (shouldFlushImmediate(bucket.totalAbsDelta, bucket.createdAtMillis, now, cfg)) {
                blockBuckets.remove(key);
                toFlush = bucket;
            }
        }

        if (evicted != null) {
            emit(evicted);
        }
        if (toFlush != null) {
            emit(toFlush);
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
        if (entityUuid == null || !isValidSnapshotPair(actor, world, before, after)) {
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

        MachineBucket toFlush = null;
        MachineBucket evicted = null;
        synchronized (entityBuckets) {
            MachineBucket bucket = entityBuckets.get(key);
            if (bucket == null) {
                int maxEntities = Math.max(512, cfg.getContainerCoalescingMaxActiveContainers() / 2);
                evicted = evictOldestIfFull(entityBuckets, maxEntities);
                bucket = MachineBucket.entity(actor, entityUuid, entityType, world, location, now, entitySequence.getAndIncrement());
                entityBuckets.put(key, bucket);
            }
            else {
                bucket.move(world, location);
            }
            bucket.merge(deltas, now);
            if (shouldFlushImmediate(bucket.totalAbsDelta, bucket.createdAtMillis, now, cfg)) {
                entityBuckets.remove(key);
                toFlush = bucket;
            }
        }

        if (evicted != null) {
            emit(evicted);
        }
        if (toFlush != null) {
            emit(toFlush);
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
        long hotMaxWindowMillis = hotWindowMillis(cfg);

        Expiry normal = new Expiry(now, windowMillis, 0L);
        Expiry hot = new Expiry(now, hotMaxWindowMillis, windowMillis);
        return flushExpiredBlocks(normal) + flushExpiredEntities(normal)
                + flushExpiredBlocks(hot) + flushExpiredEntities(hot);
    }

    private record Expiry(long now, long maxAge, long idle) {
        boolean hot() { return idle > 0L; }

        <K> boolean due(K key, MachineBucket bucket, Map<K, MachineBucket> normal) {
            if (now - bucket.createdAtMillis >= maxAge) return true;
            if (!hot() || now - bucket.lastUpdatedMillis < idle) return false;
            synchronized (normal) {
                return !normal.containsKey(key);
            }
        }
    }

    private int flushExpiredBlocks(Expiry expiry) {
        var buckets = expiry.hot() ? hotBulkBlockBuckets : blockBuckets;
        Set<BlockCoord> coords = new LinkedHashSet<>();
        synchronized (buckets) {
            for (var entry : buckets.entrySet()) {
                BlockBucketKey key = entry.getKey();
                if (expiry.due(key, entry.getValue(), blockBuckets)) {
                    coords.add(new BlockCoord(key.worldUid(), key.x(), key.y(), key.z()));
                }
                else if (!expiry.hot()) break;
            }
        }
        int[] flushed = { 0 };
        for (BlockCoord coord : coords) {
            try {
                HopperTransactionUtils.synchronizeLocation(coord.worldUid(), coord.x(), coord.y(), coord.z(), () -> {
                    // Recheck under the location lock: a boundary may have replaced the bucket since the scan.
                    var ready = takeBlocks(buckets, coord, expiry);
                    flushed[0] += ready.size();
                    for (MachineBucket bucket : ready) safeEmit(bucket, expiry.hot());
                });
            }
            catch (Throwable t) {
                ErrorReporter.report(t);
            }
        }
        return flushed[0];
    }

    private int flushExpiredEntities(Expiry expiry) {
        var buckets = expiry.hot() ? hotBulkEntityBuckets : entityBuckets;
        List<MachineBucket> ready = new ArrayList<>();
        synchronized (buckets) {
            var it = buckets.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                if (expiry.due(entry.getKey(), entry.getValue(), entityBuckets)) {
                    ready.add(entry.getValue());
                    it.remove();
                }
                else if (!expiry.hot()) break;
            }
        }
        for (MachineBucket bucket : ready) safeEmit(bucket, expiry.hot());
        return ready.size();
    }

    private void safeEmit(MachineBucket bucket, boolean hot) {
        try {
            if (hot) emitSummary(bucket);
            else emit(bucket);
        }
        catch (Throwable t) {
            ErrorReporter.report(t);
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
        BlockCoord coord = new BlockCoord(worldUid, x, y, z);
        HopperTransactionUtils.synchronizeLocation(worldUid, x, y, z, () -> {
            for (MachineBucket bucket : takeBlocks(blockBuckets, coord, null)) safeEmit(bucket, false);
            // Normal flushes can feed the hot map; read it only after the normal emissions.
            for (MachineBucket bucket : takeBlocks(hotBulkBlockBuckets, coord, null)) safeEmit(bucket, true);
        });
    }

    private List<MachineBucket> takeBlocks(Map<BlockBucketKey, MachineBucket> buckets, BlockCoord coord, Expiry expiry) {
        List<MachineBucket> matching;
        synchronized (buckets) {
            if (buckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                BlockBucketKey key = new BlockBucketKey(coord.worldUid(), coord.x(), coord.y(), coord.z(), actor);
                MachineBucket bucket = buckets.get(key);
                if (bucket != null && (expiry == null || expiry.due(key, bucket, blockBuckets))) {
                    matching.add(buckets.remove(key));
                }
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
        for (MachineBucket bucket : takeEntities(entityBuckets, entityUuid)) safeEmit(bucket, false);
        for (MachineBucket bucket : takeEntities(hotBulkEntityBuckets, entityUuid)) safeEmit(bucket, true);
    }

    private static List<MachineBucket> takeEntities(Map<EntityBucketKey, MachineBucket> buckets, UUID entityUuid) {
        List<MachineBucket> matching;
        synchronized (buckets) {
            if (buckets.isEmpty()) return List.of();
            matching = new ArrayList<>(2);
            for (String actor : MACHINE_ACTORS) {
                MachineBucket bucket = buckets.remove(new EntityBucketKey(entityUuid, actor));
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
        collectWorldBlocks(blockBuckets, worldUid, coords);
        collectWorldBlocks(hotBulkBlockBuckets, worldUid, coords);
        for (BlockCoord c : coords) flushBlockCoordinates(c.worldUid(), c.x(), c.y(), c.z());
        flushWorldEntities(entityBuckets, worldUid, false);
        flushWorldEntities(hotBulkEntityBuckets, worldUid, true);
    }

    private static void collectWorldBlocks(Map<BlockBucketKey, MachineBucket> buckets, UUID world, Set<BlockCoord> coords) {
        synchronized (buckets) {
            for (BlockBucketKey key : buckets.keySet()) {
                if (world.equals(key.worldUid())) coords.add(new BlockCoord(world, key.x(), key.y(), key.z()));
            }
        }
    }

    private void flushWorldEntities(Map<EntityBucketKey, MachineBucket> buckets, UUID world, boolean hot) {
        List<MachineBucket> ready = new ArrayList<>();
        synchronized (buckets) {
            var it = buckets.values().iterator();
            while (it.hasNext()) {
                MachineBucket bucket = it.next();
                if (world.equals(bucket.worldUid)) {
                    ready.add(bucket);
                    it.remove();
                }
            }
        }
        for (MachineBucket bucket : ready) safeEmit(bucket, hot);
    }

    public void flushAll() {
        drain(blockBuckets, false);
        drain(entityBuckets, false);
        drain(hotBulkBlockBuckets, true);
        drain(hotBulkEntityBuckets, true);
    }

    private void drain(Map<?, MachineBucket> buckets, boolean hot) {
        List<MachineBucket> ready;
        synchronized (buckets) {
            ready = new ArrayList<>(buckets.values());
            buckets.clear();
        }
        for (MachineBucket bucket : ready) safeEmit(bucket, hot);
    }

    private static int size(Map<?, MachineBucket> buckets) {
        synchronized (buckets) {
            return buckets.size();
        }
    }

    public int activeBlockBucketCount() {
        return size(blockBuckets) + size(hotBulkBlockBuckets);
    }

    public int activeEntityBucketCount() {
        return size(entityBuckets) + size(hotBulkEntityBuckets);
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

    private void emit(MachineBucket bucket) {
        if (bucket.netDeltas.isEmpty()) return;
        FarmControlEngine current = engine.get();
        FarmControlConfig config = current.config();
        int x = bucket.blockX(), y = bucket.blockY(), z = bucket.blockZ();
        Decision decision = current.evaluateMachineContainer(bucket.actor, bucket.worldName, x, y, z);
        MachineDeltas deltas = MachineDeltas.partition(bucket, decision, config);
        if (deltas.suppressed() > 0) {
            totalSuppressedItems.addAndGet(deltas.suppressed());
            current.recordContainerSuppression(bucket.worldName, x, y, z, bucket.actor);
        }
        if (deltas.bulkCount() > 0) {
            totalHotCoalescedItems.addAndGet(deltas.bulkCount());
            current.recordContainerCoalescing(bucket.worldName, x, y, z, bucket.actor);
            if (bucket.entityUuid != null) {
                var key = new EntityBucketKey(bucket.entityUuid, bucket.actor);
                accumulateBulk(hotBulkEntityBuckets, key, bucket, deltas.bulk(), config, entitySequence);
            }
            else if (bucket.worldUid != null) {
                var key = new BlockBucketKey(bucket.worldUid, x, y, z, bucket.actor);
                accumulateBulk(hotBulkBlockBuckets, key, bucket, deltas.bulk(), config, blockSequence);
            }
        }
        publish(bucket, deltas);
    }

    private <K> void accumulateBulk(LinkedHashMap<K, MachineBucket> buckets, K key, MachineBucket source,
            List<ItemDelta> deltas, FarmControlConfig config, AtomicLong sequence) {
        long now = clockMillis.getAsLong();
        MachineBucket evicted = null;
        MachineBucket ready = null;
        synchronized (buckets) {
            MachineBucket hot = buckets.get(key);
            if (hot == null) {
                evicted = evictOldestIfFull(buckets, config.getContainerCoalescingMaxActiveContainers());
                hot = source.nextWindow(now, sequence.getAndIncrement());
                buckets.put(key, hot);
            }
            else if (source.entityUuid != null) {
                hot.copyPosition(source);
            }
            hot.merge(deltas, now);
            if (hot.reachedSummaryLimit(config.getContainerCoalescingHotSummaryMaxAmount())
                    || now - hot.createdAtMillis >= hotWindowMillis(config)) {
                ready = buckets.remove(key);
            }
        }
        if (evicted != null) emitSummary(evicted);
        if (ready != null) emitSummary(ready);
    }

    private void emitSummary(MachineBucket bucket) {
        if (bucket.netDeltas.isEmpty()) return;
        publish(bucket, MachineDeltas.summary(bucket, engine.get().config().getContainerCoalescingHotSummaryMaxAmount()));
    }

    private void publish(MachineBucket bucket, MachineDeltas deltas) {
        if (deltas.isEmpty()) return;
        Location location = bucket.resolveLocation();
        if (location == null) return;
        if (bucket.entityUuid == null) {
            BlockContainerSink sink = blockSink;
            if (sink == null) return;
            sink.emit(bucket.actor, location, bucket.containerType, deltas.before(), deltas.after());
        }
        else {
            EntityContainerSink sink = entitySink;
            if (sink == null) return;
            sink.emit(bucket.actor, bucket.entityUuid, bucket.entityType, location, deltas.before(), deltas.after());
        }
        totalFlushedBatches.incrementAndGet();
    }

    public static List<ItemDelta> computeDeltas(ItemStack[] before, ItemStack[] after) {
        return MachineDeltas.compute(before, after);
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

    private record BlockCoord(UUID worldUid, int x, int y, int z) {
    }

    private record BlockBucketKey(UUID worldUid, int x, int y, int z, String actor) {
    }

    private record EntityBucketKey(UUID entityUuid, String actor) {
    }
}
