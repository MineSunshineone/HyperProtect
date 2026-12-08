package net.coreprotect.command;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.ui.TeleportUi;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiDeliveryMode;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.language.Phrase;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.Teleport;
import net.coreprotect.utility.WorldUtils;

public class TeleportCommand {

    /** Hard Minecraft world coordinate ceiling (H2: prevents ±2.1B chunk generation DoS). */
    public static final int MAX_WORLD_COORDINATE = 29_999_984;

    public static final String ARBITRARY_TELEPORT_PERMISSION = "coreprotect.teleport.arbitrary";
    public static final String WORLD_TELEPORT_PERMISSION_PREFIX = "coreprotect.teleport.world.";

    private static final int MAX_COORDINATES_PER_PLAYER = 256;
    private static final long COORDINATE_TOKEN_TTL_MINUTES = 10L;

    private static final Cache<UUID, Set<CoordinateKey>> SESSION_COORDINATES = Caffeine.newBuilder()
            .expireAfterWrite(COORDINATE_TOKEN_TTL_MINUTES, TimeUnit.MINUTES)
            .maximumSize(4096)
            .build();

    public static final class CoordinateKey {
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;

        public CoordinateKey(int worldId, int x, int y, int z) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CoordinateKey)) {
                return false;
            }
            CoordinateKey other = (CoordinateKey) o;
            return worldId == other.worldId && x == other.x && y == other.y && z == other.z;
        }

        @Override
        public int hashCode() {
            return Objects.hash(worldId, x, y, z);
        }
    }

    /**
     * Records a coordinate returned in a player's lookup/inspect output so clicking the
     * teleport link is authorized without requiring {@code coreprotect.teleport.arbitrary}.
     */
    public static void recordLookupCoordinate(CommandSender sender, int worldId, int x, int y, int z) {
        if (!(sender instanceof Player)) {
            return;
        }
        recordLookupCoordinate(((Player) sender).getUniqueId(), worldId, x, y, z);
    }

    public static void recordLookupCoordinate(UUID playerUuid, int worldId, int x, int y, int z) {
        if (playerUuid == null || worldId <= 0) {
            return;
        }
        Set<CoordinateKey> allowed = SESSION_COORDINATES.get(playerUuid, ignored -> ConcurrentHashMap.newKeySet());
        if (allowed != null) {
            if (allowed.size() >= MAX_COORDINATES_PER_PLAYER) {
                allowed.clear();
            }
            allowed.add(new CoordinateKey(worldId, x, y, z));
        }
    }

    public static boolean hasRecordedCoordinate(UUID playerUuid, int worldId, int x, int y, int z) {
        if (playerUuid == null) {
            return false;
        }
        Set<CoordinateKey> allowed = SESSION_COORDINATES.getIfPresent(playerUuid);
        if (allowed == null || allowed.isEmpty()) {
            return false;
        }
        return allowed.contains(new CoordinateKey(worldId, x, y, z));
    }

    public static void clearSessionCoordinatesForTesting() {
        SESSION_COORDINATES.invalidateAll();
    }

    /**
     * Checks whether the player is authorized to teleport to the given destination.
     * Allowed if either:
     * <ul>
     *   <li>The exact block coordinate appeared in this player's recent lookup/inspect results, OR</li>
     *   <li>The player holds {@code coreprotect.teleport.arbitrary}, OR</li>
     *   <li>For cross-world teleports without a session token, the player holds
     *       {@code coreprotect.teleport.world.<worldName>} AND {@code coreprotect.teleport.arbitrary}.</li>
     * </ul>
     */
    public static boolean isAuthorizedDestination(Player executor, World targetWorld, int targetWorldId, int blockX, int blockY, int blockZ) {
        if (executor == null || targetWorld == null) {
            return false;
        }
        if (hasRecordedCoordinate(executor.getUniqueId(), targetWorldId, blockX, blockY, blockZ)) {
            return true;
        }
        boolean arbitrary = executor.hasPermission(ARBITRARY_TELEPORT_PERMISSION);
        World currentWorld = executor.getWorld();
        boolean crossWorld = currentWorld != null && !Objects.equals(currentWorld.getUID(), targetWorld.getUID());
        if (crossWorld) {
            String worldPerm = WORLD_TELEPORT_PERMISSION_PREFIX + targetWorld.getName().toLowerCase(Locale.ROOT);
            return arbitrary || executor.hasPermission(worldPerm);
        }
        return arbitrary;
    }

    /**
     * Pure coordinate bounds validator (H2): enforces finite numbers, {@code |x|,|z| <= 29,999,984},
     * world border clamping, and {@code minHeight <= y <= maxHeight}.
     */
    public static boolean validateCoordinateBounds(double x, double y, double z,
            double borderCenterX, double borderCenterZ, double borderHalfSize,
            int minHeight, int maxHeight) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return false;
        }
        if (Math.abs(x) > MAX_WORLD_COORDINATE || Math.abs(z) > MAX_WORLD_COORDINATE) {
            return false;
        }
        if (y < minHeight || y > maxHeight) {
            return false;
        }
        if (Double.isFinite(borderHalfSize) && borderHalfSize > 0.0D) {
            double effectiveHalf = Math.min(borderHalfSize, MAX_WORLD_COORDINATE);
            if (Math.abs(x - borderCenterX) > effectiveHalf || Math.abs(z - borderCenterZ) > effectiveHalf) {
                return false;
            }
        }
        return true;
    }

    public static boolean validateWorldCoordinates(World world, double x, double y, double z) {
        if (world == null) {
            return false;
        }
        int minHeight = world.getMinHeight();
        int maxHeight = world.getMaxHeight();
        double centerX = 0.0D;
        double centerZ = 0.0D;
        double halfSize = MAX_WORLD_COORDINATE;
        WorldBorder border = world.getWorldBorder();
        if (border != null) {
            Location center = border.getCenter();
            if (center != null) {
                centerX = center.getX();
                centerZ = center.getZ();
            }
            halfSize = border.getSize() / 2.0D;
        }
        return validateCoordinateBounds(x, y, z, centerX, centerZ, halfSize, minHeight, maxHeight);
    }

    protected static void runCommand(CommandSender player, boolean permission, String[] args) {
        runCommand(player, "hp", permission, args);
    }

    protected static void runCommand(CommandSender player, String label, boolean permission, String[] args) {
        if (UiContext.current() == UiFlag.DEFAULT && args != null) {
            CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
            if (flagResult.flag != UiFlag.DEFAULT) {
                try (UiContext.Scope ignored = UiContext.push(flagResult.flag)) {
                    runCommand(player, label, permission, flagResult.args);
                }
                return;
            }
            args = flagResult.args;
        }

        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        int resultc = args == null ? 0 : args.length;

        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }

        if (!(player instanceof Player)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_PLAYERS));
            return;
        }

        Player executor = (Player) player;
        if (resultc == 1 && UiDeliveryMode.resolve(executor, false) == UiDeliveryMode.DIALOG) {
            if (openForm(executor, safeLabel)) {
                return;
            }
        }

        if (CommandThrottle.isTeleportThrottled(player, CommandThrottle.TELEPORT_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return;
        }

        PreparedTeleport prepared = prepareTeleport(executor, safeLabel, args, message -> Chat.sendMessage(player, message));
        if (prepared == null) {
            return;
        }

        if (!executePreparedTeleport(prepared)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
        }
    }

    public static boolean openForm(Player player, String label) {
        return TeleportUi.open(player, label);
    }

    public static String executeUiTeleportArgs(Player player, String label, String[] args) {
        if (player == null) {
            return Phrase.build(Phrase.TELEPORT_PLAYERS);
        }
        String safeLabel = (label == null || label.trim().isEmpty()) ? "co" : label.trim();
        if (CommandThrottle.isTeleportThrottled(player, CommandThrottle.TELEPORT_MILLIS)) {
            return Phrase.build(Phrase.COMMAND_THROTTLED);
        }
        List<String> errors = new ArrayList<>();
        PreparedTeleport prepared = prepareTeleport(player, safeLabel, args, errors::add);
        if (prepared == null) {
            return errors.isEmpty()
                    ? Phrase.build(Phrase.MISSING_PARAMETERS, "/" + safeLabel + " teleport <world> <x> <y> <z>")
                    : String.join("\n", errors);
        }
        if (!executePreparedTeleport(prepared)) {
            return Phrase.build(Phrase.COMMAND_THROTTLED);
        }
        return null;
    }

    public static String executeUiTeleportLocation(Player player, Location targetLocation) {
        if (player == null) {
            return Phrase.build(Phrase.TELEPORT_PLAYERS);
        }
        if (targetLocation == null || targetLocation.getWorld() == null) {
            return Phrase.build(Phrase.WORLD_NOT_FOUND, "");
        }
        if (CommandThrottle.isTeleportThrottled(player, CommandThrottle.TELEPORT_MILLIS)) {
            return Phrase.build(Phrase.COMMAND_THROTTLED);
        }
        PreparedTeleport prepared = new PreparedTeleport(player, Bukkit.getServer(), targetLocation.clone());
        if (!executePreparedTeleport(prepared)) {
            return Phrase.build(Phrase.COMMAND_THROTTLED);
        }
        return null;
    }

    public static void teleportFromUi(Player player, String label, int wid, double x, double y, double z) {
        if (player == null) {
            return;
        }
        if (PaperAdapter.ADAPTER != null) {
            PaperAdapter.ADAPTER.closeUi(player);
        }
        String safeLabel = (label == null || label.trim().isEmpty()) ? "co" : label.trim();
        String[] args = new String[] {
                "teleport",
                "wid:" + wid,
                Double.toString(x),
                Double.toString(y),
                Double.toString(z)
        };
        runCommand(player, safeLabel, player.hasPermission("coreprotect.teleport"), args);
    }

    static PreparedTeleport prepareTeleport(Player executor, String label, String[] args, Consumer<String> errorSink) {
        if (executor == null) {
            return null;
        }
        String safeLabel = (label == null || label.trim().isEmpty()) ? "co" : label.trim();
        int resultc = args == null ? 0 : args.length;
        if (resultc < 3 || resultc > 5) {
            emitError(errorSink, usageMessage(safeLabel));
            return null;
        }

        Server server = Bukkit.getServer();
        String firstArgument = args[1] == null ? "" : args[1].trim();
        boolean coordinateFirst = resultc == 4 && isCoordinateCharactersOnly(firstArgument);
        World exactWorld = coordinateFirst && server != null ? server.getWorld(firstArgument) : null;
        boolean hasWorldArg = resultc == 5 || (resultc == 4 && (!coordinateFirst || exactWorld != null));
        int coordStart = hasWorldArg ? 2 : 1;
        boolean hasY = resultc - coordStart == 3;
        double x = parseCoordinate(args[coordStart]);
        double y = hasY ? parseCoordinate(args[coordStart + 1]) : 0.0;
        double z = parseCoordinate(args[resultc - 1]);
        if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
            emitError(errorSink, usageMessage(safeLabel));
            return null;
        }

        Location baseLocation = executor.getLocation();
        if (baseLocation == null) {
            emitError(errorSink, usageMessage(safeLabel));
            return null;
        }
        Location location = baseLocation.clone();
        World world = location.getWorld();
        if (exactWorld != null) {
            world = exactWorld;
        }
        else if (hasWorldArg) {
            int wid = WorldUtils.matchWorld(firstArgument);
            world = (wid == -1 || server == null) ? null : server.getWorld(WorldUtils.getWorldName(wid));
        }
        if (world == null) {
            emitError(errorSink, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, firstArgument)).build());
            return null;
        }

        double effectiveY = hasY ? y : location.getY();
        // H2: Strict world-border and vertical height bounds check BEFORE touching chunks.
        if (!validateWorldCoordinates(world, x, effectiveY, z)) {
            emitError(errorSink, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_UNSAFE));
            return null;
        }

        location.setWorld(world);
        location.setX(x);
        if (hasY) {
            location.setY(y);
        }
        location.setZ(z);

        int targetWorldId = WorldUtils.getWorldId(world.getName());
        if (!isAuthorizedDestination(executor, world, targetWorldId, location.getBlockX(), location.getBlockY(), location.getBlockZ())) {
            emitError(errorSink, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return null;
        }

        return new PreparedTeleport(executor, server, location);
    }

    private static boolean executePreparedTeleport(PreparedTeleport prepared) {
        Player executor = prepared.executor;
        Server server = prepared.server;
        Location location = prepared.location;
        World world = location.getWorld();
        if (world == null) {
            return false;
        }

        CommandThrottle.Claim claim = CommandThrottle.tryAcquireTeleport(executor, CommandThrottle.TELEPORT_MILLIS);
        if (claim == null) {
            return false;
        }

        // C3 (Folia): Capture player gameMode/isFlying snapshot on the player's owning entity thread
        // BEFORE dispatching to the destination Region thread.
        Teleport.PlayerTeleportState playerState = Teleport.capturePlayerState(executor);

        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        try {
            // H2: Load existing chunk asynchronously with generate=false (NEVER generate new chunks).
            world.getChunkAtAsync(chunkX, chunkZ, false).whenComplete((chunk, error) -> {
                if (error != null) {
                    ErrorReporter.report(error);
                    return;
                }
                if (chunk == null) {
                    if (Bukkit.getServer() == server && executor.isOnline() && server.getPlayer(executor.getUniqueId()) == executor) {
                        Chat.sendMessage(executor, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_UNSAFE));
                    }
                    return;
                }
                Scheduler.runTask(CoreProtect.getInstance(), () -> {
                    if (Bukkit.getServer() != server || !executor.isOnline() || server.getPlayer(executor.getUniqueId()) != executor) {
                        return;
                    }
                    Teleport.performSafeTeleport(executor, location, true, playerState);
                }, location);
            });
        }
        catch (RuntimeException | Error e) {
            claim.cancel();
            throw e;
        }
        finally {
            claim.close();
        }
        return true;
    }

    private static String usageMessage(String label) {
        String usage = Phrase.build(Phrase.USAGE_TELEPORT, "/" + label);
        return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, usage);
    }

    private static void emitError(Consumer<String> errorSink, String message) {
        if (errorSink != null && message != null) {
            errorSink.accept(message);
        }
    }

    public static double parseCoordinate(String value) {
        if (value == null) {
            return Double.NaN;
        }
        String trimmed = value.trim();
        if (!ParserUtils.isSignedDecimal(trimmed)) {
            return Double.NaN;
        }
        double coordinate = Double.parseDouble(trimmed);
        return Double.isFinite(coordinate) && Math.abs(coordinate) <= MAX_WORLD_COORDINATE ? coordinate : Double.NaN;
    }

    private static boolean isCoordinateCharactersOnly(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < '0' || c > '9') && c != '.' && c != '-') {
                return false;
            }
        }
        return true;
    }

    static final class PreparedTeleport {
        private final Player executor;
        private final Server server;
        private final Location location;

        private PreparedTeleport(Player executor, Server server, Location location) {
            this.executor = executor;
            this.server = server;
            this.location = location;
        }
    }
}
