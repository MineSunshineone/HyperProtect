package net.coreprotect.thread;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.bukkit.World;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import net.coreprotect.config.MemoryConfig;

/** Lazily created per runtime. Caches are registered with their base capacities for live resizing. */
public final class RuntimeCaches {
    private record ManagedCache(Cache<?, ?> cache, long baseEntries) {}

    private final List<ManagedCache> managed = new ArrayList<>();
    private volatile double scale = CacheHandler.computeCacheScale(Runtime.getRuntime().maxMemory());
    final WorldBlockSources sources = new WorldBlockSources(scaledCap(32_768));
    final Object workerLock = new Object();
    Thread thread;
    CacheHandler handler;

    final Cache<String, Object[]> lookupCache = bounded(32_768, 30, TimeUnit.SECONDS);
    final Cache<String, Object[]> breakCache = bounded(32_768, 30, TimeUnit.SECONDS);
    final Cache<String, Object[]> interactCache = bounded(16_384, 10, TimeUnit.SECONDS);
    final Cache<String, Object[]> entityCache = bounded(32_768, 60, TimeUnit.MINUTES);
    final Cache<String, Object[]> pistonCache = bounded(16_384, 30, TimeUnit.SECONDS);
    final Cache<String, Object[]> spreadCache = bounded(32_768, 30, TimeUnit.MINUTES);
    final Cache<String, int[]> containerDuplicateCache = bounded(16_384, 30, TimeUnit.MINUTES);
    final Cache<String, int[]> flowDuplicateCache = bounded(16_384, 15, TimeUnit.MINUTES);
    final Cache<String, int[]> bonemealDuplicateCache = bounded(16_384, 15, TimeUnit.MINUTES);
    final Cache<String, int[]> entityKillDuplicateCache = bounded(16_384, 15, TimeUnit.MINUTES);
    final Cache<String, Object[]> redstoneCache = bounded(16_384, 5, TimeUnit.SECONDS);
    final Cache<String, Object[]> fallingBlockSpawnCache = bounded(16_384, 30, TimeUnit.SECONDS);

    private <V> Cache<String, V> bounded(long entries, long ttl, TimeUnit unit) {
        Cache<String, V> cache = Caffeine.newBuilder().maximumSize(scaledCap(entries)).expireAfterWrite(ttl, unit).build();
        managed.add(new ManagedCache(cache, entries));
        return cache;
    }

    private long scaledCap(long entries) {
        return Math.max(2048L, Math.min(1_048_576L, Math.round(entries * scale)));
    }

    double scale() {
        return scale;
    }

    synchronized void resize(MemoryConfig config) {
        scale = config.cacheScale();
        for (ManagedCache entry : managed) {
            entry.cache().policy().eviction().ifPresent(policy -> policy.setMaximum(scaledCap(entry.baseEntries())));
        }
        sources.resize(scaledCap(32_768));
    }

    void cleanUp() {
        for (ManagedCache entry : managed) {
            entry.cache().cleanUp();
        }
        sources.cleanUp();
    }

    public boolean isWorldActive(World world) {
        return sources.isActive(world);
    }
}
