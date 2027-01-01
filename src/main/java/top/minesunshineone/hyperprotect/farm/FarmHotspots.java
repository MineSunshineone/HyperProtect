package top.minesunshineone.hyperprotect.farm;

import static top.minesunshineone.hyperprotect.farm.FarmControlEngine.packRegionKey;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.HotspotSnapshot;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.MobFarmCategory;

/** Per-engine farmtop statistics. Coalesced inputs are counted separately from suppressed events. */
final class FarmHotspots {
    private static final int MAX_HOTSPOTS = 2048;
    private final LongSupplier clockSeconds;
    private final ConcurrentHashMap<Long, HotspotEntry> hotspots = new ConcurrentHashMap<>();
    private final LongAdder totalSuppressed = new LongAdder();
    private final LongAdder totalCoalesced = new LongAdder();

    FarmHotspots(LongSupplier clockSeconds) {
        this.clockSeconds = clockSeconds;
    }

    long totalSuppressedCount() {
        return totalSuppressed.sum();
    }

    long totalCoalescedCount() {
        return totalCoalesced.sum();
    }

    int trackedHotspotCount() {
        return hotspots.size();
    }

    List<HotspotSnapshot> getTopHotspots(int limit) {
        int max = Math.max(1, Math.min(limit, 50));
        long nowMillis = clockSeconds.getAsLong() * 1000L;
        List<HotspotSnapshot> list = new ArrayList<>(Math.min(hotspots.size(), 64));
        for (HotspotEntry entry : hotspots.values()) {
            long count = entry.suppressed.sum();
            if (count <= 0L) {
                continue;
            }
            long elapsedMillis = Math.max(1000L, nowMillis - entry.firstSeenMillis);
            double rate = (count * 1000.0) / elapsedMillis;
            list.add(new HotspotSnapshot(
                    entry.worldName,
                    entry.x,
                    entry.y,
                    entry.z,
                    entry.actor,
                    entry.ruleKey,
                    count,
                    rate,
                    entry.lastSeenMillis));
        }
        list.sort(Comparator.comparingLong(HotspotSnapshot::suppressedCount).reversed());
        if (list.size() > max) {
            return new ArrayList<>(list.subList(0, max));
        }
        return list;
    }

    void resetStats() {
        hotspots.clear();
        totalSuppressed.reset();
        totalCoalesced.reset();
    }

    void unload(String worldName) {
        hotspots.values().removeIf(entry -> worldName.equals(entry.worldName));
    }

    void coalesced(String worldName, int wid, int x, int y, int z, String actor) {
        long key = packRegionKey(wid, RuleId.MACHINE_CONTAINER.code(), x >> 3, y >> 3, z >> 3);
        record(worldName, x, y, z, actor, key ^ 0x517CC1B727220A95L,
                RuleId.MACHINE_CONTAINER.configKey() + ":coalesce", false);
    }

    void recordHotspot(String worldName, int wid, int x, int y, int z, String actor, RuleId ruleId) {
        record(worldName, x, y, z, actor,
                packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3),
                ruleId.configKey(), true);
    }

    void recordMobFarmHotspot(String worldName, int wid, int x, int y, int z, String actor,
            RuleId ruleId, MobFarmCategory category) {
        long baseKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
        long hotspotKey = category == null ? baseKey : (baseKey ^ (category.code() * 0x9E3779B97F4A7C15L));
        String ruleKey = category == null ? ruleId.configKey() : (ruleId.configKey() + ":" + category.configKey());
        record(worldName, x, y, z, actor, hotspotKey, ruleKey, true);
    }

    private void record(String worldName, int x, int y, int z, String actor, long hotspotKey, String ruleKey, boolean countAsSuppressed) {
        if (countAsSuppressed) {
            totalSuppressed.increment();
        }
        else {
            totalCoalesced.increment();
        }
        long nowMillis = clockSeconds.getAsLong() * 1000L;
        HotspotEntry entry = hotspots.get(hotspotKey);
        if (entry == null) entry = register(hotspotKey, worldName, x, y, z, actor, ruleKey, nowMillis);
        entry.suppressed.increment();
        entry.lastSeenMillis = nowMillis;
    }

    private synchronized HotspotEntry register(long key, String worldName, int x, int y, int z,
            String actor, String ruleKey, long nowMillis) {
        HotspotEntry existing = hotspots.get(key);
        if (existing != null) return existing;
        if (hotspots.size() >= MAX_HOTSPOTS) evictLowestHotspot();
        HotspotEntry entry = new HotspotEntry(worldName == null ? "world" : worldName, x, y, z,
                actor == null ? "#unknown" : actor, ruleKey, nowMillis);
        hotspots.put(key, entry);
        return entry;
    }

    private void evictLowestHotspot() {
        Long victimKey = null;
        long victimScore = Long.MAX_VALUE;
        int checked = 0;
        for (Map.Entry<Long, HotspotEntry> entry : hotspots.entrySet()) {
            long c = entry.getValue().suppressed.sum();
            if (c < victimScore) {
                victimScore = c;
                victimKey = entry.getKey();
            }
            if (++checked >= 64) {
                break;
            }
        }
        if (victimKey != null) {
            hotspots.remove(victimKey);
        }
    }

    private static final class HotspotEntry {
        final String worldName;
        final int x;
        final int y;
        final int z;
        final String actor;
        final String ruleKey;
        final long firstSeenMillis;
        final LongAdder suppressed = new LongAdder();
        volatile long lastSeenMillis;

        HotspotEntry(String worldName, int x, int y, int z, String actor, String ruleKey, long firstSeenMillis) {
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.actor = actor;
            this.ruleKey = ruleKey;
            this.firstSeenMillis = firstSeenMillis;
            this.lastSeenMillis = firstSeenMillis;
        }
    }
}
