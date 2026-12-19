package top.minesunshineone.hyperprotect.ingest;

import java.sql.Statement;
import java.util.List;

import org.bukkit.Location;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.logger.ChatLogger;
import net.coreprotect.database.logger.CommandLogger;
import net.coreprotect.database.logger.EntityKillLogger;
import net.coreprotect.database.logger.PlayerKillLogger;
import net.coreprotect.database.logger.SignTextLogger;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.entity.EntityUtil;

/** Dispatch immutable payload shapes without a second lookup in the mutable consumer maps. */
public final class PayloadWriter {
    private PayloadWriter() {}

    public static void message(ConsumerWriteBatch batch, int index, Object payload, String actor, String message, boolean command) {
        if (!(payload instanceof AuditPayload.Message event) || message == null) return;
        if (command) CommandLogger.log(batch, index, event.timestamp(), event.location(), actor, message);
        else ChatLogger.log(batch, index, event.timestamp(), event.location(), actor, message);
    }

    public static void playerKill(ConsumerWriteBatch batch, int index, String actor, Object payload) {
        if (payload instanceof AuditPayload.PlayerKill event && event.victim() != null) {
            PlayerKillLogger.log(batch, index, actor, event.location().clone(), event.victim());
        }
    }

    public static void entityKill(ConsumerWriteBatch batch, int index, String actor, Object payload, List<Object> data) {
        if (payload instanceof AuditPayload.EntityKill event && event.type() != null && data != null) {
            EntityKillLogger.log(batch, batch, batch, index, actor, event.location().clone(), data, event.type());
        }
    }

    public static void spawn(Statement statement, Object payload, int rowId) {
        if (!(payload instanceof AuditPayload.Spawn event) || statement == null) return;
        List<Object> data;
        try {
            String table = net.coreprotect.database.TablePrefix.current().readTable("entity", ConfigHandler.databaseType);
            data = EntityStatement.loadDataById(statement.getConnection(), table, rowId);
        }
        catch (Exception e) {
            String query = "SELECT data FROM " + ConfigHandler.prefix + "entity WHERE rowid=" + rowId + " LIMIT 1 OFFSET 0";
            data = EntityStatement.getData(statement, query);
        }
        if (event.type() == null) {
            int typeId = event.storedType();
            EntityUtil.spawnEntity(event.block(), EntitySpawnTracking.resolveKillType(typeId, data), data, Integer.toString(typeId));
        }
        else EntityUtil.spawnEntity(event.block(), event.type(), data);
    }

    public static void sign(ConsumerWriteBatch batch, int index, String actor, Object position, AuditPayload.Sign sign, AuditEvent event) {
        if (!(position instanceof Location location) || sign == null) return;
        String[] lines = sign.lines();
        SignTextLogger.log(batch, index, actor, location, event.replacedData(), event.data(), sign.secondaryColor(),
                sign.flags(), sign.waxed(), sign.front(), lines[0], lines[1], lines[2], lines[3],
                lines[4], lines[5], lines[6], lines[7], event.value());
    }
}
