package top.minesunshineone.hyperprotect.lookup;

import static net.coreprotect.database.lookup.BlockLookup.buildEntityKillBlockLookupSql;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.model.action.LookupActions;

/** Resolve the exact event keys before narrowing event time and spatial predicates. */
public final class EntityHistory {
    private EntityHistory() {}

    public record EntityBlockTarget(long[] rowIds, long minTime, Long maxTime, int[] worldIds, int[] gridXs, int[] gridZs) {}

    private record SpawnRow(long blockRowId, long killRowId, long spawnTime,
            Integer killWorldId, Integer killBlockX, Integer killBlockZ) {
        boolean hasKillCoords() {
            return killWorldId != null && killBlockX != null && killBlockZ != null;
        }
    }

    private record KillResolution(boolean foundKill, boolean killCoordsConfirmed, Long killTime) {
        static final KillResolution NONE = new KillResolution(false, false, null);
    }

    private record TimeWindow(long minTime, Long maxTime) {
    }

    public static EntityBlockTarget resolve(Statement statement, int entitySpawnRowId, long minimumTime, DatabaseType type) throws SQLException {
        List<Long> ids = new ArrayList<>();
        TablePrefix prefix = TablePrefix.current();
        SpawnRow spawnRow = loadEntitySpawnRow(statement, prefix, entitySpawnRowId, ids);
        long spawnTime = spawnRow.spawnTime();
        SpawnPoint originPoint = null;
        if (spawnRow.blockRowId() > 0L) {
            // The tracking timestamp and origin are hints, not authority for migrated/delayed events.
            // Resolve only this ID before sorting/counting it together with its kill, even on page 2.
            originPoint = resolveSpawnPoint(statement, prefix, spawnRow.blockRowId(), minimumTime, spawnTime);
            if (originPoint == null) {
                ids.clear();
            }
            else {
                spawnTime = originPoint.time();
            }
        }
        KillResolution kill = resolveKill(statement, prefix, type, spawnRow, minimumTime, spawnTime, ids);
        if (ids.isEmpty()) {
            return new EntityBlockTarget(new long[] { 0L }, minimumTime, null, null, null, null);
        }
        long[] result = toLongArray(ids);
        boolean hasSpawn = spawnRow.blockRowId() > 0L && ids.contains(Long.valueOf(spawnRow.blockRowId()));
        TimeWindow window = resolveTimeWindow(minimumTime, hasSpawn, spawnTime, kill);
        return buildTargetWithGrids(result, window, hasSpawn, originPoint, spawnRow, kill);
    }

    private static SpawnRow loadEntitySpawnRow(Statement statement, TablePrefix prefix, int entitySpawnRowId,
            List<Long> ids) throws SQLException {
        LookupRaw.SqlBuilder spawnSql = new LookupRaw.SqlBuilder();
        spawnSql.append("SELECT block_rowid,kill_rowid,time,current_wid,x,z FROM ").append(prefix.table("entity_spawn"))
                .append(" WHERE rowid = ?").addInt(entitySpawnRowId);
        try (PreparedStatement ps = spawnSql.build().prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            if (!results.next()) {
                return new SpawnRow(0L, 0L, 0L, null, null, null);
            }
            long blockRowId = results.getLong("block_rowid");
            long killRowId = results.getLong("kill_rowid");
            long spawnTime = results.getLong("time");
            Integer killWorldId = readNullableInt(results, "current_wid");
            Integer killBlockX = readNullableFloorBlock(results, "x");
            Integer killBlockZ = readNullableFloorBlock(results, "z");
            if (blockRowId > 0L) {
                ids.add(Long.valueOf(blockRowId));
            }
            return new SpawnRow(blockRowId, killRowId, spawnTime, killWorldId, killBlockX, killBlockZ);
        }
    }

    private static Integer readNullableInt(ResultSet results, String column) throws SQLException {
        int value = results.getInt(column);
        return results.wasNull() ? null : Integer.valueOf(value);
    }

    private static Integer readNullableFloorBlock(ResultSet results, String column) throws SQLException {
        double value = results.getDouble(column);
        return results.wasNull() ? null : Integer.valueOf((int) Math.floor(value));
    }

