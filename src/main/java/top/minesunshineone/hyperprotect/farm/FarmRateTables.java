package top.minesunshineone.hyperprotect.farm;

import static top.minesunshineone.hyperprotect.farm.FarmControlEngine.SHARD_COUNT;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** All three tables share a five-bit world ID. Only assigning or recycling IDs takes the registry lock. */
final class FarmRateTables {
    private static final int WAYS = 4;
    private static final int BASE_POINT_SLOTS_PER_SHARD = 4096;   // 64 * 4096 = 262,144 slots (4 MB at 1x)
    private static final int BASE_REGION_SLOTS_PER_SHARD = 1024;  // 64 * 1024 =  65,536 slots (1 MB at 1x)
    private static final int BASE_INTERACT_SLOTS_PER_SHARD = 1024;// 64 * 1024 =  65,536 slots (1 MB at 1x)

    private final ConcurrentHashMap<String, Integer> worldIndexMap = new ConcurrentHashMap<>();
    final ShardedLongTable points;
    final ShardedLongTable regions;
    final ShardedPlayerInteractTable interactions;

    FarmRateTables(double scale) {
        int pointSlotsPerShard = clampPow2((int) Math.round(BASE_POINT_SLOTS_PER_SHARD * scale), 256, 16384);
        int regionSlotsPerShard = clampPow2((int) Math.round(BASE_REGION_SLOTS_PER_SHARD * scale), 128, 4096);
        int interactSlotsPerShard = clampPow2((int) Math.round(BASE_INTERACT_SLOTS_PER_SHARD * scale), 128, 4096);

        this.points = new ShardedLongTable(pointSlotsPerShard);
        this.regions = new ShardedLongTable(regionSlotsPerShard);
        this.interactions = new ShardedPlayerInteractTable(interactSlotsPerShard);
    }

    void clear() {
        synchronized (worldIndexMap) {
            points.clear();
            regions.clear();
            interactions.clear();
            worldIndexMap.clear();
        }
    }

    Integer findWorld(String name) {
        return name == null ? null : worldIndexMap.get(name);
    }

    void unload(String worldName) {
        synchronized (worldIndexMap) {
            Integer id = worldIndexMap.remove(worldName);
            if (id == null) return;
            points.clearWorld(id);
            regions.clearWorld(id);
            interactions.clearWorld(id);
        }
    }

    int worldId(String worldName) {
        if (worldName == null || worldName.isEmpty()) return 0;
        Integer id = worldIndexMap.get(worldName);
        return id == null ? assignWorld(worldName) : id;
    }

    private int assignWorld(String name) {
        synchronized (worldIndexMap) {
            Integer existing = worldIndexMap.get(name);
            if (existing != null) return existing;
            if (worldIndexMap.size() == 31) return -1;
            int used = 1; // ID zero is reserved for unnamed worlds.
            for (int id : worldIndexMap.values()) used |= 1 << id;
            int next = Integer.numberOfTrailingZeros(~used);
            worldIndexMap.put(name, next);
            return next;
        }
    }

    /** Payload of the live primitive tables, plus lazily allocated shard arrays. No entry scan. */
    long estimatedBytes() {
        long interactSlots = (long) interactions.shards.length * interactions.shards[0].keys.length;
        return (points.totalSlots() + regions.totalSlots() + interactSlots) * 2L * Long.BYTES
                + points.sidecarBytes() + regions.sidecarBytes();
    }

    private static int clampPow2(int value, int min, int max) {
        int clamped = Math.max(min, Math.min(max, value));
        int pow2 = Integer.highestOneBit(clamped);
        if (pow2 < clamped) {
            pow2 <<= 1;
        }
        return Math.max(min, Math.min(max, pow2));
    }

    private static int mix64ToInt(long k, int salt) {
        long z = k ^ ((long) salt * 0x9E3779B97F4A7C15L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) (z ^ (z >>> 31));
    }

