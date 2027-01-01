package net.coreprotect.thread;

import java.time.LocalDateTime;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

import com.github.benmanes.caffeine.cache.Cache;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.CommandThrottle;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.config.MemoryConfig;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.listener.block.BlockFadeListener;
import net.coreprotect.listener.player.PlayerDropItemListener;
import net.coreprotect.listener.player.PlayerInteractListener;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ErrorReporter;

import top.minesunshineone.hyperprotect.config.MemoryPolicy;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer;

/**
 * Bounded heap-proportional runtime caches backed by Caffeine LRU/TTL caches
 * and primitive {@code long}-packed block coordinate keys to eliminate Old Gen bloat.
 */
public class CacheHandler implements Runnable {

    private static final long HOPPER_CACHE_TTL_MILLIS = 60_000L;
    private static final long THROTTLE_CACHE_TTL_MILLIS = 60_000L;
    static final int POSTGRES_MAINTENANCE_INTERVAL_TICKS = 21_600; // 6 hours

    // Keep public cache fields compatible without sharing the actual data between runtimes.
    public static Map<String, Object[]> lookupCache = new RuntimeCacheView<>(c -> c.lookupCache.asMap());
    public static Map<String, Object[]> breakCache = new RuntimeCacheView<>(c -> c.breakCache.asMap());
    public static Map<String, Object[]> interactCache = new RuntimeCacheView<>(c -> c.interactCache.asMap());
    public static Map<String, Object[]> entityCache = new RuntimeCacheView<>(c -> c.entityCache.asMap());
    public static ConcurrentMap<String, Object[]> pistonCache = new RuntimeCacheView<>(c -> c.pistonCache.asMap());
    public static ConcurrentMap<String, Object[]> spreadCache = new RuntimeCacheView<>(c -> c.spreadCache.asMap());
    public static ConcurrentMap<String, int[]> containerDuplicateCache = new RuntimeCacheView<>(c -> c.containerDuplicateCache.asMap());
    public static ConcurrentMap<String, int[]> flowDuplicateCache = new RuntimeCacheView<>(c -> c.flowDuplicateCache.asMap());
    public static ConcurrentMap<String, int[]> bonemealDuplicateCache = new RuntimeCacheView<>(c -> c.bonemealDuplicateCache.asMap());
    public static ConcurrentMap<String, int[]> entityKillDuplicateCache = new RuntimeCacheView<>(c -> c.entityKillDuplicateCache.asMap());
    public static ConcurrentMap<String, Object[]> redstoneCache = new RuntimeCacheView<>(c -> c.redstoneCache.asMap());
    public static ConcurrentMap<String, Object[]> fallingBlockSpawnCache = new RuntimeCacheView<>(c -> c.fallingBlockSpawnCache.asMap());

    public record BlockSourceEntry(long lastUpdatedMillis, long originTimestampMillis, String actor, Material material) {
        public boolean hasFreshPlayer(long now, long maxAge) {
            return actor != null && !actor.isEmpty() && !actor.startsWith("#") && originTimestampMillis > 0
                    && originTimestampMillis <= now && now - originTimestampMillis <= maxAge;
        }

        public boolean isFire() {
            return material == Material.FIRE || material == Material.SOUL_FIRE;
        }

        public Object[] toLegacyArray() {
            return new Object[] { lastUpdatedMillis, actor, material, originTimestampMillis };
        }
    }

    private final CoreProtectRuntime owner;
    private final RuntimeCaches caches;
    private volatile boolean cancelled;

    public CacheHandler() {
        this(CoreProtectRuntime.active());
    }

    private CacheHandler(CoreProtectRuntime owner) {
        this.owner = owner;
        this.caches = owner.caches();
    }

    private static RuntimeCaches active() {
        return CoreProtectRuntime.active().caches();
    }

    static double computeCacheScale(long maxHeapBytes) {
        return MemoryPolicy.AUTO.cache().bytes(maxHeapBytes) / (16.0 * MemoryConfig.MIB);
    }

    public static double activeCacheScale() {
        return active().scale();
    }

    public static void applyMemoryConfig(MemoryConfig memoryConfig) {
        if (memoryConfig != null) active().resize(memoryConfig);
    }

    /**
     * Packs a full-range Minecraft block coordinate ({@code ±33,554,431} X/Z, {@code -2048..2047} Y)
     * into a single primitive {@code long} with zero collision.
     */
    public static long packBlockPos(int x, int y, int z) {
        return (((long) (x & 0x3FFFFFF)) << 38)
                | (((long) (z & 0x3FFFFFF)) << 12)
                | ((long) ((y + 2048) & 0xFFF));
    }