    private static KillResolution resolveKill(Statement statement, TablePrefix prefix, DatabaseType type,
            SpawnRow spawnRow, long minimumTime, long spawnTime, List<Long> ids) throws SQLException {
        if (spawnRow.killRowId() <= 0L) {
            return KillResolution.NONE;
        }
        Long killTime = EntityStatement.findTime(statement.getConnection(), spawnRow.killRowId());
        if (killTime != null) {
            KillResolution timed = resolveTimedKill(statement, prefix, type, spawnRow, minimumTime, killTime, ids);
            if (timed.foundKill()) {
                return timed;
            }
        }
        return resolveFallbackKill(statement, prefix, type, spawnRow, minimumTime, spawnTime, killTime, ids);
    }

    private static KillResolution resolveTimedKill(Statement statement, TablePrefix prefix, DatabaseType type,
            SpawnRow spawnRow, long minimumTime, Long killTime, List<Long> ids) throws SQLException {
        long killEpoch = killTime.longValue();
        long tightMin = Math.max(minimumTime, killEpoch - 5L);
        long tightMax = killEpoch + 5L;
        if (tightMin <= tightMax && spawnRow.hasKillCoords()) {
            boolean found = appendBlockRowIds(statement,
                    buildEntityKillBlockLookupSql(prefix, type, spawnRow.killRowId(), tightMin, tightMax,
                            spawnRow.blockRowId(), spawnRow.killWorldId(), spawnRow.killBlockX(), spawnRow.killBlockZ()),
                    ids);
            if (found) {
                return new KillResolution(true, true, killTime);
            }
        }
        long windowMin = Math.max(minimumTime, killEpoch - 60L);
        long windowMax = killEpoch + 60L;
        if (windowMin <= windowMax) {
            boolean found = appendBlockRowIds(statement,
                    buildEntityKillBlockLookupSql(prefix, type, spawnRow.killRowId(), windowMin, windowMax,
                            spawnRow.blockRowId(), null, null, null),
                    ids);
            if (found) {
                return new KillResolution(true, false, killTime);
            }
        }
        return new KillResolution(false, false, killTime);
    }

    private static KillResolution resolveFallbackKill(Statement statement, TablePrefix prefix, DatabaseType type,
            SpawnRow spawnRow, long minimumTime, long spawnTime, Long killTime, List<Long> ids) throws SQLException {
        boolean isPg = type != null && type.isPostgreSQL();
        if (isPg) {
            // On PG/TimescaleDB, never run an unindexed full-history scan when killTime is known (missing row was purged)
            // or without spatial grid bounds when killTime is null.
            if (killTime == null && spawnRow.hasKillCoords()) {
                long candidateTime = Math.max(minimumTime, spawnTime > 0L ? spawnTime - 60L : 0L);
                boolean found = appendBlockRowIds(statement,
                        buildEntityKillBlockLookupSql(prefix, type, spawnRow.killRowId(), candidateTime, null,
                                spawnRow.blockRowId(), spawnRow.killWorldId(), spawnRow.killBlockX(), spawnRow.killBlockZ()),
                        ids);
                return new KillResolution(found, found, null);
            }
            return new KillResolution(false, false, killTime);
        }
        long candidateTime = Math.max(minimumTime, spawnTime);
        boolean found = appendBlockRowIds(statement,
                buildEntityKillBlockLookupSql(prefix, type, spawnRow.killRowId(), candidateTime, null,
                        spawnRow.blockRowId(), null, null, null),
                ids);
        if (!found && (spawnRow.blockRowId() > 0L || candidateTime > minimumTime)) {
            found = appendBlockRowIds(statement,
                    buildEntityKillBlockLookupSql(prefix, type, spawnRow.killRowId(), minimumTime, null, 0L, null, null, null),
                    ids);
        }
        return new KillResolution(found, false, killTime);
    }