    /**
     * 64-shard fixed-capacity 4-way set-associative primitive {@code long[]} table.
     *
     * <p>Meta layout (64 bits):
     * <ul>
     *   <li>bits 34..63 (30 bits): {@code lastSec} (relative seconds, 0 = empty slot)</li>
     *   <li>bits 22..33 (12 bits): {@code count} (saturating up to 4095)</li>
     *   <li>bits  9..21 (13 bits): {@code tag} ({@code [wid:5][rule:4][actor:4]})</li>
     *   <li>bit   8     ( 1 bit ): {@code hot} flag</li>
     *   <li>bits 0..7 are reserved; exact sample times use a bounded, lazily allocated sidecar</li>
     * </ul>
     */
    static final class ShardedLongTable {
        private final Shard[] shards = new Shard[SHARD_COUNT];
        private final int slotsPerShard;

        ShardedLongTable(int slotsPerShard) {
            this.slotsPerShard = slotsPerShard;
            int setsPerShard = Math.max(1, slotsPerShard / WAYS);
            for (int i = 0; i < SHARD_COUNT; i++) {
                shards[i] = new Shard(setsPerShard);
            }
        }

        int totalSlots() {
            return slotsPerShard * SHARD_COUNT;
        }

        long sidecarBytes() {
            long bytes = 0L;
            for (Shard shard : shards) {
                synchronized (shard) {
                    if (shard.extended != null) bytes += (long) shard.extended.length * Integer.BYTES;
                    // Approximate compressed references; player strings may be shared with the server.
                    if (shard.players != null) bytes += (long) shard.players.length * Integer.BYTES;
                }
            }
            return bytes;
        }

        boolean evaluate(int shardIdx, long key, int tag, int nowSec, int windowSec, int burstAllow,
                boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
            return evaluate(shardIdx, key, tag, null, nowSec, windowSec, burstAllow, sampleMode, sampleIntervalSec, cooldownSec);
        }

        boolean evaluate(int shardIdx, long key, int tag, String player, int nowSec, int windowSec, int burstAllow,
                boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
            return shards[shardIdx].evaluate(key, tag, player, nowSec, windowSec, burstAllow, sampleMode, sampleIntervalSec, cooldownSec);
        }

        boolean isKeyHot(int shardIdx, long key, int wid, int nowSec, int activeWindowSec) {
            return shards[shardIdx].isKeyHot(key, wid, nowSec, activeWindowSec);
        }

        void invalidateCoordinate(int shardIdx, long key, int wid) {
            shards[shardIdx].invalidateCoordinate(key, wid);
        }

        void invalidateExactKey(int shardIdx, long key) {
            shards[shardIdx].invalidateExactKey(key);
        }

        void clear() {
            for (Shard shard : shards) {
                shard.clear();
            }
        }

        void clearWorld(int wid) {
            for (Shard shard : shards) {
                shard.clearWorld(wid);
            }
        }

        private static final class Shard {
            private final long[] keys;
            private final long[] meta;
            private final int setMask;
            // Lazy, fixed-size sidecar: exact last-sample second for hot SAMPLE slots, or
            // extended burst count for cold slots whose configured limit exceeds 4095.
            private int[] extended;
            // Only regions with player kills need this bounded sidecar. Keep the category in
            // the tag and the region key intact so hot-region lookups still see every actor.
            private String[] players;

            private void setExtended(int slot, int value) {
                if (extended == null) extended = new int[keys.length];
                extended[slot] = value;
            }

            Shard(int setsPerShard) {
                int len = setsPerShard * WAYS;
                this.keys = new long[len];
                this.meta = new long[len];
                this.setMask = setsPerShard - 1;
            }

            synchronized boolean evaluate(long key, int tag, String player, int nowSec, int windowSec, int burstAllow,
                    boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
                int setIdx = mix64ToInt(key, tag >> 8) & setMask;
                int hitSlot = findHitOrEncodedVictim(setIdx << 2, key, tag, player);
                if (hitSlot < 0) {
                    insertColdSlot(~hitSlot, key, tag, player, nowSec);
                    return false; // 1st event ALWAYS allowed
                }

                long m = meta[hitSlot];
                int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                int count = (int) ((m >>> 22) & 0xFFFL);
                boolean wasHot = ((m >>> 8) & 1L) != 0L;

                int elapsed = nowSec - lastSec;
                int activeWindow = wasHot ? Math.max(windowSec, cooldownSec) : windowSec;
                if (elapsed < 0 || elapsed > activeWindow) {
                    // Window expired: cool down completely
                    meta[hitSlot] = packMeta(nowSec, 1, tag, false);
                    return false;
                }

                if (!wasHot && advanceColdSlot(hitSlot, lastSec, count, tag, burstAllow, sampleMode)) {
                    return false;
                }
                meta[hitSlot] = packMeta(nowSec, 0, tag, true);
                if (sampleMode && (extended == null || nowSec - extended[hitSlot] >= sampleIntervalSec)) {
                    setExtended(hitSlot, nowSec);
                    return false;
                }
                return true; // Suppress!
            }

