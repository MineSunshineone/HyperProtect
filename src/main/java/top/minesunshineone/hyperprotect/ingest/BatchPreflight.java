package top.minesunshineone.hyperprotect.ingest;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.EventPreparationException;
import net.coreprotect.consumer.QueuePayload;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.ConsumerEntitySpawnUpdates;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.model.entity.EntityContainerRollbackUpdate;
import net.coreprotect.model.entity.EntityContainerTransaction;
import net.coreprotect.model.entity.EntityInteraction;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.model.entity.EntitySpawnIdentity;
import net.coreprotect.utility.StringUtils;

/** One pass over a stable batch; identity reads happen only after the preflight commit. */
public final class BatchPreflight {
    private final Set<UUID> uuids = new HashSet<>();
    private final Set<Integer> rowIds = new HashSet<>();
    private final List<EntitySpawnData> transitions = new ArrayList<>();
    private final List<Integer> indices = new ArrayList<>();
    private int next;
    private boolean wroteUsers;

    public boolean wroteUsers() { return wroteUsers; }

    public static BatchPreflight collect(ConsumerWriteBatch batch, List<Object[]> rows, Map<Integer, String[]> users,
            Map<Integer, Object> objects) {
        BatchPreflight result = new BatchPreflight();
        for (int index = 0; index < rows.size(); index++) {
            Object[] row = rows.get(index);
            if (row == null) continue;
            try {
                result.wroteUsers |= preflightUser(batch, row, users);
                int action = (int) row[1];
                switch (action) {
                    case Process.ENTITY_CONTAINER_TRANSACTION, Process.ENTITY_INTERACTION, Process.ENTITY_SPAWN_LOG,
                         Process.ENTITY_SPAWN_UPDATE, Process.ENTITY_CONTAINER_TRANSITION_UPDATE ->
                        result.include(index, action, QueuePayload.primary(objects.get((int) row[0])));
                    default -> { }
                }
            }
            catch (EventPreparationException failure) { throw failure; }
            catch (Exception failure) { throw new EventPreparationException(row, failure); }
        }
        return result;
    }

    private void include(int index, int action, Object value) {
        if (value instanceof EntityContainerTransaction transaction) uuids.add(transaction.getEntityUuid());
        else if (value instanceof EntityInteraction interaction) uuids.add(interaction.getEntityUuid());
        else if (action == Process.ENTITY_SPAWN_LOG && value instanceof EntitySpawnData spawn) {
            if (spawn.getUuid() != null) uuids.add(spawn.getUuid());
        }
        else {
            EntitySpawnData update = getEntitySpawnUpdate(value);
            if (update == null) return;
            transitions.add(update);
            indices.add(index);
            if (update.getPreviousUuid() != null) uuids.add(update.getPreviousUuid());
            if (update.getTrackingRowId() > 0 && update.getUuid() != null) rowIds.add(update.getTrackingRowId());
        }
    }

    public boolean hasUpdates() { return !transitions.isEmpty(); }

    public void prefetchRemaining(ConsumerEntitySpawnUpdates updates, int processed) throws Exception {
        while (next < indices.size() && indices.get(next) <= processed) next++;
        if (next < transitions.size()) updates.prefetch(transitions.subList(next, transitions.size()));
    }

    public void loadIdentities(Connection connection, Map<UUID, EntitySpawnIdentity> identities) throws Exception {
        if (uuids.isEmpty() && rowIds.isEmpty()) return;
        identities.putAll(EntitySpawnStatement.loadIdentities(connection, uuids));
        Map<Integer, EntitySpawnIdentity> identitiesByRowId = EntitySpawnStatement.loadIdentitiesByRowIds(connection, rowIds);
        for (EntitySpawnData spawnData : transitions) {
            UUID uuid = spawnData.getUuid();
            if (uuid == null) {
                continue;
            }

            EntitySpawnIdentity identity = null;
            if (spawnData.getPreviousUuid() != null) {
                identity = identities.get(spawnData.getPreviousUuid());
            }
            if (identity == null && spawnData.getTrackingRowId() > 0) {
                identity = identitiesByRowId.get(spawnData.getTrackingRowId());
            }
            if (identity != null) {
                identities.put(uuid, identity);
            }
        }
    }

    public static EntitySpawnData getEntitySpawnUpdate(Object object) {
        if (object instanceof EntitySpawnData) {
            return (EntitySpawnData) object;
        }
        if (object instanceof EntityContainerRollbackUpdate) {
            return ((EntityContainerRollbackUpdate) object).getTransition();
        }
        return null;
    }

    private static boolean needsUserPreflight(Object[] data,
            Map<Integer, String[]> users) {
        String[] userData = users.get((int) data[0]);
        if (userData == null) {
            return false;
        }
        String user = StringUtils.normalizeUsername(userData[0]);
        String uuid = userData[1];
        boolean hasUuid = uuid != null && !uuid.isEmpty();
        if (!hasUuid && data.length > 1 && data[1] instanceof Integer && Config.getGlobal().API_ENABLED && resolvesUserAfterPreLog((Integer) data[1])) {
            return false;
        }
        return user != null && ConfigHandler.playerIdCache.get(user.toLowerCase(Locale.ROOT)) == null;
    }

    private static boolean resolvesUserAfterPreLog(int action) {
        switch (action) {
            case Process.BLOCK_BREAK:
            case Process.BLOCK_PLACE:
            case Process.SIGN_TEXT:
            case Process.CONTAINER_BREAK:
            case Process.PLAYER_INTERACTION:
            case Process.CONTAINER_TRANSACTION:
            case Process.STRUCTURE_GROWTH:
            case Process.PLAYER_CHAT:
            case Process.PLAYER_COMMAND:
            case Process.PLAYER_LOGOUT:
            case Process.ENTITY_KILL:
            case Process.NATURAL_BLOCK_BREAK:
            case Process.PLAYER_KILL:
            case Process.ITEM_TRANSACTION:
            case Process.ENTITY_SPAWN_LOG:
            case Process.ENTITY_CONTAINER_TRANSACTION:
            case Process.ENTITY_INTERACTION:
                return true;
            default:
                return false;
        }
    }

    private static boolean preflightUser(ConsumerWriteBatch batch, Object[] data,
            Map<Integer, String[]> users) throws Exception {
        if (needsUserPreflight(data, users)) {
            String[] userData = users.get((int) data[0]);
            batch.resolveUserId(StringUtils.normalizeUsername(userData[0]), userData[1]);
            return true;
        }
        return false;
    }
}
