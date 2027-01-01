package net.coreprotect.command.parser;

import java.util.Set;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;

/**
 * Parser for location-related command arguments
 */
public class LocationParser {

    private static final String[] COORDINATE_PREFIXES = {
            "coordinates:",
            "coordinate:",
            "cordinates:",
            "cordinate:",
            "position:",
            "location:",
            "coords:",
            "coord:",
            "cords:",
            "cord:",
            "c:"
    };

    private static final String[] RADIUS_PREFIXES = {
            "radius:",
            "r:"
    };

    private static final Set<String> DEFERRED_RADIUS_SPECS = Set.of(
            "#worldedit",
            "#we",
            "global",
            "off",
            "-1",
            "none",
            "false"
    );

    public static String stripCoordinatePrefix(String argument) {
        return ParserUtils.stripPrefix(argument, COORDINATE_PREFIXES);
    }

    public static boolean isValidBlockCoordinates(String spec) {
        return parseCoordinateValues(spec) != null;
    }

    public static String findInvalidCoordinateArgument(String[] arguments) {
        for (int index = 1; index < arguments.length; index++) {
            String raw = arguments[index];
            String value = stripCoordinatePrefix(ParserUtils.normalize(raw));
            if (value == null) {
                continue;
            }
            if (value.isEmpty() && index + 1 < arguments.length) {
                value = ParserUtils.normalize(arguments[++index]);
            }
            if (!isValidBlockCoordinates(value)) {
                return raw;
            }
        }
        return null;
    }

    private static boolean isBlockCoordinate(double coordinate) {
        return coordinate >= Integer.MIN_VALUE && coordinate < Integer.MAX_VALUE + 1.0;
    }

    /**
     * Parse location from command sender and command arguments
     * 
     * @param user
     *            The command sender
     * @param argumentArray
     *            The command arguments
     * @return The parsed location
     */
    public static Location parseLocation(CommandSender user, String[] argumentArray) {
        return parseLocation(user, argumentArray, WorldParser.parseWorld(argumentArray, true, true));
    }

    public static Location parseLocation(CommandSender user, String[] argumentArray, int worldId) {
        Location location = null;
        if (user instanceof Player) {
            location = ((Player) user).getLocation();
        }
        else if (user instanceof BlockCommandSender) {
            location = ((BlockCommandSender) user).getBlock().getLocation();
        }

        return parseCoordinates(location, argumentArray, worldId);
    }

