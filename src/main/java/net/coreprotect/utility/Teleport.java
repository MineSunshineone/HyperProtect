package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;

public class Teleport {

    private Teleport() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Immutable snapshot of player state captured on the player's owning entity thread
     * so Folia destination Region threads never cross-read {@code player.getGameMode()} or {@code player.isFlying()}.
     */
    public static final class PlayerTeleportState {
        private final boolean vulnerable;
        private final boolean spectator;

        public PlayerTeleportState(boolean vulnerable, boolean spectator) {
            this.vulnerable = vulnerable;
            this.spectator = spectator;
        }

        public boolean isVulnerable() {
            return vulnerable;
        }

        public boolean isSpectator() {
            return spectator;
        }
    }

    public static ConcurrentHashMap<Location, BlockData> revertBlocks = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Location, Long> REVERT_TOKENS = new ConcurrentHashMap<>();
    private static final AtomicLong REVERT_SEQUENCE = new AtomicLong(0L);
    private static final Set<Material> UNSAFE_BLOCKS = createUnsafeBlocks();

    private static Set<Material> createUnsafeBlocks() {
        Set<Material> unsafe = new HashSet<>(Arrays.asList(
                Material.LAVA,
                Material.CAMPFIRE,
                Material.SOUL_CAMPFIRE,
                Material.MAGMA_BLOCK,
                Material.CACTUS,
                Material.SWEET_BERRY_BUSH,
                Material.WITHER_ROSE,
                Material.END_PORTAL,
                Material.END_GATEWAY,
                Material.NETHER_PORTAL));
        unsafe.addAll(BlockGroup.FIRE);
        addMaterialIfPresent(unsafe, "POWDER_SNOW");
        addMaterialIfPresent(unsafe, "POINTED_DRIPSTONE");
        addMaterialIfPresent(unsafe, "SULFUR_SPIKE");
        addMaterialIfPresent(unsafe, "ICICLE");
        return Collections.unmodifiableSet(unsafe);
    }

    private static void addMaterialIfPresent(Set<Material> target, String materialName) {
        Material material = Material.getMaterial(materialName);
        if (material != null) {
            target.add(material);
        }
    }

    private static boolean isUnsafeBlock(Material type) {
        return type != null && UNSAFE_BLOCKS.contains(type);
    }

    private static boolean isSafeLiquid(Material type) {
        return type == Material.WATER || type == Material.BUBBLE_COLUMN;
    }

    /**
     * Captures a thread-safe snapshot of player vulnerability/spectator state.
     * Must be invoked on the player's owning entity thread under Folia.
     */
    public static PlayerTeleportState capturePlayerState(Player player) {
        if (player == null) {
            return new PlayerTeleportState(true, false);
        }
        GameMode gameMode = player.getGameMode();
        boolean spectator = gameMode == GameMode.SPECTATOR;
        boolean vulnerable = gameMode != GameMode.CREATIVE && !spectator && !player.isFlying();
        return new PlayerTeleportState(vulnerable, spectator);
    }

    public static void performSafeTeleport(Player player, Location location, boolean enforceTeleport) {
        performSafeTeleport(player, location, enforceTeleport, ConfigHandler.isFolia, null);
    }

    public static void performSafeTeleport(Player player, Location location, boolean enforceTeleport, PlayerTeleportState playerState) {
        performSafeTeleport(player, location, enforceTeleport, ConfigHandler.isFolia, playerState);
    }

    static void performSafeTeleport(Player player, Location location, boolean enforceTeleport, boolean folia) {
        performSafeTeleport(player, location, enforceTeleport, folia, null);
    }

    /** Completes after destination validation and the actual Folia teleport, including failed attempts. */
    public static CompletableFuture<?> teleportCompletion(Player player, Location location, PlayerTeleportState state) {
        return performSafeTeleport(player, location, true, ConfigHandler.isFolia, state);
    }

    private record CandidateStep(int resolvedY, boolean safeBlock, boolean alert) {
    }

