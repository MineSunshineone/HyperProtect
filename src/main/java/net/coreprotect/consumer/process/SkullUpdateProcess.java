package net.coreprotect.consumer.process;

import java.sql.Statement;

import org.bukkit.block.BlockState;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.statement.SkullStatement;
import net.coreprotect.utility.BlockUtils;

class SkullUpdateProcess {

    static void process(Statement statement, Object object, int rowId) {
        /*
         * We're switching blocks around quickly.
         * This block could already be removed again by the time the server tries to modify it.
         * Ignore any errors.
         */
        if (object instanceof BlockState && statement != null) {
            BlockState block = (BlockState) object;
            try {
                String table = net.coreprotect.database.TablePrefix.current().readTable("skull", ConfigHandler.databaseType);
                SkullStatement.SkullData data = SkullStatement.loadSkullData(statement.getConnection(), table, rowId);
                BlockUtils.updateBlock(block, () -> SkullStatement.applySkullData(block, data));
            }
            catch (Exception ignored) {
            }
        }
    }
}
