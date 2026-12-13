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

    public static EntityBlockTarget resolve(Statement statement, int entitySpawnRowId, long minimumTime, DatabaseType type) throws SQLException {
        List<Long> ids = new ArrayList<>();
        TablePrefix prefix = TablePrefix.current();
        long blockRowId = 0L;
        long killRowId = 0L;
        long spawnTime = 0L;
        Integer originWorldId = null;
        Integer originBlockX = null;
        Integer originBlockZ = null;
        Integer killWorldId = null;
        Integer killBlockX = null;
        Integer killBlockZ = null;

        LookupRaw.SqlBuilder spawnSql = new LookupRaw.SqlBuilder();
        spawnSql.append("SELECT block_rowid,kill_rowid,time,current_wid,x,z FROM ").append(prefix.table("entity_spawn"))
                .append(" WHERE rowid = ?").addInt(entitySpawnRowId);
        try (PreparedStatement ps = spawnSql.build().prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            if (results.next()) {
                blockRowId = results.getLong("block_rowid");
                killRowId = results.getLong("kill_rowid");
                spawnTime = results.getLong("time");
                int wid = results.getInt("current_wid");
                if (!results.wasNull()) {
                    killWorldId = Integer.valueOf(wid);
                }
                double sx = results.getDouble("x");
                if (!results.wasNull()) {
                    killBlockX = Integer.valueOf((int) Math.floor(sx));
                }
                double sz = results.getDouble("z");
                if (!results.wasNull()) {
                    killBlockZ = Integer.valueOf((int) Math.floor(sz));
                }
                if (blockRowId > 0L) {
                    ids.add(Long.valueOf(blockRowId));
                }
            }
        }

        boolean isPg = type != null && type.isPostgreSQL();
        if (blockRowId > 0L) {
            // The tracking timestamp and origin are hints, not authority for migrated/delayed events.
            // Resolve only this ID before sorting/counting it together with its kill, even on page 2.
            SpawnPoint point = resolveSpawnPoint(statement, prefix, blockRowId, minimumTime, spawnTime);
            if (point == null) {
                ids.clear();
            }
            else {
                spawnTime = point.time();
                originWorldId = point.world();
                originBlockX = point.x();
                originBlockZ = point.z();
            }
        }
        boolean foundKill = false;
        boolean killCoordsConfirmed = false;
        Long killTime = null;
        if (killRowId > 0L) {
            killTime = EntityStatement.findTime(statement.getConnection(), killRowId);
            if (killTime != null) {
                long tightMin = Math.max(minimumTime, killTime.longValue() - 5L);
                long tightMax = killTime.longValue() + 5L;
                if (tightMin <= tightMax && killWorldId != null && killBlockX != null && killBlockZ != null) {
                    foundKill = appendBlockRowIds(statement,
                            buildEntityKillBlockLookupSql(prefix, type, killRowId, tightMin, tightMax, blockRowId, killWorldId, killBlockX, killBlockZ), ids);
                    killCoordsConfirmed = foundKill;
                }
                if (!foundKill) {
                    long windowMin = Math.max(minimumTime, killTime.longValue() - 60L);
                    long windowMax = killTime.longValue() + 60L;
                    if (windowMin <= windowMax) {
                        foundKill = appendBlockRowIds(statement,
                                buildEntityKillBlockLookupSql(prefix, type, killRowId, windowMin, windowMax, blockRowId, null, null, null), ids);
                    }
                }
            }
            if (!foundKill) {
                if (isPg) {
                    // On PG/TimescaleDB, never run an unindexed full-history scan when killTime is known (missing row was purged)
                    // or without spatial grid bounds when killTime is null.
                    if (killTime == null && killWorldId != null && killBlockX != null && killBlockZ != null) {
                        long candidateTime = Math.max(minimumTime, spawnTime > 0L ? spawnTime - 60L : 0L);
                        foundKill = appendBlockRowIds(statement,
                                buildEntityKillBlockLookupSql(prefix, type, killRowId, candidateTime, null, blockRowId, killWorldId, killBlockX, killBlockZ), ids);
                        killCoordsConfirmed = foundKill;
                    }
                }
                else {
                    long candidateTime = Math.max(minimumTime, spawnTime);
                    foundKill = appendBlockRowIds(statement,
                            buildEntityKillBlockLookupSql(prefix, type, killRowId, candidateTime, null, blockRowId, null, null, null), ids);
                    if (!foundKill && (blockRowId > 0L || candidateTime > minimumTime)) {
                        foundKill = appendBlockRowIds(statement,
                                buildEntityKillBlockLookupSql(prefix, type, killRowId, minimumTime, null, 0L, null, null, null), ids);
                    }
                }
            }
        }

        if (ids.isEmpty()) {
            return new EntityBlockTarget(new long[] { 0L }, minimumTime, null, null, null, null);
        }

        long[] result = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            result[i] = ids.get(i).longValue();
        }

        boolean hasSpawn = blockRowId > 0L && ids.contains(blockRowId);
        long effectiveMinTime = minimumTime;
        Long effectiveMaxTime = null;
        if (hasSpawn && spawnTime > 0L && (!foundKill || killTime != null)) {
            long low = foundKill ? Math.min(spawnTime, killTime.longValue()) : spawnTime;
            long high = foundKill ? Math.max(spawnTime, killTime.longValue()) : spawnTime;
            effectiveMinTime = Math.max(minimumTime, Math.max(0L, low - 60L));
            effectiveMaxTime = high > Long.MAX_VALUE - 60 ? Long.MAX_VALUE : high + 60L;
        }
        else if (!hasSpawn && foundKill && killTime != null) {
            effectiveMinTime = Math.max(minimumTime, Math.max(0L, killTime.longValue() - 60L));
            effectiveMaxTime = Long.valueOf(killTime.longValue() + 60L);
        }
        else if (spawnTime > 0L) {
            effectiveMinTime = Math.max(minimumTime, Math.max(0L, spawnTime - 60L));
        }

        int[] worldIds = null;
        int[] gridXs = null;
        int[] gridZs = null;
        boolean spawnCoordsKnown = !hasSpawn || (originWorldId != null && originBlockX != null && originBlockZ != null);
        boolean killCoordsKnown = !foundKill || (killCoordsConfirmed && killWorldId != null && killBlockX != null && killBlockZ != null);
        if (spawnCoordsKnown && killCoordsKnown) {
            if (hasSpawn && foundKill) {
                worldIds = distinctInts(originWorldId.intValue(), killWorldId.intValue());
                gridXs = distinctInts(originBlockX.intValue() >> 7, killBlockX.intValue() >> 7);
                gridZs = distinctInts(originBlockZ.intValue() >> 7, killBlockZ.intValue() >> 7);
            }
            else if (hasSpawn) {
                worldIds = new int[] { originWorldId.intValue() };
                gridXs = new int[] { originBlockX.intValue() >> 7 };
                gridZs = new int[] { originBlockZ.intValue() >> 7 };
            }
            else if (foundKill) {
                worldIds = new int[] { killWorldId.intValue() };
                gridXs = new int[] { killBlockX.intValue() >> 7 };
                gridZs = new int[] { killBlockZ.intValue() >> 7 };
            }
        }

        return new EntityBlockTarget(result, effectiveMinTime, effectiveMaxTime, worldIds, gridXs, gridZs);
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
