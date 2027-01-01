package net.coreprotect.command;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.services.CoreProtectRuntime;

public final class CommandThrottle {
    public static final long LOOKUP_MILLIS = 100L;
    public static final long LOOKUP_COMMAND_MILLIS = 50L;
    public static final long TELEPORT_MILLIS = 500L;
    public static final int PRUNE_THRESHOLD = 64;
    public static final long DEFAULT_MAX_IDLE_NANOS = TimeUnit.SECONDS.toNanos(60L);

    /** State is runtime-owned; the public static methods below are compatibility entry points. */
    public static final class State {
        private final ConcurrentHashMap<Object, Entry> lookup = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Object, Entry> teleport = new ConcurrentHashMap<>();
        private volatile LongSupplier clock = System::nanoTime;

        private void forget(Object key) {
            lookup.remove(key);
            lookup.remove(new StatusKey(key, false));
            lookup.remove(new StatusKey(key, true));
            teleport.remove(key);
        }
    }

    private static State state() {
        return CoreProtectRuntime.active().commandState().throttles();
    }

    private CommandThrottle() {
    }

    // A stalled lookup must not consume either status page's cooldown.
    private record StatusKey(Object sender, boolean detail) {}

    static Claim tryAcquireStatus(CommandSender sender, boolean detail, long cooldownMillis) {
        Object identity = key(sender);
        State owner = state();
        return identity == null ? null : tryAcquireInternal(owner.clock, owner.lookup, new StatusKey(identity, detail), cooldownMillis);
    }

    public static Claim tryAcquire(CommandSender sender, long cooldownMillis) {
        State owner = state();
        return tryAcquireInternal(owner.clock, owner.lookup, key(sender), cooldownMillis);
    }

    public static Claim tryAcquire(String identity, long cooldownMillis) {
        State owner = state();
        return tryAcquireInternal(owner.clock, owner.lookup, identity, cooldownMillis);
    }

    public static Claim tryAcquireTeleport(CommandSender sender) {
        return tryAcquireTeleport(sender, TELEPORT_MILLIS);
    }

    public static Claim tryAcquireTeleport(CommandSender sender, long cooldownMillis) {
        State owner = state();
        return tryAcquireInternal(owner.clock, owner.teleport, key(sender), cooldownMillis);
    }

    public static Claim tryAcquire(Map<String, Object[]> throttleMap, String identity, long cooldownMillis) {
        Objects.requireNonNull(throttleMap, "throttleMap");
        Objects.requireNonNull(identity, "identity");
        long clampedCooldownMillis = Math.max(0L, cooldownMillis);
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(clampedCooldownMillis);
        synchronized (throttleMap) {
            long nowMillis = System.currentTimeMillis();
            LongSupplier clock = state().clock;
            long nowNanos = clock.getAsLong();
            if (throttleMap.size() >= PRUNE_THRESHOLD) {
                pruneExpiredLegacy(throttleMap, nowMillis, nowNanos, DEFAULT_MAX_IDLE_NANOS);
            }
            Object[] state = throttleMap.get(identity);
            if (isEntryThrottled(state, clampedCooldownMillis, cooldownNanos, nowMillis, nowNanos)) {
                return null;
            }
            Object[] active = new Object[] { Boolean.TRUE, nowMillis, nowNanos, cooldownNanos };
            throttleMap.put(identity, active);
            return new Claim(throttleMap, identity, active, cooldownNanos, clock);
        }
    }

    public static boolean isThrottled(CommandSender sender, long cooldownMillis) {
        State owner = state();
        return isThrottledInternal(owner.clock, owner.lookup, key(sender), cooldownMillis);
    }

    public static boolean isThrottled(String identity, long cooldownMillis) {
        State owner = state();
        return isThrottledInternal(owner.clock, owner.lookup, identity, cooldownMillis);
    }

    public static boolean isTeleportThrottled(CommandSender sender, long cooldownMillis) {
        State owner = state();
        return isThrottledInternal(owner.clock, owner.teleport, key(sender), cooldownMillis);
    }

    public static boolean isTeleportThrottled(String identity, long cooldownMillis) {
        State owner = state();
        return isThrottledInternal(owner.clock, owner.teleport, identity, cooldownMillis);
    }

    public static boolean isThrottled(Map<String, Object[]> throttleMap, String identity, long cooldownMillis) {
        if (throttleMap == null || identity == null) {
            return false;
        }
        long clampedCooldownMillis = Math.max(0L, cooldownMillis);
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(clampedCooldownMillis);
        synchronized (throttleMap) {
            Object[] entry = throttleMap.get(identity);
            return isEntryThrottled(entry, clampedCooldownMillis, cooldownNanos, System.currentTimeMillis(), state().clock.getAsLong());
        }
    }