    /**
     * Parse coordinates from command arguments and apply them to a location
     * 
     * @param location
     *            The base location
     * @param inputArguments
     *            The command arguments
     * @param worldId
     *            The world ID
     * @return The modified location
     */
    public static Location parseCoordinates(Location location, String[] inputArguments, int worldId) {
        World targetWorld = resolveTargetWorld(worldId);
        boolean expectingCoordinates = false;
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            String stripped = stripCoordinatePrefix(argument);
            if ("".equals(stripped)) {
                expectingCoordinates = true;
                continue;
            }
            if (expectingCoordinates || stripped != null) {
                expectingCoordinates = false;
                double[] parsed = parseCoordinateValues(stripped != null ? stripped : argument);
                if (parsed != null) {
                    location = applyParsedCoordinates(location, targetWorld, parsed);
                }
            }
        }
        return applyTargetWorldFallback(location, targetWorld);
    }

    private static World resolveTargetWorld(int worldId) {
        String worldName = worldId > 0 ? WorldUtils.getWorldName(worldId) : null;
        if (worldName == null || worldName.isEmpty() || Bukkit.getServer() == null) {
            return null;
        }
        return Bukkit.getWorld(worldName);
    }

    private static Location applyParsedCoordinates(Location location, World targetWorld, double[] parsed) {
        double x = parsed[0];
        double y = resolveParsedY(location, parsed);
        double z = parsed[parsed.length - 1];
        if (targetWorld != null) {
            return new Location(targetWorld, x, clampY(targetWorld, y), z);
        }
        if (location != null) {
            World world = location.getWorld();
            return new Location(world, x, clampY(world, y), z, location.getYaw(), location.getPitch());
        }
        return null;
    }

    private static double resolveParsedY(Location location, double[] parsed) {
        if (parsed.length == 3) {
            return parsed[1];
        }
        return location != null ? location.getY() : 0.0;
    }

    private static Location applyTargetWorldFallback(Location location, World targetWorld) {
        if (targetWorld != null && location != null && !targetWorld.equals(location.getWorld())) {
            return new Location(targetWorld, location.getX(), clampY(targetWorld, location.getY()), location.getZ(), location.getYaw(), location.getPitch());
        }
        return location;
    }

    private static double[] parseCoordinateValues(String spec) {
        String[] parts = spec.split(",", -1);
        if (parts.length != 2 && parts.length != 3) {
            return null;
        }

        double[] coordinates = new double[parts.length];
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index].trim();
            if (!ParserUtils.isSignedDecimal(part)) {
                return null;
            }
            double coordinate = Double.parseDouble(part);
            if (!Double.isFinite(coordinate)) {
                return null;
            }
            coordinates[index] = coordinate;
        }
        return isBlockCoordinate(coordinates[0]) && isBlockCoordinate(coordinates[coordinates.length - 1]) ? coordinates : null;
    }

    private static double clampY(World world, double y) {
        if (world == null) {
            return y;
        }
        int worldMaxHeight = world.getMaxHeight() - 1;
        int worldMinHeight = BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getMinHeight(world) : 0;
        if (y < worldMinHeight) {
            return worldMinHeight;
        }
        if (y > worldMaxHeight) {
            return worldMaxHeight;
        }
        return y;
    }

    /**
     * Parse radius from command arguments
     * 
     * @param inputArguments
     *            The command arguments
     * @param user
     *            The command sender
     * @param location
     *            The base location
     * @return The parsed radius
     */
    public static Integer[] parseRadius(String[] inputArguments, CommandSender user, Location location) {
        Integer[] radius = null;
        boolean expectingRadius = false;
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            if (ParserUtils.equalsAny(argument, RADIUS_PREFIXES)) {
                if (expectingRadius) {
                    return new Integer[] { -1 };
                }
                expectingRadius = true;
                continue;
            }

            String stripped = ParserUtils.stripPrefix(argument, RADIUS_PREFIXES);
            if (!expectingRadius && stripped == null) {
                continue;
            }
            expectingRadius = false;
            String radiusSpec = stripped != null ? stripped : argument;
            if (isDeferredRadiusSpec(radiusSpec)) {
                continue;
            }
            int[] axes = parseRadiusDimensions(radiusSpec);
            // A numeric radius without a center must never degrade into an unbounded query or rollback.
            if (axes == null || location == null) {
                return new Integer[] { -1 };
            }
            radius = buildRadiusBounds(location, axes);
        }
        return expectingRadius ? new Integer[] { -1 } : radius;
    }

    private static boolean isDeferredRadiusSpec(String radiusSpec) {
        return DEFERRED_RADIUS_SPECS.contains(radiusSpec) || (radiusSpec.startsWith("#") && radiusSpec.length() > 1);
    }

    private static int[] parseRadiusDimensions(String radiusSpec) {
        String[] dimensions = radiusSpec.contains("x") ? radiusSpec.split("x", -1) : new String[] { radiusSpec };
        if (dimensions.length < 1 || dimensions.length > 3) {
            return null;
        }
        int[] axes = new int[] { 0, -1, 0 };
        for (int index = 0; index < dimensions.length; index++) {
            int parsedInt = parseUnsignedRadiusAxis(dimensions[index]);
            if (parsedInt < 0) {
                return null;
            }
            applyRadiusAxis(axes, index, parsedInt);
        }
        return axes;
    }

    private static int parseUnsignedRadiusAxis(String value) {
        if (!ParserUtils.isUnsignedDecimal(value)) {
            return -1;
        }
        double parsed = Double.parseDouble(value);
        if (!Double.isFinite(parsed)) {
            return -1;
        }
        return parsed >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
    }

    private static void applyRadiusAxis(int[] axes, int index, int value) {
        if (index == 0) {
            axes[0] = value;
            axes[2] = value;
        }
        else if (index == 1) {
            axes[1] = value;
        }
        else {
            axes[2] = value;
        }
    }

    private static Integer[] buildRadiusBounds(Location location, int[] axes) {
        int rX = axes[0];
        int rY = axes[1];
        int rZ = axes[2];
        Integer xmin = Util.clampCoordinate((long) location.getBlockX() - rX);
        Integer xmax = Util.clampCoordinate((long) location.getBlockX() + rX);
        Integer ymin = rY > -1 ? Util.clampCoordinate((long) location.getBlockY() - rY) : null;
        Integer ymax = rY > -1 ? Util.clampCoordinate((long) location.getBlockY() + rY) : null;
        Integer zmin = Util.clampCoordinate((long) location.getBlockZ() - rZ);
        Integer zmax = Util.clampCoordinate((long) location.getBlockZ() + rZ);
        int max = Math.max(rX, Math.max(rY, rZ));
        return new Integer[] { max, xmin, xmax, ymin, ymax, zmin, zmax, 0 };
    }
}
