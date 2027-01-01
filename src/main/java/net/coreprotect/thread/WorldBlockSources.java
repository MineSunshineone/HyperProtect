package net.coreprotect.thread;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.bukkit.World;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import net.coreprotect.thread.CacheHandler.BlockSourceEntry;

/** Weak keys use world identity, so reloading the same UUID never reuses a retired cache. */
final class WorldBlockSources {
    private record Sources(Cache<Long, BlockSourceEntry> entries) {}
    private static final Sources RETIRED = new Sources(null);
    private final Cache<World, Sources> worlds = Caffeine.newBuilder().weakKeys().build();
    private volatile long maximum;

    WorldBlockSources(long maximum) {
        this.maximum = maximum;
    }

    boolean isActive(World world) {
        return world != null && worlds.getIfPresent(world) != RETIRED;
    }

    void retire(World world) {
        // Keep a tombstone only while something (e.g. a delayed task) still holds this World.
        worlds.put(world, RETIRED);
    }

    void retire(UUID id) {
        worlds.asMap().keySet().forEach(world -> {
            if (id.equals(world.getUID())) retire(world);
        });
    }

    void put(World world, long key, BlockSourceEntry entry) {
        Sources sources = worlds.get(world, ignored -> new Sources(Caffeine.newBuilder()
                .maximumSize(maximum).expireAfterWrite(600, TimeUnit.SECONDS).build()));
        if (sources != RETIRED) sources.entries().put(key, entry);
    }

    Cache<Long, BlockSourceEntry> existing(World world) {
        Sources sources = worlds.getIfPresent(world);
        return sources == null ? null : sources.entries();
    }

    void clear() {
        worlds.asMap().values().removeIf(sources -> sources != RETIRED);
    }

    void resize(long maximum) {
        this.maximum = maximum;
        forEachCache(cache -> cache.policy().eviction().ifPresent(policy -> policy.setMaximum(maximum)));
    }

    void cleanUp() {
        worlds.cleanUp();
        forEachCache(Cache::cleanUp);
    }

    private void forEachCache(Consumer<Cache<Long, BlockSourceEntry>> action) {
        for (Sources sources : worlds.asMap().values()) {
            if (sources != RETIRED) action.accept(sources.entries());
        }
    }
}