    public static void recordTeleport(String identity) {
        State owner = state();
        recordCompletionInternal(owner.clock, owner.teleport, identity, TimeUnit.MILLISECONDS.toNanos(TELEPORT_MILLIS));
    }

    public static void recordCompletion(Map<String, Object[]> throttleMap, String identity, long cooldownNanos) {
        if (throttleMap == null || identity == null) {
            return;
        }
        synchronized (throttleMap) {
            long nowMillis = System.currentTimeMillis();
            long nowNanos = state().clock.getAsLong();
            if (throttleMap.size() >= PRUNE_THRESHOLD) {
                pruneExpiredLegacy(throttleMap, nowMillis, nowNanos, DEFAULT_MAX_IDLE_NANOS);
            }
            throttleMap.put(identity, new Object[] { Boolean.FALSE, nowMillis, nowNanos, Math.max(0L, cooldownNanos) });
        }
    }

    public static void clearConnection(Player player) {
        if (player == null) {
            return;
        }
        ConnectionKey key = new ConnectionKey(player);
        state().forget(key);
    }

    public static void forgetSender(CommandSender sender) {
        Object key = key(sender);
        if (key == null) {
            return;
        }
        state().forget(key);
    }

    public static void forgetPlayer(String identity) {
        if (identity == null) {
            return;
        }
        state().forget(identity);
        Map<String, Object[]> lookupMap = ConfigHandler.lookupThrottle;
        if (lookupMap != null) {
            synchronized (lookupMap) {
                lookupMap.remove(identity);
            }
        }
    }

    public static void pruneExpired(long idleThresholdNanos) {
        long clampedThreshold = Math.max(0L, idleThresholdNanos);
        State owner = state();
        long nowNanos = owner.clock.getAsLong();
        pruneExpiredConcurrent(owner.lookup, nowNanos, clampedThreshold);
        pruneExpiredConcurrent(owner.teleport, nowNanos, clampedThreshold);
        pruneExpired(ConfigHandler.lookupThrottle, clampedThreshold);
    }

    public static void pruneExpired(Map<String, Object[]> throttleMap, long idleThresholdNanos) {
        if (throttleMap == null) {
            return;
        }
        synchronized (throttleMap) {
            pruneExpiredLegacy(throttleMap, System.currentTimeMillis(), state().clock.getAsLong(), Math.max(0L, idleThresholdNanos));
        }
    }

    public static void clearLookup() {
        state().lookup.clear();
        Map<String, Object[]> lookupMap = ConfigHandler.lookupThrottle;
        if (lookupMap != null) {
            synchronized (lookupMap) {
                lookupMap.clear();
            }
        }
    }

    public static void clear() {
        State owner = state();
        owner.lookup.clear();
        owner.teleport.clear();
        Map<String, Object[]> lookupMap = ConfigHandler.lookupThrottle;
        if (lookupMap != null) {
            synchronized (lookupMap) {
                lookupMap.clear();
            }
        }
    }

    public static void setNanoTimeSupplierForTesting(LongSupplier supplier) {
        state().clock = supplier != null ? supplier : System::nanoTime;
    }

    public static void resetNanoTimeSupplierForTesting() {
        state().clock = System::nanoTime;
    }

    public static int lookupSizeForTesting() {
        return state().lookup.size();
    }

    public static int teleportSizeForTesting() {
        return state().teleport.size();
    }

    public static boolean isLookupActiveForTesting(CommandSender sender) {
        return isActiveInternal(state().lookup, key(sender));
    }

    public static boolean isLookupActiveForTesting(String identity) {
        return isActiveInternal(state().lookup, identity);
    }

    public static boolean hasLookupEntryForTesting(CommandSender sender) {
        return hasEntryInternal(state().lookup, key(sender));
    }

    public static boolean hasLookupEntryForTesting(String identity) {
        return hasEntryInternal(state().lookup, identity);
    }

    public static boolean hasTeleportEntryForTesting(CommandSender sender) {
        return hasEntryInternal(state().teleport, key(sender));
    }

    public static boolean hasTeleportEntryForTesting(String identity) {
        return hasEntryInternal(state().teleport, identity);
    }

    private static boolean isActiveInternal(ConcurrentHashMap<Object, Entry> entries, Object key) {
        if (key == null) {
            return false;
        }
        Entry entry = entries.get(key);
        return entry != null && entry.active;
    }

