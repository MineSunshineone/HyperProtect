package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.EntitySpawnTracking.LoadedEntityRadius;

final class LoadedEntityScanner {

    private static final int CHUNK_SCAN_BATCH_SIZE = 64;
    private static final int ENTITY_SCAN_BATCH_SIZE = 256;
    private static final long ENTITY_SCAN_TIMEOUT_SECONDS = 30L;

    private final EntityTracker tracker;

    LoadedEntityScanner(EntityTracker tracker) {
        this.tracker = tracker;
    }

    LoadedEntityRadius findLoadedEntities(Location location, Integer[] radius, Set<UUID> databaseCandidates) throws Exception {
        Set<UUID> inside = ConcurrentHashMap.newKeySet();
        Set<UUID> loadedCandidates = ConcurrentHashMap.newKeySet();
        if (location == null || location.getWorld() == null || radius == null) {
            return new LoadedEntityRadius(inside, loadedCandidates);
        }
        if (!ConfigHandler.isFolia && databaseCandidates.isEmpty() && tracker.trackedLocations.isEmpty()) {
            // Folia skips the startup entity sweep, so its scans can't rely on the tracked location cache being complete.
            return new LoadedEntityRadius(inside, loadedCandidates);
        }

        World world = location.getWorld();
        collectRecentlyUnloadedEntities(world, radius, databaseCandidates, inside, loadedCandidates);
        int minChunkX = radius[1] >> 4;
        int maxChunkX = radius[2] >> 4;
        int minChunkZ = radius[5] >> 4;
        int maxChunkZ = radius[6] >> 4;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ENTITY_SCAN_TIMEOUT_SECONDS);

        long[] chunks = chunksToScan(world, minChunkX, maxChunkX, minChunkZ, maxChunkZ, deadline);
        BiConsumer<UUID, Entity> collectCandidate = (uuid, entity) -> {
            loadedCandidates.add(uuid);
            if (tracker.isTracked(entity) && isWithinRadius(entity.getLocation(), world, radius)) {
                inside.add(uuid);
            }
        };
        if (ConfigHandler.isFolia) {
            scanFoliaChunks(world, chunks, radius, inside, deadline);
            scanLoadedEntities(databaseCandidates, collectCandidate, deadline);
        }
        else {
            scanLoadedEntities(databaseCandidates, collectCandidate, deadline);
            scanBukkitChunks(world, chunks, radius, inside, deadline);
        }