            private boolean slotMatches(int idx, long m, long key, int tag, String player) {
                int slotTag = (int) ((m >>> 9) & 0x1FFFL);
                String slotPlayer = players == null ? null : players[idx];
                return keys[idx] == key && slotTag == tag && Objects.equals(slotPlayer, player);
            }

            private int findHitOrEncodedVictim(int base, long key, int tag, String player) {
                int victimSlot = base;
                int oldestSec = Integer.MAX_VALUE;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m == 0L) {
                        victimSlot = idx;
                        oldestSec = -1;
                        continue;
                    }
                    if (slotMatches(idx, m, key, tag, player)) {
                        return idx;
                    }
                    int slotSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                    if (slotSec < oldestSec) {
                        oldestSec = slotSec;
                        victimSlot = idx;
                    }
                }
                return ~victimSlot;
            }

            private void insertColdSlot(int victimSlot, long key, int tag, String player, int nowSec) {
                if (players == null && player != null) {
                    players = new String[keys.length];
                }
                if (players != null) {
                    players[victimSlot] = player;
                }
                keys[victimSlot] = key;
                meta[victimSlot] = packMeta(nowSec, 1, tag, false);
            }

            private boolean advanceColdSlot(int hitSlot, int lastSec, int count, int tag, int burstAllow, boolean sampleMode) {
                int seen = (count == 4095 && burstAllow > 4095 && extended != null) ? extended[hitSlot] : count;
                if (seen < burstAllow) {
                    int next = seen + 1;
                    if (next >= 4095 && burstAllow > 4095) {
                        setExtended(hitSlot, next);
                    }
                    // Cold slots store the start, not the timestamp of the most recent event.
                    meta[hitSlot] = packMeta(lastSec, Math.min(4095, next), tag, false);
                    return true;
                }
                if (sampleMode) {
                    setExtended(hitSlot, lastSec);
                }
                return false;
            }