    static CompletableFuture<?> performSafeTeleport(Player player, Location location, boolean enforceTeleport,
            boolean folia, PlayerTeleportState preCapturedState) {
        try {
            if (player == null || location == null || location.getWorld() == null) {
                return CompletableFuture.completedFuture(null);
            }

            // C3 (Folia): Never touch player.getGameMode()/isFlying() on a foreign Region thread.
            PlayerTeleportState playerState = resolvePlayerState(player, folia, preCapturedState);
            Location targetLocation = prepareTargetLocation(location, enforceTeleport);
            World world = targetLocation.getWorld();
            int minHeight = BukkitAdapter.ADAPTER != null ? BukkitAdapter.ADAPTER.getMinHeight(world) : world.getMinHeight();
            int maxFeetY = world.getMaxHeight() - 2;
            int playerX = targetLocation.getBlockX();
            int playerY = targetLocation.getBlockY();
            int playerZ = targetLocation.getBlockZ();
            if (!enforceTeleport && playerY > maxFeetY) {
                return CompletableFuture.completedFuture(null);
            }

            int targetY = Math.min(playerY, maxFeetY);
            int checkY = targetY > minHeight ? targetY - 1 : minHeight;
            while (checkY <= maxFeetY) {
                CandidateStep step = evaluateCandidateY(world, playerX, checkY, playerZ, playerY, minHeight, maxFeetY, enforceTeleport, folia, playerState);
                if (step.safeBlock()) {
                    return applySafeCandidate(player, targetLocation, step.resolvedY(), playerY, enforceTeleport, folia, step.alert());
                }
                checkY = step.resolvedY() + 1;
            }
            if (enforceTeleport) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORT_UNSAFE));
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
        return CompletableFuture.completedFuture(null);
    }

    private static PlayerTeleportState resolvePlayerState(Player player, boolean folia, PlayerTeleportState preCapturedState) {
        if (preCapturedState != null) {
            return preCapturedState;
        }
        if (folia && PaperAdapter.ADAPTER != null && !PaperAdapter.ADAPTER.isOwnedByCurrentRegion(player)) {
            // Fail safe: treat player as vulnerable non-spectator rather than throwing cross-region access error.
            return new PlayerTeleportState(true, false);
        }
        return capturePlayerState(player);
    }

    private static Location prepareTargetLocation(Location location, boolean enforceTeleport) {
        Location targetLocation = location.clone();
        if (enforceTeleport) {
            if (Double.compare(targetLocation.getX(), Math.floor(targetLocation.getX())) == 0) {
                targetLocation.setX(targetLocation.getX() + 0.5D);
            }
            if (Double.compare(targetLocation.getZ(), Math.floor(targetLocation.getZ())) == 0) {
                targetLocation.setZ(targetLocation.getZ() + 0.5D);
            }
        }
        return targetLocation;
    }

    private static CandidateStep evaluateCandidateY(World world, int x, int checkY, int z, int playerY,
            int minHeight, int maxFeetY, boolean enforceTeleport, boolean folia, PlayerTeleportState playerState) {
        Block block1 = world.getBlockAt(x, checkY, z);
        Block block2 = world.getBlockAt(x, checkY + 1, z);
        Material type1 = block1.getType();
        Material type2 = block2.getType();

        if (isPassableSafe(block1, type1) && isPassableSafe(block2, type2)) {
            boolean needsSupport = enforceTeleport || (folia && checkY >= playerY);
            if (!isBelowHazardous(world, x, checkY, z, minHeight, needsSupport) || !playerState.isVulnerable()) {
                return new CandidateStep(checkY, true, false);
            }
            if (tryPlaceSafetyBarrier(world, block1, type1, x, checkY, z, maxFeetY, folia)) {
                return new CandidateStep(checkY + 1, true, true);
            }
        }

        if (playerState.isSpectator()) {
            return new CandidateStep(Math.min(checkY + 1, maxFeetY), true, false);
        }
        return new CandidateStep(checkY, false, false);
    }

    private static boolean isPassableSafe(Block block, Material type) {
        return BlockUtils.passableBlock(block) && !isUnsafeBlock(type);
    }

    private static boolean isBelowHazardous(World world, int x, int checkY, int z, int minHeight, boolean needsSupport) {
        if (checkY <= minHeight) {
            return true;
        }
        Block blockBelow = world.getBlockAt(x, checkY - 1, z);
        Material belowType = blockBelow.getType();
        if (isUnsafeBlock(belowType)) {
            return true;
        }
        return needsSupport && BlockUtils.passableBlock(blockBelow) && !isSafeLiquid(belowType);
    }

    private static boolean tryPlaceSafetyBarrier(World world, Block feetBlock, Material feetType, int x, int checkY, int z, int maxFeetY, boolean folia) {
        // Folia stops region ticks before plugins can restore temporary blocks.
        if (folia || checkY >= maxFeetY) {
            return false;
        }
        Block blockAboveHead = world.getBlockAt(x, checkY + 2, z);
        if (!isPassableSafe(blockAboveHead, blockAboveHead.getType())) {
            return false;
        }
        Location revertLocation = feetBlock.getLocation();
        BlockData originalBlockData = feetBlock.getBlockData().clone();
        long token = REVERT_SEQUENCE.incrementAndGet();
        REVERT_TOKENS.put(revertLocation, token);
        if (feetType != Material.BARRIER) {
            revertBlocks.put(revertLocation, originalBlockData);
            feetBlock.setType(Material.BARRIER);
        }
        Scheduler.scheduleSyncDelayedTask(CoreProtect.getInstance(), () -> revertBlockIfUnchanged(revertLocation, token), revertLocation, 1200);
        return true;
    }

    private static CompletableFuture<?> applySafeCandidate(Player player, Location targetLocation, int resolvedY,
            int playerY, boolean enforceTeleport, boolean folia, boolean alert) {
        if (resolvedY <= playerY && !enforceTeleport && !alert) {
            return CompletableFuture.completedFuture(null);
        }
        if (resolvedY != playerY || enforceTeleport) {
            double oldY = targetLocation.getY();
            targetLocation.setY(resolvedY);
            if (folia) {
                return teleportFoliaAsync(player, targetLocation, oldY, enforceTeleport);
            }
            if (player.teleport(targetLocation)) {
                sendTeleportSuccess(player, targetLocation, oldY, enforceTeleport);
            }
        }
        if (alert) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + Color.ITALIC + "- " + Phrase.build(Phrase.DIRT_BLOCK));
        }
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<?> teleportFoliaAsync(Player player, Location targetLocation, double oldY, boolean enforceTeleport) {
        return PaperAdapter.ADAPTER.teleportAsync(player, targetLocation).whenComplete((teleported, failure) -> {
            if (failure != null) {
                ErrorReporter.report(failure);
            }
            else if (Boolean.TRUE.equals(teleported)) {
                sendTeleportSuccess(player, targetLocation, oldY, enforceTeleport);
            }
        });
    }

    private static void sendTeleportSuccess(Player player, Location destination, double oldY, boolean enforceTeleport) {
        if (enforceTeleport) {
            String coordinates = "x" + destination.getBlockX() + "/y" + destination.getBlockY() + "/z" + destination.getBlockZ() + "/" + destination.getWorld().getName();
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORTED, coordinates));
        }
        else if (destination.getY() >= oldY + 1.0D) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.TELEPORTED_SAFETY));
        }
    }

    private static void revertBlockIfUnchanged(Location revertLocation, long expectedToken) {
        if (revertLocation == null || revertLocation.getWorld() == null) {
            return;
        }
        Long currentToken = REVERT_TOKENS.get(revertLocation);
        if (currentToken == null || currentToken.longValue() != expectedToken) {
            return;
        }
        if (!REVERT_TOKENS.remove(revertLocation, currentToken)) {
            return;
        }
        BlockData revertData = revertBlocks.remove(revertLocation);
        if (revertData == null) {
            return;
        }
        Block block = revertLocation.getBlock();
        if (block.getType() == Material.BARRIER) {
            block.setBlockData(revertData);
        }
    }

    /**
     * Reverts any temporary safety barrier blocks.
     * C3 (Folia): Never mutates blocks directly off-Region (and under Folia temporary blocks are
     * never placed); clears maps safely and dispatches per-Region only if plugin is still enabled.
     */
    public static void revertAllBlocks() {
        if (ConfigHandler.isFolia) {
            CoreProtect plugin = CoreProtect.getInstance();
            boolean canSchedule = plugin != null && plugin.isEnabled();
            for (Location revertLocation : new ArrayList<>(revertBlocks.keySet())) {
                BlockData revertData = revertBlocks.remove(revertLocation);
                REVERT_TOKENS.remove(revertLocation);
                if (canSchedule && revertData != null && revertLocation.getWorld() != null) {
                    try {
                        Scheduler.runTask(plugin, () -> {
                            Block block = revertLocation.getBlock();
                            if (block.getType() == Material.BARRIER) {
                                block.setBlockData(revertData);
                            }
                        }, revertLocation);
                    }
                    catch (RuntimeException ignored) {
                        // Server shutting down; cannot schedule region tasks.
                    }
                }
            }
            return;
        }

        for (Location revertLocation : new ArrayList<>(revertBlocks.keySet())) {
            BlockData revertData = revertBlocks.remove(revertLocation);
            REVERT_TOKENS.remove(revertLocation);
            if (revertData == null || revertLocation.getWorld() == null) {
                continue;
            }
            Block block = revertLocation.getBlock();
            if (block.getType() == Material.BARRIER) {
                block.setBlockData(revertData);
            }
        }
    }
}