        return new LoadedEntityRadius(inside, loadedCandidates);
    }

    private long[] chunksToScan(World world, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, long deadline) throws Exception {
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            return new long[0];
        }
        long count = ((long) maxChunkX - minChunkX + 1) * ((long) maxChunkZ - minChunkZ + 1);
        long directGridCap = ConfigHandler.isFolia ? 4096L : CHUNK_SCAN_BATCH_SIZE;
        if (count <= directGridCap) {
            return buildChunkGrid(minChunkX, maxChunkX, minChunkZ, maxChunkZ, (int) count);
        }
        if (ConfigHandler.isFolia) {
            return collectTrackedChunksInBounds(world.getUID(), minChunkX, maxChunkX, minChunkZ, maxChunkZ);
        }
        return collectLoadedChunksInBounds(world, minChunkX, maxChunkX, minChunkZ, maxChunkZ, deadline);
    }

    private long[] buildChunkGrid(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, int count) {
        long[] chunks = new long[count];
        int index = 0;
        for (int x = minChunkX; x <= maxChunkX; x++) {
            for (int z = minChunkZ; z <= maxChunkZ; z++) {
                chunks[index++] = packChunkKey(x, z);
            }
        }
        return chunks;
    }

    private long[] collectTrackedChunksInBounds(UUID targetWorldId, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
        // Never call world.getLoadedChunks() on GlobalRegionScheduler under Folia.
        Set<Long> trackedChunks = new HashSet<>();
        for (TrackedLocation tl : tracker.trackedLocations.values()) {
            if (targetWorldId.equals(tl.worldId) && isChunkWithinBounds(tl.chunkX, tl.chunkZ, minChunkX, maxChunkX, minChunkZ, maxChunkZ)) {
                trackedChunks.add(packChunkKey(tl.chunkX, tl.chunkZ));
            }
        }
        long[] chunks = new long[trackedChunks.size()];
        int idx = 0;
        for (Long packed : trackedChunks) {
            chunks[idx++] = packed.longValue();
        }
        return chunks;
    }

    private long[] collectLoadedChunksInBounds(World world, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, long deadline) throws Exception {
        CompletableFuture<Chunk[]> completion = new CompletableFuture<>();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            try {
                completion.complete(world.getLoadedChunks());
            }
            catch (Exception e) {
                completion.completeExceptionally(e);
            }
        });
        await(completion, deadline);
        Chunk[] loadedChunks = completion.join();
        long[] chunks = new long[loadedChunks.length];
        int size = 0;
        for (Chunk chunk : loadedChunks) {
            int x = chunk.getX();
            int z = chunk.getZ();
            if (isChunkWithinBounds(x, z, minChunkX, maxChunkX, minChunkZ, maxChunkZ)) {
                chunks[size++] = packChunkKey(x, z);
            }
        }
        return Arrays.copyOf(chunks, size);
    }

    private boolean isChunkWithinBounds(int x, int z, int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ) {
        return x >= minChunkX && x <= maxChunkX && z >= minChunkZ && z <= maxChunkZ;
    }

    private long packChunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }

    void scanFoliaChunks(World world, long[] chunks, Integer[] radius, Set<UUID> inside, long deadline) throws Exception {
        List<CompletableFuture<Void>> pending = new ArrayList<>(CHUNK_SCAN_BATCH_SIZE);
        for (long chunk : chunks) {
            int chunkX = (int) (chunk >> 32);
            int chunkZ = (int) chunk;
            CompletableFuture<Void> completion = new CompletableFuture<>();
            pending.add(completion);
            Location chunkLocation = new Location(world, chunkX << 4, 0, chunkZ << 4);
            try {
                Scheduler.runTask(CoreProtect.getInstance(), () -> {
                    try {
                        collectLoadedEntities(world, chunkX, chunkZ, radius, inside);
                        completion.complete(null);
                    }
                    catch (Exception e) {
                        completion.completeExceptionally(e);
                    }
                }, chunkLocation);
            }
            catch (Exception e) {
                completion.completeExceptionally(e);
            }

            if (pending.size() == CHUNK_SCAN_BATCH_SIZE) {
                awaitAll(pending, deadline);
                pending.clear();
            }
        }
        awaitAll(pending, deadline);
    }

    private void scanBukkitChunks(World world, long[] chunks, Integer[] radius, Set<UUID> inside, long deadline) throws Exception {
        int[] chunkXs = new int[CHUNK_SCAN_BATCH_SIZE];
        int[] chunkZs = new int[CHUNK_SCAN_BATCH_SIZE];
        int batchSize = 0;
        for (long chunk : chunks) {
            int chunkX = (int) (chunk >> 32);
            int chunkZ = (int) chunk;
            chunkXs[batchSize] = chunkX;
            chunkZs[batchSize] = chunkZ;
            batchSize++;
            if (batchSize == CHUNK_SCAN_BATCH_SIZE) {
                scanBukkitChunkBatch(world, radius, inside, chunkXs, chunkZs, batchSize, deadline);
                batchSize = 0;
            }
        }
        if (batchSize > 0) {
            scanBukkitChunkBatch(world, radius, inside, chunkXs, chunkZs, batchSize, deadline);
        }
    }

    private void scanBukkitChunkBatch(World world, Integer[] radius, Set<UUID> inside, int[] chunkXs, int[] chunkZs, int batchSize, long deadline) throws Exception {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        try {
            Scheduler.runTask(CoreProtect.getInstance(), () -> {
                try {
                    for (int index = 0; index < batchSize; index++) {
                        collectLoadedEntities(world, chunkXs[index], chunkZs[index], radius, inside);
                    }
                    completion.complete(null);
                }
                catch (Exception e) {
                    completion.completeExceptionally(e);
                }
            });
        }
        catch (Exception e) {
            completion.completeExceptionally(e);
        }
        await(completion, deadline);
    }

    private void scanLoadedEntities(Collection<UUID> uuids, BiConsumer<UUID, Entity> visitor, long deadline) throws Exception {
        if (uuids.isEmpty()) {
            return;
        }
        UUID[] batch = new UUID[ENTITY_SCAN_BATCH_SIZE];
        int batchSize = 0;
        for (UUID uuid : uuids) {
            batch[batchSize++] = uuid;
            if (batchSize == ENTITY_SCAN_BATCH_SIZE) {
                scanLoadedEntityBatch(batch, batchSize, visitor, deadline);
                batchSize = 0;
            }
        }
        if (batchSize > 0) {
            scanLoadedEntityBatch(batch, batchSize, visitor, deadline);
        }
    }

    private void scanLoadedEntityBatch(UUID[] batch, int batchSize, BiConsumer<UUID, Entity> visitor, long deadline) throws Exception {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        try {
            CoreProtect plugin = CoreProtect.getInstance();
            Scheduler.runTask(plugin, () -> {
                try {
                    List<CompletableFuture<Void>> entityTasks = ConfigHandler.isFolia ? new ArrayList<>(batchSize) : List.of();
                    for (int index = 0; index < batchSize; index++) {
                        UUID uuid = batch[index];
                        Entity entity = Bukkit.getEntity(uuid);
                        if (entity == null) {
                            continue;
                        }
                        if (!ConfigHandler.isFolia) {
                            visitor.accept(uuid, entity);
                            continue;
                        }

                        CompletableFuture<Void> entityCompletion = new CompletableFuture<>();
                        entityTasks.add(entityCompletion);
                        boolean scheduled = PaperAdapter.ADAPTER.executeEntityTask(plugin, entity, () -> {
                            try {
                                visitor.accept(uuid, entity);
                                entityCompletion.complete(null);
                            }
                            catch (Exception e) {
                                entityCompletion.completeExceptionally(e);
                            }
                        }, () -> entityCompletion.complete(null));
                        if (!scheduled) {
                            entityCompletion.complete(null);
                        }
                    }
                    completeWhenAll(entityTasks, completion);
                }
                catch (Exception e) {
                    completion.completeExceptionally(e);
                }
            });
        }
        catch (Exception e) {
            completion.completeExceptionally(e);
        }
        await(completion, deadline);
    }

    private void completeWhenAll(List<CompletableFuture<Void>> pending, CompletableFuture<Void> completion) {
        CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0])).whenComplete((ignored, throwable) -> {
            if (throwable == null) {
                completion.complete(null);
            }
            else {
                completion.completeExceptionally(throwable);
            }
        });
    }

    private void awaitAll(List<CompletableFuture<Void>> pending, long deadline) throws Exception {
        if (!pending.isEmpty()) {
            await(CompletableFuture.allOf(pending.toArray(new CompletableFuture<?>[0])), deadline);
        }
    }

    private void await(CompletableFuture<?> completion, long deadline) throws Exception {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0L) {
            throw new TimeoutException("Timed out scanning loaded tracked entities");
        }
        completion.get(remaining, TimeUnit.NANOSECONDS);
    }

    Map<UUID, Location> findLoadedLocations(Collection<UUID> uuids) throws Exception {
        Map<UUID, Location> locations = new ConcurrentHashMap<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ENTITY_SCAN_TIMEOUT_SECONDS);
        scanLoadedEntities(uuids, (uuid, entity) -> {
            if (tracker.isTracked(entity)) {
                locations.put(uuid, entity.getLocation());
            }
        }, deadline);
        return locations;
    }

    private void collectLoadedEntities(World world, int chunkX, int chunkZ, Integer[] radius, Set<UUID> result) {
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }

        for (Entity entity : world.getChunkAt(chunkX, chunkZ).getEntities()) {
            if (tracker.isTracked(entity) && isWithinRadius(entity.getLocation(), world, radius)) {
                result.add(entity.getUniqueId());
            }
        }
    }

    private void collectRecentlyUnloadedEntities(World world, Integer[] radius, Set<UUID> databaseCandidates, Set<UUID> inside, Set<UUID> overriddenCandidates) {
        tracker.scheduleCleanup();
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, TrackedLocation> entry : tracker.trackedLocations.entrySet()) {
            TrackedLocation tracked = entry.getValue();
            if (tracked.isLoaded()) {
                continue;
            }
            if (tracked.isExpired(now)) {
                tracker.trackedLocations.remove(entry.getKey(), tracked);
                continue;
            }

            UUID uuid = entry.getKey();
            if (databaseCandidates.contains(uuid)) {
                overriddenCandidates.add(uuid);
            }
            if (tracked.isWithinRadius(world, radius)) {
                inside.add(uuid);
            }
        }
    }

    private boolean isWithinRadius(Location location, World world, Integer[] radius) {
        if (location.getWorld() == null || !location.getWorld().getUID().equals(world.getUID())) {
            return false;
        }
        if (location.getBlockX() < radius[1] || location.getBlockX() > radius[2] || location.getBlockZ() < radius[5] || location.getBlockZ() > radius[6]) {
            return false;
        }
        return radius[3] == null || radius[4] == null || (location.getBlockY() >= radius[3] && location.getBlockY() <= radius[4]);
    }
}