            synchronized boolean isKeyHot(long key, int wid, int nowSec, int activeWindowSec) {
                int setIdx = mix64ToInt(key, wid & 0x1F) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m != 0L && keys[idx] == key) {
                        boolean wasHot = ((m >>> 8) & 1L) != 0L;
                        if (!wasHot) {
                            continue;
                        }
                        int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                        int elapsed = nowSec - lastSec;
                        if (elapsed >= 0 && elapsed <= activeWindowSec) {
                            return true;
                        }
                    }
                }
                return false;
            }

            synchronized void invalidateCoordinate(long key, int wid) {
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m != 0L && keys[idx] == key) {
                        int slotWid = (int) ((m >>> 17) & 0x1FL);
                        if (slotWid == (wid & 0x1F)) {
                            meta[idx] = 0L;
                            keys[idx] = 0L;
                            if (players != null) players[idx] = null;
                        }
                    }
                }
            }

            synchronized void invalidateExactKey(long key) {
                // Region key already contains wid; extract wid from bits 59..63
                int wid = (int) ((key >>> 59) & 0x1FL);
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    if (meta[idx] != 0L && keys[idx] == key) {
                        meta[idx] = 0L;
                        keys[idx] = 0L;
                        if (players != null) players[idx] = null;
                    }
                }
            }

            synchronized void clear() {
                java.util.Arrays.fill(keys, 0L);
                java.util.Arrays.fill(meta, 0L);
                players = null;
                if (extended != null) {
                    java.util.Arrays.fill(extended, 0);
                }
            }

            synchronized void clearWorld(int targetWid) {
                int masked = targetWid & 0x1F;
                for (int i = 0; i < meta.length; i++) {
                    long m = meta[i];
                    if (m != 0L && ((int) ((m >>> 17) & 0x1FL)) == masked) {
                        meta[i] = 0L;
                        keys[i] = 0L;
                        if (players != null) players[i] = null;
                        if (extended != null) {
                            extended[i] = 0;
                        }
                    }
                }
            }

            private static long packMeta(int sec, int count, int tag, boolean hot) {
                return (((long) (sec & 0x3FFFFFFF)) << 34)
                        | (((long) (count & 0xFFF)) << 22)
                        | (((long) (tag & 0x1FFF)) << 9)
                        | (hot ? (1L << 8) : 0L);
            }
        }
    }

    /**
     * 64-shard fixed-capacity leading-edge player interaction dedup table.
     *
     * <p>Meta layout (64 bits):
     * <ul>
     *   <li>bits 34..63 (30 bits): {@code lastSec}</li>
     *   <li>bits 29..33 ( 5 bits): {@code wid}</li>
     *   <li>bits  9..28 (20 bits): {@code playerHash}</li>
     *   <li>bits  0..8  ( 9 bits): reserved (non-zero sentinel bit 0 = 1)</li>
     * </ul>
     */
    static final class ShardedPlayerInteractTable {
        private final Shard[] shards = new Shard[SHARD_COUNT];

        ShardedPlayerInteractTable(int slotsPerShard) {
            int setsPerShard = Math.max(1, slotsPerShard / WAYS);
            for (int i = 0; i < SHARD_COUNT; i++) {
                shards[i] = new Shard(setsPerShard);
            }
        }

        boolean checkAndUpdate(int shardIdx, long key, int wid, int playerHash, int nowSec, int cooldownSec) {
            return shards[shardIdx].checkAndUpdate(key, wid, playerHash, nowSec, cooldownSec);
        }

        void clear() {
            for (Shard shard : shards) {
                shard.clear();
            }
        }

        void clearWorld(int wid) {
            for (Shard shard : shards) {
                shard.clearWorld(wid);
            }
        }

        private static final class Shard {
            private final long[] keys;
            private final long[] meta;
            private final int setMask;

            Shard(int setsPerShard) {
                int len = setsPerShard * WAYS;
                this.keys = new long[len];
                this.meta = new long[len];
                this.setMask = setsPerShard - 1;
            }

            synchronized boolean checkAndUpdate(long key, int wid, int playerHash, int nowSec, int cooldownSec) {
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;

                int hitSlot = -1;
                int victimSlot = base;
                int oldestSec = Integer.MAX_VALUE;
                int wMasked = wid & 0x1F;

                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m == 0L) {
                        if (hitSlot < 0) {
                            victimSlot = idx;
                            oldestSec = -1;
                        }
                        continue;
                    }
                    int slotWid = (int) ((m >>> 29) & 0x1FL);
                    if (keys[idx] == key && slotWid == wMasked) {
                        hitSlot = idx;
                        break;
                    }
                    int slotSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                    if (slotSec < oldestSec) {
                        oldestSec = slotSec;
                        victimSlot = idx;
                    }
                }

                if (hitSlot < 0) {
                    keys[victimSlot] = key;
                    meta[victimSlot] = pack(nowSec, wMasked, playerHash);
                    return true; // Leading edge: first click always logged
                }

                long m = meta[hitSlot];
                int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                int lastPlayer = (int) ((m >>> 9) & 0xFFFFFL);
                int elapsed = nowSec - lastSec;

                if (lastPlayer != playerHash || elapsed < 0 || elapsed >= cooldownSec) {
                    meta[hitSlot] = pack(nowSec, wMasked, playerHash);
                    return true; // Different player or cooldown expired -> log immediately
                }

                return false; // Same player spamming within cooldown
            }

            synchronized void clear() {
                java.util.Arrays.fill(keys, 0L);
                java.util.Arrays.fill(meta, 0L);
            }

            synchronized void clearWorld(int targetWid) {
                int masked = targetWid & 0x1F;
                for (int i = 0; i < meta.length; i++) {
                    long m = meta[i];
                    if (m != 0L && ((int) ((m >>> 29) & 0x1FL)) == masked) {
                        meta[i] = 0L;
                        keys[i] = 0L;
                    }
                }
            }

            private static long pack(int sec, int wid, int playerHash) {
                return (((long) (sec & 0x3FFFFFFF)) << 34)
                        | (((long) (wid & 0x1F)) << 29)
                        | (((long) (playerHash & 0xFFFFF)) << 9)
                        | 1L;
            }
        }
    }
}