    private static boolean hasEntryInternal(ConcurrentHashMap<Object, Entry> entries, Object key) {
        return key != null && entries.containsKey(key);
    }

    private static Claim tryAcquireInternal(LongSupplier clock, ConcurrentHashMap<Object, Entry> entries, Object key, long cooldownMillis) {
        if (key == null) {
            return null;
        }
        long clampedCooldownMillis = Math.max(0L, cooldownMillis);
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(clampedCooldownMillis);
        long nowNanos = clock.getAsLong();
        if (entries.size() >= PRUNE_THRESHOLD) {
            pruneExpiredConcurrent(entries, nowNanos, DEFAULT_MAX_IDLE_NANOS);
        }

        AtomicReference<Entry> acquired = new AtomicReference<>();
        entries.compute(key, (k, existing) -> {
            if (isEntryThrottled(existing, clampedCooldownMillis, cooldownNanos, nowNanos)) {
                return existing;
            }
            Entry created = new Entry(true, nowNanos, cooldownNanos);
            acquired.set(created);
            return created;
        });

        Entry created = acquired.get();
        return created == null ? null : new Claim(entries, key, created, cooldownNanos, clock);
    }

    private static boolean isThrottledInternal(LongSupplier clock, ConcurrentHashMap<Object, Entry> entries, Object key, long cooldownMillis) {
        if (key == null) {
            return false;
        }
        long clampedCooldownMillis = Math.max(0L, cooldownMillis);
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(clampedCooldownMillis);
        Entry existing = entries.get(key);
        return isEntryThrottled(existing, clampedCooldownMillis, cooldownNanos, clock.getAsLong());
    }

    private static void recordCompletionInternal(LongSupplier clock, ConcurrentHashMap<Object, Entry> entries, Object key, long cooldownNanos) {
        if (key == null) {
            return;
        }
        long nowNanos = clock.getAsLong();
        if (entries.size() >= PRUNE_THRESHOLD) {
            pruneExpiredConcurrent(entries, nowNanos, DEFAULT_MAX_IDLE_NANOS);
        }
        entries.put(key, new Entry(false, nowNanos, Math.max(0L, cooldownNanos)));
    }

    private static boolean isEntryThrottled(Entry entry, long cooldownMillis, long cooldownNanos, long nowNanos) {
        if (entry == null) {
            return false;
        }
        if (entry.active) {
            return true;
        }
        if (cooldownMillis <= 0L) {
            return false;
        }
        return (nowNanos - entry.updatedAtNanos) < cooldownNanos;
    }

    private static void pruneExpiredConcurrent(ConcurrentHashMap<Object, Entry> entries, long nowNanos, long idleThresholdNanos) {
        entries.entrySet().removeIf(mapEntry -> {
            Entry entry = mapEntry.getValue();
            if (entry == null) {
                return true;
            }
            if (entry.active) {
                return false;
            }
            long retentionNanos = Math.max(entry.cooldownNanos, idleThresholdNanos);
            return (nowNanos - entry.updatedAtNanos) >= retentionNanos;
        });
    }

    static Object key(CommandSender sender) {
        if (sender == null) {
            return null;
        }
        if (sender instanceof Player) {
            return new ConnectionKey((Player) sender);
        }
        if (sender instanceof BlockCommandSender) {
            Block block = ((BlockCommandSender) sender).getBlock();
            if (block != null) {
                World world = block.getWorld();
                Object worldKey = world != null ? (world.getUID() != null ? world.getUID() : world.getName()) : null;
                return new BlockSenderKey(worldKey, block.getX(), block.getY(), block.getZ());
            }
        }
        String name = sender.getName();
        return name == null ? "" : name;
    }

    private static boolean isEntryThrottled(Object[] state, long cooldownMillis, long cooldownNanos, long nowMillis, long nowNanos) {
        if (state == null || state.length == 0) {
            return false;
        }
        if (Boolean.TRUE.equals(state[0])) {
            return true;
        }
        if (cooldownMillis <= 0L) {
            return false;
        }
        if (state.length >= 3 && state[2] instanceof Long) {
            return (nowNanos - (Long) state[2]) < cooldownNanos;
        }
        if (state.length >= 2 && state[1] instanceof Long) {
            return (nowMillis - (Long) state[1]) < cooldownMillis;
        }
        return false;
    }

