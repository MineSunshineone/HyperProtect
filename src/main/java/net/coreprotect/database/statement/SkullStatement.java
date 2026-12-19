package net.coreprotect.database.statement;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

import org.bukkit.block.BlockState;
import org.bukkit.block.Skull;

import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

public class SkullStatement {

    public record SkullData(String owner, String skin) {
    }

    private SkullStatement() {
        throw new IllegalStateException("Database class");
    }

    public static int insert(ConsumerWriteBatch batch, int time, String owner, String skin) {
        try {
            return batch.addSkull(time, BinaryCodecSupport.sanitizePostgresText(owner), BinaryCodecSupport.sanitizePostgresText(skin));
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }

        return 0;
    }

    public static SkullData loadSkullData(Connection connection, String table, int rowId) {
        if (connection == null || table == null || table.isEmpty()) {
            return null;
        }
        String sql = "SELECT owner, skin FROM " + table + " WHERE rowid = ? LIMIT 1";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, rowId);
            try (ResultSet resultSet = ps.executeQuery()) {
                if (resultSet.next()) {
                    return new SkullData(resultSet.getString("owner"), resultSet.getString("skin"));
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return null;
    }

    public static void applySkullData(BlockState block, SkullData data) {
        if (!(block instanceof Skull) || data == null) {
            return;
        }
        Skull skull = (Skull) block;
        if (data.owner() != null && !data.owner().isEmpty()) {
            PaperAdapter.ADAPTER.setSkullOwner(skull, data.owner());
        }
        if (data.skin() != null && !data.skin().isEmpty()) {
            PaperAdapter.ADAPTER.setSkullSkin(skull, data.skin());
        }
    }

    public static void getData(Statement statement, BlockState block, String query) {
        if (!(block instanceof Skull)) {
            return;
        }

        Skull skull = (Skull) block;
        try (ResultSet resultSet = statement.executeQuery(query)) {
            while (resultSet.next()) {
                String owner = resultSet.getString("owner");
                if (owner != null && !owner.isEmpty()) {
                    PaperAdapter.ADAPTER.setSkullOwner(skull, owner);
                }

                String skin = resultSet.getString("skin");
                if (skin != null && skin.length() > 0) {
                    PaperAdapter.ADAPTER.setSkullSkin(skull, skin);
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }
}