    public static void startThread() {
        CoreProtectRuntime owner = CoreProtectRuntime.active();
        RuntimeCaches caches = owner.caches();
        synchronized (caches.workerLock) {
            if (caches.thread != null && caches.thread.isAlive() && !caches.handler.cancelled) {
                return;
            }
            CacheHandler handler = new CacheHandler(owner);
            Thread cacheThread = new Thread(handler, "HyperProtect-Cache");
            cacheThread.setDaemon(true);
            caches.handler = handler;
            caches.thread = cacheThread;
            cacheThread.start();
        }
    }

    public static void stopThread(long timeoutMillis) {
        stopThread(CoreProtectRuntime.active(), timeoutMillis);
    }

    public static void stopThread(CoreProtectRuntime owner, long timeoutMillis) {
        RuntimeCaches caches = owner.initializedCaches();
        if (caches == null) return;
        Thread cacheThread;
        synchronized (caches.workerLock) {
            cacheThread = caches.thread;
            if (caches.handler != null) caches.handler.cancelled = true;
            caches.thread = null;
            caches.handler = null;
            caches.sources.clear();
        }
        if (owner == CoreProtectRuntime.installed()) BlockFadeListener.clearBrittleIceCache();
        if (cacheThread == null) {
            return;
        }

        cacheThread.interrupt();
        long boundedTimeout = Math.max(0L, timeoutMillis);
        if (boundedTimeout == 0L) {
            return;
        }

        boolean callerInterrupted = Thread.interrupted();
        try {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeout);
            while (cacheThread.isAlive()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
                int nanos = (int) (remainingNanos - TimeUnit.MILLISECONDS.toNanos(millis));
                try {
                    if (millis > 0L || nanos > 0) {
                        cacheThread.join(millis, nanos);
                    }
                }
                catch (InterruptedException e) {
                    callerInterrupted = true;
                    if (cacheThread.isAlive()) {
                        cacheThread.interrupt();
                    }
                }
            }
        }
        finally {
            if (callerInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static String locationKey(Location location) {
        if (location == null || location.getWorld() == null) {
            return "";
        }
        return locationKey(location.getWorld(), location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    public static String locationKey(World world, int x, int y, int z) {
        return world.getUID() + ":" + x + ":" + y + ":" + z;
    }

    public static void clearWorld(UUID worldUid) {
        if (worldUid != null) active().sources.retire(worldUid);
    }

    public static void retireWorld(World world) {
        if (world == null) return;
        RuntimeCaches caches = active();
        caches.sources.retire(world);
        // Legacy lookup fallback is keyed by numeric world ID rather than by World instance.
        Integer id = ConfigHandler.worlds.get(world.getName());
        if (id != null) {
            String suffix = "." + id;
            caches.lookupCache.asMap().keySet().removeIf(key -> key.endsWith(suffix));
        }
    }

    /**
     * Records a brand-new block source (e.g., player emptying a bucket or placing sand),
     * stamping a fresh non-renewable {@code originTimestampMillis}.
     */
    public static void recordBlockSource(World world, int x, int y, int z, String actor, Material material) {
        if (world == null) {
            return;
        }
        long now = System.currentTimeMillis();
        active().sources.put(world, packBlockPos(x, y, z), new BlockSourceEntry(now, now, actor, material));
    }

    /**
     * Propagates an existing liquid/flow attribution while preserving its original
     * {@code originTimestampMillis} (fixes B6 infinite TTL renewal).
     */
    public static void propagateBlockSource(World world, int x, int y, int z, String actor, Material material, long originTimestampMillis) {
        if (world == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long origin = originTimestampMillis > 0L ? originTimestampMillis : now;
        active().sources.put(world, packBlockPos(x, y, z), new BlockSourceEntry(now, origin, actor, material));
    }

    public static void clearLiquidSource(World world, int x, int y, int z) {
        if (world == null) {
            return;
        }
        Cache<Long, BlockSourceEntry> cache = active().sources.existing(world);
        if (cache != null) cache.asMap().computeIfPresent(packBlockPos(x, y, z), (key, e) ->
                e.material() == Material.WATER || e.material() == Material.LAVA ? null : e);
    }

    public static void clearFireSource(World world, int x, int y, int z) {
        if (world == null) {
            return;
        }
        Cache<Long, BlockSourceEntry> cache = active().sources.existing(world);
        if (cache != null) cache.asMap().computeIfPresent(packBlockPos(x, y, z), (key, entry) -> entry.isFire() ? null : entry);
    }

    public static BlockSourceEntry getBlockSourceEntry(World world, int x, int y, int z) {
        if (world == null) {
            return null;
        }
        Cache<Long, BlockSourceEntry> worldCache = active().sources.existing(world);
        return worldCache == null ? null : worldCache.getIfPresent(packBlockPos(x, y, z));
    }

    public static Object[] getBlockSource(World world, int x, int y, int z) {
        if (world == null) {
            return null;
        }
        BlockSourceEntry entry = getBlockSourceEntry(world, x, y, z);
        if (entry != null) {
            return entry.toLegacyArray();
        }

        if (!active().isWorldActive(world)) return null;
        String worldName = world.getName();
        Integer worldId = worldName == null ? null : ConfigHandler.worlds.get(worldName);
        return worldId == null ? null : lookupCache.get(x + "." + y + "." + z + "." + worldId);
    }

    public static String getBlockSourceActor(World world, int x, int y, int z) {
        BlockSourceEntry entry = getBlockSourceEntry(world, x, y, z);
        if (entry != null) {
            return entry.actor() != null ? entry.actor() : "";
        }
        Object[] source = getBlockSource(world, x, y, z);
        return source != null && source[1] instanceof String ? (String) source[1] : "";
    }

    public static void clearBlockSources() {
        active().sources.clear();
    }

    public static boolean shouldSuppressRepeat(ConcurrentMap<String, int[]> cache, String cacheId, int threshold, int resetWindowSeconds) {
        if (cache == null || cacheId == null || cacheId.isEmpty() || threshold <= 0) {
            return false;
        }

        final int timestamp = (int) (System.currentTimeMillis() / 1000L);
        final boolean[] suppress = new boolean[1];
        cache.compute(cacheId, (key, value) -> {
            if (value == null) {
                suppress[0] = false;
                return new int[] { timestamp, 1 };
            }

            int previousTime = value[0];
            int previousCount = value[1];
            int count = (timestamp - previousTime <= resetWindowSeconds) ? (previousCount + 1) : 1;
            if (count > (threshold + 1)) {
                count = threshold + 1;
            }

            value[0] = timestamp;
            value[1] = count;
            suppress[0] = count > threshold;
            return value;
        });

        return suppress[0];
    }

    private boolean isCurrentWorker() {
        return !cancelled && CoreProtectRuntime.installed() == owner && owner.caches() == caches;
    }

    private void dispatchMaintenance(Runnable task) {
        Scheduler.runTaskAsynchronously(CoreProtect.getInstance(), () -> {
            if (isCurrentWorker()) task.run();
        });
    }

    @Override
    public void run() {
        try {
            int tick = 0;
            while (isCurrentWorker() && ConfigHandler.serverRunning && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000);
                    if (!isCurrentWorker() || !ConfigHandler.serverRunning || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    tick++;

                    // Never run catalog sampling or partition DDL on the expiry worker or a Folia region thread.
                    dispatchPeriodicPostgresMaintenance(tick, ConfigHandler.databaseType,
                            this::dispatchMaintenance);
                    if (tick % 60 == 0) {
                        Database.dispatchColdMergeIfDue(System.currentTimeMillis() / 1000L,
                                this::dispatchMaintenance);
                    }
                    MachineContainerCoalescer.active().flushExpired();

                    if (tick % 5 == 0) {
                        owner.databaseResources().maintenance().dispatchDailyAutoPurge(LocalDateTime.now(), this::dispatchMaintenance);
                        cleanupDispenserCache();
                        cleanupPopulatedChunks();
                        cleanupHopperCaches();
                        cleanupThrottleCaches();
                        long now = System.currentTimeMillis();
                        PlayerDropItemListener.clearExpiredAttributions(now);
                        PlayerInteractListener.clearExpiredInspectorEvents(now);
                        BlockFadeListener.clearExpiredBrittleIceCache(now);
                        EntitySpawnTracking.checkpointTrackedEntitySections();
                    }

                    if (tick % 15 == 0) {
                        caches.cleanUp();
                        cleanupEntityBlockMapper();
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }
        }
        finally {
            synchronized (caches.workerLock) {
                if (caches.thread == Thread.currentThread()) {
                    caches.thread = null;
                    caches.handler = null;
                }
            }
        }
    }

    static void dispatchPeriodicPostgresMaintenance(int tick, DatabaseType databaseType, Consumer<Runnable> asyncExecutor) {
        if (tick <= 0 || tick % POSTGRES_MAINTENANCE_INTERVAL_TICKS != 0 || databaseType == null || asyncExecutor == null) {
            return;
        }
        if (databaseType == DatabaseType.POSTGRESQL_TIMESCALEDB) {
            asyncExecutor.accept(Database::refreshAutoHotWindow);
        }
        else if (databaseType == DatabaseType.POSTGRESQL) {
            asyncExecutor.accept(Database::ensureNativePartitions);
        }
        Config global = Config.getGlobal();
        dispatchPeriodicAutoPurge(tick, databaseType, global.autoPurgeRetentionSeconds(), asyncExecutor);
    }

    public static void dispatchPeriodicAutoPurge(int tick, DatabaseType databaseType, long retentionSeconds, Consumer<Runnable> asyncExecutor) {
        if (tick <= 0 || tick % POSTGRES_MAINTENANCE_INTERVAL_TICKS != 0
                || databaseType == null
                || retentionSeconds < Config.MIN_AUTO_PURGE_RETENTION_SECONDS
                || asyncExecutor == null) {
            return;
        }
        Config scheduled = Config.getGlobal();
        if (scheduled.AUTO_PURGE_POLICY.dailyAt() != null) return;
        asyncExecutor.accept(() -> {
            if (scheduled == Config.getGlobal()) Database.runAutoPurgeIfEnabled();
        });
    }

    private static void cleanupEntityBlockMapper() {
        long cutoff = System.currentTimeMillis() / 1000L - 60L;
        ConfigHandler.entityBlockMapper.values().removeIf(value -> {
            try {
                if (value == null || value.length == 0) {
                    return true;
                }
                long time = (value[0] instanceof Long) ? ((Long) value[0]) / 1000L : ((Number) value[0]).longValue();
                return time < cutoff;
            }
            catch (Exception e) {
                return true;
            }
        });
    }

    public static void cleanupDuplicateCache(ConcurrentMap<String, int[]> cache, int scanTimeSeconds) {
        if (cache == null) {
            return;
        }
        int timestamp = (int) (System.currentTimeMillis() / 1000L) - scanTimeSeconds;
        cache.forEach((key, value) -> {
            if (isDuplicateExpired(value, timestamp)) {
                cache.computeIfPresent(key, (currentKey, currentValue) -> isDuplicateExpired(currentValue, timestamp) ? null : currentValue);
            }
        });
    }

    private static boolean isDuplicateExpired(int[] value, int cutoff) {
        return value.length == 0 || value[0] < cutoff;
    }

    public static void cleanupPopulatedChunks() {
        long expired = (System.currentTimeMillis() / 1000L) - 240;
        for (UUID worldId : ConfigHandler.populatedChunks.keySet()) {
            ConfigHandler.populatedChunks.computeIfPresent(worldId, (key, chunks) -> {
                chunks.values().removeIf(populatedAt -> populatedAt == null || populatedAt < expired);
                return chunks.isEmpty() ? null : chunks;
            });
        }
    }

    public static void cleanupHopperCaches() {
        long currentTime = System.currentTimeMillis();
        evictExpiredHopperMap(ConfigHandler.hopperSuccess, currentTime);
        evictExpiredHopperMap(ConfigHandler.hopperAbort, currentTime);
    }

    private static void evictExpiredHopperMap(ConcurrentHashMap<String, Object[]> map, long currentTime) {
        map.values().removeIf(data -> {
            if (data == null || data.length < 3 || !(data[2] instanceof Long)) {
                return true;
            }
            return (currentTime - (Long) data[2]) > HOPPER_CACHE_TTL_MILLIS;
        });
    }

    public static void cleanupThrottleCaches() {
        long idleThresholdNanos = TimeUnit.MILLISECONDS.toNanos(THROTTLE_CACHE_TTL_MILLIS);
        CommandThrottle.pruneExpired(idleThresholdNanos);
    }

    private void cleanupDispenserCache() {
        try {
            long currentTime = System.currentTimeMillis();
            long expiryTime = 5000;

            Iterator<Entry<String, ConcurrentHashMap<String, Long>>> locationIterator = ConfigHandler.dispenserNoChange.entrySet().iterator();
            while (locationIterator.hasNext()) {
                Entry<String, ConcurrentHashMap<String, Long>> locationEntry = locationIterator.next();
                ConcurrentHashMap<String, Long> eventMap = locationEntry.getValue();

                if (eventMap.isEmpty()) {
                    locationIterator.remove();
                    continue;
                }

                Iterator<Entry<String, Long>> eventIterator = eventMap.entrySet().iterator();
                while (eventIterator.hasNext()) {
                    Entry<String, Long> eventEntry = eventIterator.next();
                    if ((currentTime - eventEntry.getValue()) > expiryTime) {
                        eventIterator.remove();
                    }
                }

                if (eventMap.isEmpty()) {
                    locationIterator.remove();
                }
            }

            Iterator<Entry<String, Object[]>> pendingIterator = ConfigHandler.dispenserPending.entrySet().iterator();
            while (pendingIterator.hasNext()) {
                Entry<String, Object[]> entry = pendingIterator.next();
                Object[] data = entry.getValue();
                if (data != null && data.length > 1) {
                    long timestamp = (long) data[1];
                    if ((currentTime - timestamp) > expiryTime) {
                        pendingIterator.remove();
                    }
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }
}