    private static void pruneExpiredLegacy(Map<String, Object[]> throttleMap, long nowMillis, long nowNanos, long idleThresholdNanos) {
        long idleThresholdMillis = TimeUnit.NANOSECONDS.toMillis(idleThresholdNanos);
        throttleMap.entrySet().removeIf(entry -> {
            Object[] state = entry.getValue();
            if (state == null || state.length < 2) {
                return true;
            }
            if (Boolean.TRUE.equals(state[0])) {
                return false;
            }
            if (state.length >= 3 && state[2] instanceof Long) {
                long entryCooldownNanos = (state.length >= 4 && state[3] instanceof Long) ? (Long) state[3] : 0L;
                long retentionNanos = Math.max(entryCooldownNanos, idleThresholdNanos);
                return (nowNanos - (Long) state[2]) >= retentionNanos;
            }
            if (!(state[1] instanceof Long)) {
                return true;
            }
            return (nowMillis - (Long) state[1]) > idleThresholdMillis;
        });
    }

    private static final class Entry {
        private final boolean active;
        private final long updatedAtNanos;
        private final long cooldownNanos;

        private Entry(boolean active, long updatedAtNanos, long cooldownNanos) {
            this.active = active;
            this.updatedAtNanos = updatedAtNanos;
            this.cooldownNanos = cooldownNanos;
        }
    }

    private static final class ConnectionKey {
        private final Player player;

        private ConnectionKey(Player player) {
            this.player = player;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ConnectionKey)) {
                return false;
            }
            return this.player == ((ConnectionKey) obj).player;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(player);
        }
    }

    private static final class BlockSenderKey {
        private final Object worldKey;
        private final int x;
        private final int y;
        private final int z;

        private BlockSenderKey(Object worldKey, int x, int y, int z) {
            this.worldKey = worldKey;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof BlockSenderKey)) {
                return false;
            }
            BlockSenderKey other = (BlockSenderKey) obj;
            return x == other.x && y == other.y && z == other.z && Objects.equals(worldKey, other.worldKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(worldKey, x, y, z);
        }
    }

    public static final class Claim implements AutoCloseable {
        private final ConcurrentHashMap<Object, Entry> entries;
        private final Object key;
        private final Entry entry;
        private final Map<String, Object[]> throttleMap;
        private final String identity;
        private final Object[] legacyEntry;
        private final long cooldownNanos;
        private final LongSupplier clock;

        private Claim(ConcurrentHashMap<Object, Entry> entries, Object key, Entry entry, long cooldownNanos, LongSupplier clock) {
            this.clock = clock;
            this.entries = entries;
            this.key = key;
            this.entry = entry;
            this.throttleMap = null;
            this.identity = null;
            this.legacyEntry = null;
            this.cooldownNanos = cooldownNanos;
        }

        private Claim(Map<String, Object[]> throttleMap, String identity, Object[] legacyEntry, long cooldownNanos, LongSupplier clock) {
            this.clock = clock;
            this.entries = null;
            this.key = null;
            this.entry = null;
            this.throttleMap = throttleMap;
            this.identity = identity;
            this.legacyEntry = legacyEntry;
            this.cooldownNanos = cooldownNanos;
        }

        public boolean isCurrent() {
            if (entries != null) {
                State current = state();
                return (entries == current.lookup || entries == current.teleport) && entries.get(key) == entry;
            }
            synchronized (throttleMap) {
                return throttleMap.get(identity) == legacyEntry;
            }
        }

        public void cancel() {
            if (entries != null) {
                entries.remove(key, entry);
                return;
            }
            synchronized (throttleMap) {
                if (throttleMap.get(identity) == legacyEntry && Boolean.TRUE.equals(legacyEntry[0])) {
                    throttleMap.remove(identity);
                }
            }
        }

        @Override
        public void close() {
            if (entries != null) {
                long nowNanos = clock.getAsLong();
                entries.replace(key, entry, new Entry(false, nowNanos, cooldownNanos));
                if (entries.size() >= PRUNE_THRESHOLD) {
                    pruneExpiredConcurrent(entries, nowNanos, DEFAULT_MAX_IDLE_NANOS);
                }
                return;
            }
            synchronized (throttleMap) {
                if (throttleMap.get(identity) == legacyEntry && Boolean.TRUE.equals(legacyEntry[0])) {
                    long nowMillis = System.currentTimeMillis();
                    long nowNanos = clock.getAsLong();
                    throttleMap.put(identity, new Object[] { Boolean.FALSE, nowMillis, nowNanos, cooldownNanos });
                    if (throttleMap.size() >= PRUNE_THRESHOLD) {
                        pruneExpiredLegacy(throttleMap, nowMillis, nowNanos, DEFAULT_MAX_IDLE_NANOS);
                    }
                }
            }
        }
    }
}
