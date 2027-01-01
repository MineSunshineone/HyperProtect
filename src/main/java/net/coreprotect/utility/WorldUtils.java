package net.coreprotect.utility;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.services.CoreProtectRuntime;

public class WorldUtils {

    private WorldUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static boolean ownsBlock(World world, int blockX, int blockZ) {
        return ownsBlock(world, blockX, blockZ, ConfigHandler.isFolia);
    }

    static boolean ownsBlock(World world, int blockX, int blockZ, boolean folia) {
        return !folia || Bukkit.isOwnedByCurrentRegion(world, blockX >> 4, blockZ >> 4);
    }

    public static int getWorldId(String name) {
        try {
            return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.WORLDS, name, true);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return -1;
        }
    }

    public static int findHistoricalWorldId(String name) throws SQLException {
        Integer cached = ConfigHandler.worlds.get(name);
        return cached != null ? cached : -1;
    }

    public static int findWorldId(Connection connection, String name) throws SQLException {
        Integer cached = ConfigHandler.worlds.get(name);
        if (cached != null) {
            return cached;
        }

        try (PreparedStatement statement = connection.prepareStatement("SELECT id, world FROM " + ConfigHandler.prefix + "world WHERE world = ?")) {
            statement.setString(1, name);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    if (name.equals(results.getString("world"))) {
                        long id = results.getLong("id");
                        return id >= 0 && id <= Integer.MAX_VALUE ? (int) id : -1;
                    }
                }
            }
        }
        return -1;
    }

    public static String getWorldName(int id) {
        try {
            String name = ConfigHandler.getIdentifierValue(ConfigHandler.CacheType.WORLDS, id);
            return name == null ? "" : name;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return "";
        }
    }

    public static int matchWorld(String name) {
        if (name == null) {
            return -1;
        }

        try {
            // Parse wid:# parameter used internally for /co tp click events
            if (name.startsWith("wid:")) {
                return matchWorldByWid(name.substring("wid:".length()));
            }

            // Determine closest match on world name
            String normalizedName = name.replaceFirst("#", "").toLowerCase(java.util.Locale.ROOT).trim();
            if (normalizedName.isEmpty()) {
                return -1;
            }

            String matchedName = findClosestLoadedWorldName(normalizedName);
            if (matchedName.isEmpty()) {
                return -1;
            }
            if (CoreProtectRuntime.hasBoundActiveRuntime() && !CoreProtectRuntime.active().isReadyForCommand()) {
                return ConfigHandler.worlds.getOrDefault(matchedName, -1);
            }
            return getWorldId(matchedName);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return -1;
        }
    }

    private static int matchWorldByWid(String nameWid) {
        if (!isAsciiDigits(nameWid)) {
            return -1;
        }
        int wid;
        try {
            wid = Integer.parseInt(nameWid);
        }
        catch (NumberFormatException e) {
            return -1;
        }
        String resolved = getWorldName(wid);
        Server server = resolved.isEmpty() ? null : Bukkit.getServer();
        if (server == null) {
            return -1;
        }
        for (World world : server.getWorlds()) {
            if (resolved.equals(world.getName())) {
                return wid;
            }
        }
        return -1;
    }

    private static String findClosestLoadedWorldName(String normalizedTarget) {
        Server server = Bukkit.getServer();
        if (server == null) {
            return "";
        }
        String result = "";
        for (World world : server.getWorlds()) {
            String worldName = world.getName();
            String lowerName = worldName.toLowerCase(java.util.Locale.ROOT);
            if (lowerName.equals(normalizedTarget)) {
                return worldName;
            }
            if (lowerName.endsWith(normalizedTarget) || lowerName.replaceAll("[^a-zA-Z0-9]", "").endsWith(normalizedTarget)) {
                result = worldName;
            }
        }
        return result;
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    public static String getWidIndex(String queryTable) {
        if (ConfigHandler.databaseType != null && ConfigHandler.databaseType.isMySQL()) {
            return "USE INDEX(wid) ";
        }
        return "";
    }
}
