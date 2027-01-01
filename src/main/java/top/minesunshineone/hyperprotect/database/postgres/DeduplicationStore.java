package top.minesunshineone.hyperprotect.database.postgres;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;

import top.minesunshineone.hyperprotect.config.MemoryPolicy;

import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * Lossless content-addressed deduplication store for PostgreSQL/TimescaleDB backed by proportionally bounded
 * Caffeine caches:
 * <ul>
 *   <li>{@code co_blockstate_map(id, state_hash, material_id, state_str)}</li>
 *   <li>{@code co_item_meta_map(id, meta_hash, data)}</li>
 *   <li>{@code co_skull_profile_map(id, profile_hash, owner, skin_raw)}</li>
 * </ul>
 *
 * <p>Cache weight ceilings are derived proportionally from JVM max heap ({@code Runtime.getRuntime().maxMemory()})
 * with strict clamp bounds — never hardcoded fixed GB/MB values.
 */
public final class DeduplicationStore {

    private record Namespace(String url, String schema, String prefix) {}
    private record ScopedKey<K>(Namespace namespace, K value) {}

    private static final ThreadLocal<MessageDigest> SHA256_DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        }
        catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    });

    // A pooled physical connection can change search_path between uses. Only a single write
    // batch pins its namespace; autocommit lookups must resolve the current schema each time.
    private static Namespace currentNamespace(Connection connection, String prefix) throws SQLException {
        return new Namespace(connection.getMetaData().getURL(), connection.getSchema(), PostgresSchema.validatePrefix(prefix));
    }

    private static Namespace cacheNamespace(Connection connection, String prefix) throws SQLException {
        // A savepoint or transaction rollback can invalidate even an ID read back from INSERT RETURNING.
        // Cache only durable rows, and never interpret an ID from another database/schema/table prefix.
        if (!connection.getAutoCommit() || isInExplicitPostgresTransaction(connection)) {
            return null;
        }
        return currentNamespace(connection, prefix);
    }

    private static boolean isInExplicitPostgresTransaction(Connection connection) {
        try {
            if (connection.isWrapperFor(org.postgresql.core.BaseConnection.class)) {
                org.postgresql.core.BaseConnection pgConn = connection.unwrap(org.postgresql.core.BaseConnection.class);
                return pgConn != null && pgConn.getTransactionState() != org.postgresql.core.TransactionState.IDLE;
            }
        }
        catch (SQLException | AbstractMethodError | RuntimeException ignored) {
        }
        return false;
    }

    public record SkullProfile(String owner, byte[] skinRaw) {
        public SkullProfile {
            skinRaw = skinRaw == null ? null : skinRaw.clone();
        }

        @Override
        public byte[] skinRaw() {
            return skinRaw == null ? null : skinRaw.clone();
        }
    }

    private final Cache<ScopedKey<ByteArrayKey>, Integer> blockStateIdByHash;
    private final Cache<ScopedKey<Integer>, String> blockStateById;
    private final Cache<ScopedKey<ByteArrayKey>, Long> itemMetaIdByHash;
    private final Cache<ScopedKey<Long>, byte[]> itemMetaById;
    private final Cache<ScopedKey<ByteArrayKey>, Integer> skullProfileIdByHash;
    private final Cache<ScopedKey<Integer>, SkullProfile> skullProfileById;
    private volatile long maxCacheWeightBytes;

    public DeduplicationStore() {
        this(computeProportionalCacheBytes(Runtime.getRuntime().maxMemory()));
    }

    public DeduplicationStore(long maxCacheWeightBytes) {
        this.maxCacheWeightBytes = Math.max(256L * 1024L, maxCacheWeightBytes);
        long total = this.maxCacheWeightBytes;
        // Allocate 80% of weight budget to active write-dedup hash caches (itemMetaIdByHash 65%, skullProfileIdByHash 15%)
        // while keeping bounded slices for auxiliary reverse/blockstate caches.
        long blockStateIdWeight = Math.max(8L * 1024L, (total * 2L) / 100L);
        long blockStateValWeight = Math.max(20L * 1024L, (total * 8L) / 100L);
        long itemMetaIdWeight = Math.max(128L * 1024L, (total * 65L) / 100L);
        long itemMetaValWeight = Math.max(16L * 1024L, (total * 5L) / 100L);
        long skullIdWeight = Math.max(32L * 1024L, (total * 15L) / 100L);
        long skullValWeight = Math.max(16L * 1024L, (total * 5L) / 100L);

        this.blockStateIdByHash = Caffeine.newBuilder().recordStats()
                .maximumWeight(blockStateIdWeight)
                .weigher((ScopedKey<ByteArrayKey> k, Integer v) -> 64)
                .build();
        this.blockStateById = Caffeine.newBuilder().recordStats()
                .maximumWeight(blockStateValWeight)
                .weigher((ScopedKey<Integer> k, String v) -> 48 + (v == null ? 0 : v.length() * 2))
                .build();
        this.itemMetaIdByHash = Caffeine.newBuilder().recordStats()
                .maximumWeight(itemMetaIdWeight)
                .weigher((ScopedKey<ByteArrayKey> k, Long v) -> 64)
                .build();
        this.itemMetaById = Caffeine.newBuilder().recordStats()
                .maximumWeight(itemMetaValWeight)
                .weigher((ScopedKey<Long> k, byte[] v) -> 48 + (v == null ? 0 : v.length))
                .build();
        this.skullProfileIdByHash = Caffeine.newBuilder().recordStats()
                .maximumWeight(skullIdWeight)
                .weigher((ScopedKey<ByteArrayKey> k, Integer v) -> 64)
                .build();
        this.skullProfileById = Caffeine.newBuilder().recordStats()
                .maximumWeight(skullValWeight)
                .weigher((ScopedKey<Integer> k, SkullProfile v) -> 64
                        + (v == null || v.owner() == null ? 0 : v.owner().length() * 2)
                        + (v == null || v.skinRaw == null ? 0 : v.skinRaw.length))
                .build();
    }

    public static long computeProportionalCacheBytes(long jvmMaxHeapBytes) {
        return MemoryPolicy.AUTO.dedup().bytes(jvmMaxHeapBytes);
    }

    public record Metrics(long budgetBytes, long hits, long misses, long evictions) {}

    /** Cumulative across the six shared caches. Batch-local maps and explicit clears are not evictions. */
    public Metrics metrics() {
        CacheStats total = blockStateIdByHash.stats().plus(blockStateById.stats())
                .plus(itemMetaIdByHash.stats()).plus(itemMetaById.stats())
                .plus(skullProfileIdByHash.stats()).plus(skullProfileById.stats());
        return new Metrics(maxCacheWeightBytes, total.hitCount(), total.missCount(), total.evictionCount());
    }

    /** Live byte weights, not the configured maximum. Never force maintenance on a status read. */
    public long estimatedResidentBytes() {
        return liveWeight(blockStateIdByHash) + liveWeight(blockStateById)
                + liveWeight(itemMetaIdByHash) + liveWeight(itemMetaById)
                + liveWeight(skullProfileIdByHash) + liveWeight(skullProfileById);
    }

    private static long liveWeight(Cache<?, ?> cache) {
        return cache.policy().eviction().map(policy -> policy.weightedSize().orElse(0L)).orElse(0L);
    }

    public long maxCacheWeightBytes() {
        return maxCacheWeightBytes;
    }

    public void resize(long newMaxCacheWeightBytes) {
        long clamped = Math.max(256L * 1024L, newMaxCacheWeightBytes);
        this.maxCacheWeightBytes = clamped;
        long blockStateIdWeight = Math.max(8L * 1024L, (clamped * 2L) / 100L);
        long blockStateValWeight = Math.max(20L * 1024L, (clamped * 8L) / 100L);
        long itemMetaIdWeight = Math.max(128L * 1024L, (clamped * 65L) / 100L);
        long itemMetaValWeight = Math.max(16L * 1024L, (clamped * 5L) / 100L);
        long skullIdWeight = Math.max(32L * 1024L, (clamped * 15L) / 100L);
        long skullValWeight = Math.max(16L * 1024L, (clamped * 5L) / 100L);

        blockStateIdByHash.policy().eviction().ifPresent(e -> e.setMaximum(blockStateIdWeight));
        blockStateById.policy().eviction().ifPresent(e -> e.setMaximum(blockStateValWeight));
        itemMetaIdByHash.policy().eviction().ifPresent(e -> e.setMaximum(itemMetaIdWeight));
        itemMetaById.policy().eviction().ifPresent(e -> e.setMaximum(itemMetaValWeight));
        skullProfileIdByHash.policy().eviction().ifPresent(e -> e.setMaximum(skullIdWeight));
        skullProfileById.policy().eviction().ifPresent(e -> e.setMaximum(skullValWeight));
    }

    /**
     * Resolves or inserts a blockstate string into {@code <prefix>blockstate_map}, returning its compact 4-byte ID.
     */
    public int resolveBlockStateId(Connection connection, String prefix, int materialId, String stateStr) throws SQLException {
        if (stateStr == null || stateStr.isEmpty()) {
            return 0;
        }
        String sanitized = BinaryCodecSupport.sanitizePostgresText(stateStr);
        byte[] hash = sha256((materialId + ":" + sanitized).getBytes(StandardCharsets.UTF_8));
        ByteArrayKey key = new ByteArrayKey(hash);
        Namespace ns = cacheNamespace(connection, prefix);
        Integer cached = ns == null ? null : blockStateIdByHash.getIfPresent(new ScopedKey<>(ns, key));
        if (cached != null) {
            return cached;
        }

        String table = PostgresSchema.validatePrefix(prefix) + "blockstate_map";
        int id = insertOrSelectInt(
                connection,
                "INSERT INTO " + table + " (state_hash, material_id, state_str) VALUES (?, ?, ?) "
                        + "ON CONFLICT (state_hash) DO NOTHING RETURNING id",
                "SELECT id FROM " + table + " WHERE state_hash = ? LIMIT 1",
                hash,
                ps -> {
                    ps.setBytes(1, hash);
                    ps.setInt(2, materialId);
                    ps.setString(3, sanitized);
                });
        if (ns != null) {
            blockStateIdByHash.put(new ScopedKey<>(ns, key), id);
            blockStateById.put(new ScopedKey<>(ns, id), sanitized);
        }
        return id;
    }

    public String loadBlockState(Connection connection, String prefix, int stateId) throws SQLException {
        if (stateId <= 0) {
            return null;
        }
        Namespace ns = cacheNamespace(connection, prefix);
        String cached = ns == null ? null : blockStateById.getIfPresent(new ScopedKey<>(ns, stateId));
        if (cached != null) {
            return cached;
        }
        String table = PostgresSchema.validatePrefix(prefix) + "blockstate_map";
        try (PreparedStatement ps = connection.prepareStatement("SELECT state_str FROM " + table + " WHERE id = ? LIMIT 1")) {
            ps.setInt(1, stateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String value = rs.getString(1);
                    if (ns != null && value != null) {
                        blockStateById.put(new ScopedKey<>(ns, stateId), value);
                    }
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Resolves or inserts compressed item/block metadata bytes into {@code <prefix>item_meta_map}.
     */
    public long resolveItemMetaId(Connection connection, String prefix, byte[] data) throws SQLException {
        if (data == null || data.length == 0) {
            return 0L;
        }
        byte[] hash = sha256(data);
        ByteArrayKey key = new ByteArrayKey(hash);
        Namespace ns = cacheNamespace(connection, prefix);
        Long cached = ns == null ? null : itemMetaIdByHash.getIfPresent(new ScopedKey<>(ns, key));
        if (cached != null) {
            return cached;
        }

        String table = PostgresSchema.validatePrefix(prefix) + "item_meta_map";
        long id = insertOrSelectLong(
                connection,
                "INSERT INTO " + table + " (meta_hash, data) VALUES (?, ?) "
                        + "ON CONFLICT (meta_hash) DO NOTHING RETURNING id",
                "SELECT id FROM " + table + " WHERE meta_hash = ? LIMIT 1",
                hash,
                ps -> {
                    ps.setBytes(1, hash);
                    ps.setBytes(2, data);
                });
        if (ns != null) {
            itemMetaIdByHash.put(new ScopedKey<>(ns, key), id);
            itemMetaById.put(new ScopedKey<>(ns, id), data.clone());
        }
        return id;
    }

    public byte[] loadItemMeta(Connection connection, String prefix, long metaId) throws SQLException {
        if (metaId <= 0L) {
            return null;
        }
        Namespace ns = cacheNamespace(connection, prefix);
        byte[] cached = ns == null ? null : itemMetaById.getIfPresent(new ScopedKey<>(ns, metaId));
        if (cached != null) {
            return cached.clone();
        }
        String table = PostgresSchema.validatePrefix(prefix) + "item_meta_map";
        try (PreparedStatement ps = connection.prepareStatement("SELECT data FROM " + table + " WHERE id = ? LIMIT 1")) {
            ps.setLong(1, metaId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    byte[] value = rs.getBytes(1);
                    if (ns != null && value != null) {
                        itemMetaById.put(new ScopedKey<>(ns, metaId), value.clone());
                    }
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * Resolves or inserts a deduplicated skull profile into {@code <prefix>skull_profile_map}.
     */
    public int resolveSkullProfileId(Connection connection, String prefix, String owner, byte[] skinRaw) throws SQLException {
        String cleanOwner = BinaryCodecSupport.sanitizePostgresText(owner);
        byte[] hash = profileHash(cleanOwner, skinRaw);
        ByteArrayKey key = new ByteArrayKey(hash);
        Namespace ns = cacheNamespace(connection, prefix);
        Integer cached = ns == null ? null : skullProfileIdByHash.getIfPresent(new ScopedKey<>(ns, key));
        if (cached != null) {
            return cached;
        }

        String table = PostgresSchema.validatePrefix(prefix) + "skull_profile_map";
        int id = insertProfile(connection, table, cleanOwner, skinRaw, hash);
        if (ns != null) {
            skullProfileIdByHash.put(new ScopedKey<>(ns, key), id);
            skullProfileById.put(new ScopedKey<>(ns, id), new SkullProfile(cleanOwner, skinRaw));
        }
        return id;
    }

    private static int insertProfile(Connection connection, String table, String cleanOwner, byte[] skinRaw, byte[] hash) throws SQLException {
        return insertOrSelectInt(
                connection,
                "INSERT INTO " + table + " (profile_hash, owner, skin_raw) VALUES (?, ?, ?) "
                        + "ON CONFLICT (profile_hash) DO NOTHING RETURNING id",
                "SELECT id FROM " + table + " WHERE profile_hash = ? LIMIT 1",
                hash,
                ps -> {
                    ps.setBytes(1, hash);
                    if (cleanOwner == null) {
                        ps.setNull(2, Types.VARCHAR);
                    }
                    else {
                        ps.setString(2, cleanOwner);
                    }
                    if (skinRaw == null) {
                        ps.setNull(3, Types.BINARY);
                    }
                    else {
                        ps.setBytes(3, skinRaw);
                    }
                });
    }

    private static byte[] profileHash(String cleanOwner, byte[] skinRaw) {
        byte[] ownerBytes = cleanOwner == null ? new byte[0] : cleanOwner.getBytes(StandardCharsets.UTF_8);
        byte[] skinBytes = skinRaw == null ? new byte[0] : skinRaw;
        // Lengths distinguish null/empty and make both byte fields unambiguous.
        byte[] combined = new byte[ownerBytes.length + 8 + skinBytes.length];
        java.nio.ByteBuffer.wrap(combined).putInt(cleanOwner == null ? -1 : ownerBytes.length).putInt(skinRaw == null ? -1 : skinBytes.length);
        System.arraycopy(ownerBytes, 0, combined, 8, ownerBytes.length);
        System.arraycopy(skinBytes, 0, combined, ownerBytes.length + 8, skinBytes.length);

        return sha256(combined);
    }

    public SkullProfile loadSkullProfile(Connection connection, String prefix, int profileId) throws SQLException {
        if (profileId <= 0) {
            return null;
        }
        Namespace ns = cacheNamespace(connection, prefix);
        SkullProfile cached = ns == null ? null : skullProfileById.getIfPresent(new ScopedKey<>(ns, profileId));
        if (cached != null) {
            return cached;
        }
        String table = PostgresSchema.validatePrefix(prefix) + "skull_profile_map";
        try (PreparedStatement ps = connection.prepareStatement("SELECT owner, skin_raw FROM " + table + " WHERE id = ? LIMIT 1")) {
            ps.setInt(1, profileId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    SkullProfile profile = new SkullProfile(rs.getString(1), rs.getBytes(2));
                    if (ns != null) {
                        skullProfileById.put(new ScopedKey<>(ns, profileId), profile);
                    }
                    return profile;
                }
            }
        }
        return null;
    }

    public void clearCaches() {
        blockStateIdByHash.invalidateAll();
        blockStateById.invalidateAll();
        itemMetaIdByHash.invalidateAll();
        itemMetaById.invalidateAll();
        skullProfileIdByHash.invalidateAll();
        skullProfileById.invalidateAll();
    }

    /** Per write batch. The consumer uses SQL BEGIN/COMMIT (not JDBC setAutoCommit).
     * Newly inserted IDs must not escape this context before commit is acknowledged. */
    final class WriteDictionary {
        private final Connection connection;
        private final String prefix;
        private Namespace namespace;
        private final Map<ScopedKey<ByteArrayKey>, Long> items = new HashMap<>();
        private final Map<ScopedKey<ByteArrayKey>, Integer> profiles = new HashMap<>();

        WriteDictionary(Connection connection, String prefix) {
            this.connection = connection;
            this.prefix = PostgresSchema.validatePrefix(prefix);
        }

        private Namespace namespace() throws SQLException {
            if (namespace == null) {
                namespace = currentNamespace(connection, prefix);
            }
            return namespace;
        }

        Long[] itemIds(byte[][] values) throws SQLException {
            Long[] ids = new Long[values.length];
            int first = firstNonNullIndex(values);
            if (first == values.length) {
                return ids; // ordinary block changes carry no metadata
            }
            Map<ByteArrayKey, byte[]> missing = new LinkedHashMap<>();
            ByteArrayKey[] hashes = collectMissingItems(values, first, ids, missing);
            if (missing.isEmpty()) {
                return ids;
            }
            String table = prefix + "item_meta_map";
            batchInsertMissingItems(table, missing);
            resolveConflictedItems(table, missing);
            fillResolvedItemIds(values, hashes, ids);
            return ids;
        }

        private static int firstNonNullIndex(byte[][] values) {
            int first = 0;
            while (first < values.length && values[first] == null) {
                first++;
            }
            return first;
        }

        private ByteArrayKey[] collectMissingItems(
                byte[][] values,
                int first,
                Long[] ids,
                Map<ByteArrayKey, byte[]> missing) throws SQLException {
            ByteArrayKey[] hashes = new ByteArrayKey[values.length];
            for (int i = first; i < values.length; i++) {
                if (values[i] == null) {
                    continue;
                }
                ByteArrayKey hash = new ByteArrayKey(sha256(values[i]));
                hashes[i] = hash;
                ScopedKey<ByteArrayKey> key = new ScopedKey<>(namespace(), hash);
                Long cached = items.get(key);
                if (cached == null) {
                    cached = itemMetaIdByHash.getIfPresent(key);
                }
                if (cached == null) {
                    missing.putIfAbsent(hash, values[i]);
                }
                else {
                    ids[i] = cached;
                }
            }
            return hashes;
        }

        private void batchInsertMissingItems(String table, Map<ByteArrayKey, byte[]> missing) throws SQLException {
            byte[][] distinct = missing.keySet().stream().map(key -> key.bytes).toArray(byte[][]::new);
            Array hashArray = null;
            Array dataArray = null;
            String sql = "INSERT INTO " + table
                    + "(meta_hash,data) SELECT * FROM unnest(?::bytea[],?::bytea[]) ORDER BY 1 "
                    + "ON CONFLICT(meta_hash) DO NOTHING RETURNING meta_hash,id";
            try (PreparedStatement insert = connection.prepareStatement(sql)) {
                hashArray = connection.createArrayOf("bytea", distinct);
                dataArray = connection.createArrayOf("bytea", missing.values().toArray(byte[][]::new));
                insert.setArray(1, hashArray);
                insert.setArray(2, dataArray);
                readLongIdsByHash(insert, namespace, items);
            }
            finally {
                freeQuietly(hashArray);
                freeQuietly(dataArray);
            }
        }

        private void resolveConflictedItems(String table, Map<ByteArrayKey, byte[]> missing) throws SQLException {
            List<byte[]> unresolved = collectUnresolvedHashes(namespace, missing.keySet(), items);
            if (unresolved == null) {
                return;
            }
            // Separate statement: under READ COMMITTED, must see rows won by a concurrent inserter
            // after ON CONFLICT waits. A single CTE snapshot cannot guarantee this.
            Array unresolvedArray = null;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT meta_hash,id FROM " + table + " WHERE meta_hash=ANY(?::bytea[])")) {
                unresolvedArray = connection.createArrayOf("bytea", unresolved.toArray(byte[][]::new));
                select.setArray(1, unresolvedArray);
                readLongIdsByHash(select, namespace, items);
            }
            finally {
                freeQuietly(unresolvedArray);
            }
        }

        private void fillResolvedItemIds(byte[][] values, ByteArrayKey[] hashes, Long[] ids) throws SQLException {
            for (int i = 0; i < values.length; i++) {
                if (values[i] != null && ids[i] == null) {
                    ids[i] = items.get(new ScopedKey<>(namespace, hashes[i]));
                    if (ids[i] == null) {
                        throw new SQLException("Unresolved metadata reference", "40001");
                    }
                }
            }
        }

        Integer[] profileIds(SkullProfile[] values) throws SQLException {
            Integer[] ids = new Integer[values.length];
            Map<ByteArrayKey, SkullProfile> missing = new LinkedHashMap<>();
            ByteArrayKey[] hashes = collectMissingProfiles(values, ids, missing);
            if (missing.isEmpty()) {
                return ids;
            }
            String table = prefix + "skull_profile_map";
            batchInsertMissingProfiles(table, missing);
            resolveConflictedProfiles(table, missing);
            fillResolvedProfileIds(hashes, ids);
            return ids;
        }

        private ByteArrayKey[] collectMissingProfiles(
                SkullProfile[] values,
                Integer[] ids,
                Map<ByteArrayKey, SkullProfile> missing) throws SQLException {
            ByteArrayKey[] hashes = new ByteArrayKey[values.length];
            for (int i = 0; i < values.length; i++) {
                SkullProfile profile = values[i];
                ByteArrayKey hash = new ByteArrayKey(profileHash(profile.owner, profile.skinRaw));
                hashes[i] = hash;
                ScopedKey<ByteArrayKey> key = new ScopedKey<>(namespace(), hash);
                Integer cached = profiles.get(key);
                if (cached == null) {
                    cached = skullProfileIdByHash.getIfPresent(key);
                }
                if (cached == null) {
                    missing.putIfAbsent(hash, profile);
                }
                else {
                    ids[i] = cached;
                }
            }
            return hashes;
        }

        private void batchInsertMissingProfiles(String table, Map<ByteArrayKey, SkullProfile> missing)
                throws SQLException {
            Array hashArray = null;
            Array owners = null;
            Array skins = null;
            String sql = "INSERT INTO " + table
                    + "(profile_hash,owner,skin_raw) SELECT * FROM unnest(?::bytea[],?::text[],?::bytea[]) ORDER BY 1 "
                    + "ON CONFLICT(profile_hash) DO NOTHING RETURNING profile_hash,id";
            try (PreparedStatement insert = connection.prepareStatement(sql)) {
                hashArray = connection.createArrayOf("bytea", missing.keySet().stream().map(k -> k.bytes).toArray(byte[][]::new));
                owners = connection.createArrayOf("text", missing.values().stream().map(v -> v.owner).toArray(String[]::new));
                skins = connection.createArrayOf("bytea", missing.values().stream().map(v -> v.skinRaw).toArray(byte[][]::new));
                insert.setArray(1, hashArray);
                insert.setArray(2, owners);
                insert.setArray(3, skins);
                readIntIdsByHash(insert, namespace, profiles);
            }
            finally {
                freeQuietly(hashArray);
                freeQuietly(owners);
                freeQuietly(skins);
            }
        }

        private void resolveConflictedProfiles(String table, Map<ByteArrayKey, SkullProfile> missing)
                throws SQLException {
            List<byte[]> unresolved = collectUnresolvedHashes(namespace, missing.keySet(), profiles);
            if (unresolved == null) {
                return;
            }
            // Separate statement: under READ COMMITTED, must see rows won by a concurrent inserter
            // after ON CONFLICT waits. A single CTE snapshot cannot guarantee this.
            Array unresolvedArray = null;
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT profile_hash,id FROM " + table + " WHERE profile_hash=ANY(?::bytea[])")) {
                unresolvedArray = connection.createArrayOf("bytea", unresolved.toArray(byte[][]::new));
                select.setArray(1, unresolvedArray);
                readIntIdsByHash(select, namespace, profiles);
            }
            finally {
                freeQuietly(unresolvedArray);
            }
        }

        private void fillResolvedProfileIds(ByteArrayKey[] hashes, Integer[] ids) throws SQLException {
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] == null) {
                    ids[i] = profiles.get(new ScopedKey<>(namespace, hashes[i]));
                }
                if (ids[i] == null) {
                    throw new SQLException("Unresolved skull profile reference", "40001");
                }
            }
        }

        private static <V> List<byte[]> collectUnresolvedHashes(
                Namespace ns,
                Set<ByteArrayKey> candidateKeys,
                Map<ScopedKey<ByteArrayKey>, V> resolvedMap) {
            List<byte[]> unresolved = null;
            for (ByteArrayKey key : candidateKeys) {
                if (!resolvedMap.containsKey(new ScopedKey<>(ns, key))) {
                    if (unresolved == null) {
                        unresolved = new ArrayList<>();
                    }
                    unresolved.add(key.bytes);
                }
            }
            return unresolved;
        }

        private static void readLongIdsByHash(
                PreparedStatement statement,
                Namespace ns,
                Map<ScopedKey<ByteArrayKey>, Long> target) throws SQLException {
            try (ResultSet rs = statement.executeQuery()) {
                while (rs != null && rs.next()) {
                    target.put(new ScopedKey<>(ns, new ByteArrayKey(rs.getBytes(1))), rs.getLong(2));
                }
            }
        }

        private static void readIntIdsByHash(
                PreparedStatement statement,
                Namespace ns,
                Map<ScopedKey<ByteArrayKey>, Integer> target) throws SQLException {
            try (ResultSet rs = statement.executeQuery()) {
                while (rs != null && rs.next()) {
                    target.put(new ScopedKey<>(ns, new ByteArrayKey(rs.getBytes(1))), rs.getInt(2));
                }
            }
        }

        private static void freeQuietly(java.sql.Array array) {
            if (array != null) {
                try {
                    array.free();
                }
                catch (SQLException ignored) {
                }
            }
        }

        void finished(boolean committed) {
            if (committed) {
                itemMetaIdByHash.putAll(items);
                skullProfileIdByHash.putAll(profiles);
            }
            items.clear();
            profiles.clear();
        }
    }

    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private static int insertOrSelectInt(Connection connection, String insertSql, String selectSql, byte[] hash, StatementBinder binder) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
            binder.bind(insert);
            try (ResultSet rs = insert.executeQuery()) {
                if (rs != null && rs.next()) {
                    return rs.getInt(1);
                }
            }
        }
        try (PreparedStatement select = connection.prepareStatement(selectSql)) {
            select.setBytes(1, hash);
            try (ResultSet rs = select.executeQuery()) {
                if (rs != null && rs.next()) {
                    return rs.getInt(1);
                }
            }
        }
        throw new SQLException("Failed to resolve deduplication ID after ON CONFLICT");
    }

    private static long insertOrSelectLong(Connection connection, String insertSql, String selectSql, byte[] hash, StatementBinder binder) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
            binder.bind(insert);
            try (ResultSet rs = insert.executeQuery()) {
                if (rs != null && rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        try (PreparedStatement select = connection.prepareStatement(selectSql)) {
            select.setBytes(1, hash);
            try (ResultSet rs = select.executeQuery()) {
                if (rs != null && rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        throw new SQLException("Failed to resolve deduplication BIGINT ID after ON CONFLICT");
    }

    public static byte[] sha256(byte[] input) {
        Objects.requireNonNull(input, "input");
        MessageDigest digest = SHA256_DIGEST.get();
        digest.reset();
        return digest.digest(input);
    }

    private static final class ByteArrayKey {
        private final byte[] bytes;
        private final int hashCode;

        private ByteArrayKey(byte[] bytes) {
            this.bytes = bytes;
            this.hashCode = Arrays.hashCode(bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ByteArrayKey && Arrays.equals(bytes, ((ByteArrayKey) other).bytes);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }
}
