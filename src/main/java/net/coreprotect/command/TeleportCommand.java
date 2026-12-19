package net.coreprotect.command;

import java.util.Collections;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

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
import net.coreprotect.language.Phrase;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.OperationTiming;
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
        Set<CoordinateKey> allowed = SESSION_COORDINATES.get(playerUuid, ignored -> Collections.synchronizedSet(
                Collections.newSetFromMap(new java.util.LinkedHashMap<CoordinateKey, Boolean>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(java.util.Map.Entry<CoordinateKey, Boolean> eldest) {
                        return size() > MAX_COORDINATES_PER_PLAYER;
                    }
                })));
        if (allowed != null) {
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
            return arbitrary && executor.hasPermission(worldPerm);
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

        if (CommandThrottle.isTeleportThrottled(player, CommandThrottle.TELEPORT_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return;
        }

        if (resultc < 3 || resultc > 5) {
            sendUsage(player, safeLabel);
            return;
        }

        Server server = Bukkit.getServer();
        String firstArgument = args[1] == null ? "" : args[1].trim();
        boolean coordinateFirst = resultc == 4 && isCoordinateCharactersOnly(firstArgument);
        World exactWorld = coordinateFirst ? server.getWorld(firstArgument) : null;
        boolean hasWorldArg = resultc == 5 || (resultc == 4 && (!coordinateFirst || exactWorld != null));
        int coordStart = hasWorldArg ? 2 : 1;
        boolean hasY = resultc - coordStart == 3;
        double x = parseCoordinate(args[coordStart]);
        double y = hasY ? parseCoordinate(args[coordStart + 1]) : 0.0;
        double z = parseCoordinate(args[resultc - 1]);
        if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
            sendUsage(player, safeLabel);
            return;
        }

        Player executor = (Player) player;
        Location location = executor.getLocation().clone();
        World world = location.getWorld();
        if (exactWorld != null) {
            world = exactWorld;
        }
        else if (hasWorldArg) {
            int wid = WorldUtils.matchWorld(firstArgument);
            world = wid == -1 ? null : server.getWorld(WorldUtils.getWorldName(wid));
        }
        if (world == null) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, firstArgument)).build());
            return;
        }

        double effectiveY = hasY ? y : location.getY();
        // H2: Strict world-border and vertical height bounds check BEFORE touching chunks.
        if (!validateWorldCoordinates(world, x, effectiveY, z)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_UNSAFE));
            return;
        }

        location.setWorld(world);
        location.setX(x);
        if (hasY) {
            location.setY(y);
        }
        location.setZ(z);

        int targetWorldId = WorldUtils.getWorldId(world.getName());
        if (!isAuthorizedDestination(executor, world, targetWorldId, location.getBlockX(), location.getBlockY(), location.getBlockZ())) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }

        CommandThrottle.Claim claim = CommandThrottle.tryAcquireTeleport(player, CommandThrottle.TELEPORT_MILLIS);
        if (claim == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return;
        }

        // C3 (Folia): Capture player gameMode/isFlying snapshot on the player's owning entity thread
        // BEFORE dispatching to the destination Region thread.
        Teleport.PlayerTeleportState playerState = Teleport.capturePlayerState(executor);

        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        OperationTiming.AsyncTimer timing = OperationTiming.handoff(player, "/hp teleport");
        java.util.concurrent.atomic.AtomicBoolean claimClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable releaseClaim = () -> {
            if (claimClosed.compareAndSet(false, true)) {
                claim.close();
            }
        };
        try {
            // H2: Load existing chunk asynchronously with generate=false (NEVER generate new chunks).
            world.getChunkAtAsync(chunkX, chunkZ, false).thenAccept(chunk -> {
                if (chunk == null) {
                    try {
                        if (Bukkit.getServer() == server && executor.isOnline() && server.getPlayer(executor.getUniqueId()) == executor) {
                            Chat.sendMessage(executor, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_UNSAFE));
                        }
                    }
                    finally {
                        releaseClaim.run();
                        timing.finish();
                    }
                    return;
                }
                Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> {
                    if (Bukkit.getServer() != server || !executor.isOnline() || server.getPlayer(executor.getUniqueId()) != executor) {
                        releaseClaim.run();
                        timing.cancel();
                        return;
                    }
                    Teleport.teleportCompletion(executor, location, playerState).whenComplete((result, failure) -> {
                        releaseClaim.run();
                        timing.finish();
                    });
                }, () -> {
                    releaseClaim.run();
                    timing.cancel();
                }, location, 0);
            }).exceptionally(error -> {
                releaseClaim.run();
                timing.finish();
                ErrorReporter.report(error);
                return null;
            });
        }
        catch (RuntimeException | Error e) {
            claim.cancel();
            releaseClaim.run();
            timing.finish();
            throw e;
        }
    }

    private static void sendUsage(CommandSender player, String label) {
        String usage = Phrase.build(Phrase.USAGE_TELEPORT, "/" + label);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, usage));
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
}