    private static long[] toLongArray(List<Long> ids) {
        long[] result = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            result[i] = ids.get(i).longValue();
        }
        return result;
    }

    private static TimeWindow resolveTimeWindow(long minimumTime, boolean hasSpawn, long spawnTime,
            KillResolution kill) {
        if (hasSpawn && spawnTime > 0L && (!kill.foundKill() || kill.killTime() != null)) {
            long low = kill.foundKill() ? Math.min(spawnTime, kill.killTime().longValue()) : spawnTime;
            long high = kill.foundKill() ? Math.max(spawnTime, kill.killTime().longValue()) : spawnTime;
            long minTime = Math.max(minimumTime, Math.max(0L, low - 60L));
            Long maxTime = Long.valueOf(high > Long.MAX_VALUE - 60 ? Long.MAX_VALUE : high + 60L);
            return new TimeWindow(minTime, maxTime);
        }
        if (!hasSpawn && kill.foundKill() && kill.killTime() != null) {
            long killEpoch = kill.killTime().longValue();
            return new TimeWindow(Math.max(minimumTime, Math.max(0L, killEpoch - 60L)), Long.valueOf(killEpoch + 60L));
        }
        if (spawnTime > 0L) {
            return new TimeWindow(Math.max(minimumTime, Math.max(0L, spawnTime - 60L)), null);
        }
        return new TimeWindow(minimumTime, null);
    }

    private static EntityBlockTarget buildTargetWithGrids(long[] rowIds, TimeWindow window, boolean hasSpawn,
            SpawnPoint originPoint, SpawnRow spawnRow, KillResolution kill) {
        boolean spawnCoordsKnown = !hasSpawn || originPoint != null;
        boolean killCoordsKnown = !kill.foundKill() || (kill.killCoordsConfirmed() && spawnRow.hasKillCoords());
        if (!spawnCoordsKnown || !killCoordsKnown) {
            return new EntityBlockTarget(rowIds, window.minTime(), window.maxTime(), null, null, null);
        }
        if (hasSpawn && kill.foundKill()) {
            return new EntityBlockTarget(rowIds, window.minTime(), window.maxTime(),
                    distinctInts(originPoint.world(), spawnRow.killWorldId().intValue()),
                    distinctInts(originPoint.x() >> 7, spawnRow.killBlockX().intValue() >> 7),
                    distinctInts(originPoint.z() >> 7, spawnRow.killBlockZ().intValue() >> 7));
        }
        if (hasSpawn) {
            return new EntityBlockTarget(rowIds, window.minTime(), window.maxTime(),
                    new int[] { originPoint.world() },
                    new int[] { originPoint.x() >> 7 },
                    new int[] { originPoint.z() >> 7 });
        }
        if (kill.foundKill()) {
            return new EntityBlockTarget(rowIds, window.minTime(), window.maxTime(),
                    new int[] { spawnRow.killWorldId().intValue() },
                    new int[] { spawnRow.killBlockX().intValue() >> 7 },
                    new int[] { spawnRow.killBlockZ().intValue() >> 7 });
        }
        return new EntityBlockTarget(rowIds, window.minTime(), window.maxTime(), null, null, null);
    }

    public record SpawnPoint(long time, int world, int x, int z) {}

    public static SpawnPoint resolveSpawnPoint(Statement statement, TablePrefix prefix, long rowId, long minimumTime,
            long hint) throws SQLException {
        String base = "SELECT time,wid,x,z FROM " + prefix.table("block") + " WHERE rowid=? AND action="
                + LookupActions.ENTITY_SPAWN + " AND time>=?";
        boolean narrow = hint > 0L && hint <= Long.MAX_VALUE - 60 && hint + 60 >= minimumTime;
        for (int pass = narrow ? 0 : 1; pass <= 1; pass++) {
            var sql = new LookupRaw.SqlBuilder().append(base).addLong(rowId)
                    .addLong(pass == 0 ? Math.max(minimumTime, hint - 60) : minimumTime);
            if (pass == 0) sql.append(" AND time<=?").addLong(hint + 60);
            try (PreparedStatement ps = sql.append(" LIMIT 1").build().prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                    ResultSet rows = ps.executeQuery()) {
                if (rows.next()) return new SpawnPoint(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4));
            }
        }
        return null;
    }

    private static int[] distinctInts(int first, int second) {
        return first == second ? new int[] { first } : new int[] { first, second };
    }

    private static boolean appendBlockRowIds(Statement statement, LookupRaw.BoundSql query, List<Long> ids) throws SQLException {
        try (PreparedStatement ps = query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            boolean found = false;
            while (results.next()) {
                found = true;
                ids.add(Long.valueOf(results.getLong("id")));
            }
            return found;
        }
    }
}
