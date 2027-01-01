package net.coreprotect.listener.block;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.util.BoundingBox;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.WorldUtils;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;

public final class BlockFadeListener extends Queue implements Listener {

    private static final long SCAFFOLDING_ATTRIBUTION_TTL_MS = 2500L;
    private static final long BRITTLE_ICE_PENDING_TTL_MS = 1000L;
    private static final long BRITTLE_ICE_LAST_ACTOR_TTL_MS = 5000L;
    private static final long BRITTLE_ICE_PROPAGATION_TTL_MS = 250L;
    private static final long BRITTLE_ICE_LOGGED_BREAK_TTL_MS = 100L;
    private static final int[] ORTHOGONAL_OFFSETS = { 1, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, -1, 0, 1, 0, 0, -1, 0 };

    private static final ConcurrentHashMap<String, BrittleIceActor> BRITTLE_ICE_PENDING_ACTORS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, BrittleIceActor> BRITTLE_ICE_LAST_ACTORS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, BrittleIceActor> BRITTLE_ICE_PROPAGATIONS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> BRITTLE_ICE_LOGGED_BREAKS = new ConcurrentHashMap<>();

    static String scaffoldingCacheKey(World world, int x, int y, int z) {
        return (world != null ? CacheHandler.locationKey(world, x, y, z) : (x + ":" + y + ":" + z)) + ".SCAFFOLDING";
    }

    static void trackScaffoldingBreak(String user, World world, int x, int y, int z) {
        if (user == null || user.isEmpty() || world == null) {
            return;
        }
        CacheHandler.interactCache.put(scaffoldingCacheKey(world, x, y, z), new Object[] { System.currentTimeMillis(), Material.SCAFFOLDING, user });
    }

    private static String consumeScaffoldingBreaker(World world, int x, int y, int z) {
        Object[] data = CacheHandler.interactCache.remove(scaffoldingCacheKey(world, x, y, z));
        if (data != null && data.length >= 3 && data[0] instanceof Long && data[2] instanceof String) {
            if (System.currentTimeMillis() - (Long) data[0] <= SCAFFOLDING_ATTRIBUTION_TTL_MS) {
                return (String) data[2];
            }
        }
        return "#physics";
    }

    public static boolean isBrittleIce(Material type) {
        return type != null && "BRITTLE_ICE".equals(type.name());
    }

    public static void recordBrittleIceActor(Block block, String user, boolean isPlayer) {
        if (block == null || block.getWorld() == null || user == null || user.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        String key = brittleIceKey(block);
        BRITTLE_ICE_PROPAGATIONS.remove(key);
        BRITTLE_ICE_PENDING_ACTORS.put(key, new BrittleIceActor(user, isPlayer, now));
    }

    public static void markBrittleIceBreakLogged(Block block) {
        if (block == null || block.getWorld() == null) {
            return;
        }
        BRITTLE_ICE_LOGGED_BREAKS.put(brittleIceKey(block), System.currentTimeMillis());
    }

    public static void clearExpiredBrittleIceCache(long now) {
        BRITTLE_ICE_PENDING_ACTORS.values().removeIf(actor -> now - actor.timestamp > BRITTLE_ICE_PENDING_TTL_MS);
        BRITTLE_ICE_LAST_ACTORS.values().removeIf(actor -> now - actor.timestamp > BRITTLE_ICE_LAST_ACTOR_TTL_MS);
        BRITTLE_ICE_PROPAGATIONS.values().removeIf(actor -> now - actor.timestamp > BRITTLE_ICE_PROPAGATION_TTL_MS);
        BRITTLE_ICE_LOGGED_BREAKS.values().removeIf(timestamp -> now - timestamp > BRITTLE_ICE_LOGGED_BREAK_TTL_MS);
    }

    public static void clearBrittleIceCache() {
        BRITTLE_ICE_PENDING_ACTORS.clear();
        BRITTLE_ICE_LAST_ACTORS.clear();
        BRITTLE_ICE_PROPAGATIONS.clear();
        BRITTLE_ICE_LOGGED_BREAKS.clear();
    }

    private static String brittleIceKey(Block block) {
        return brittleIceKey(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    private static String brittleIceKey(World world, int x, int y, int z) {
        return world != null ? CacheHandler.locationKey(world, x, y, z) : (x + ":" + y + ":" + z);
    }

    private static BrittleIceActor consumeActor(ConcurrentHashMap<String, BrittleIceActor> cache, Block block, long now, long ttlMs) {
        BrittleIceActor actor = cache.remove(brittleIceKey(block));
        if (actor == null) {
            return null;
        }
        long age = now - actor.timestamp;
        return age >= 0L && age <= ttlMs ? actor : null;
    }

    private static boolean consumeLoggedBrittleIceBreak(Block block, long now) {
        Long timestamp = BRITTLE_ICE_LOGGED_BREAKS.remove(brittleIceKey(block));
        if (timestamp == null) {
            return false;
        }
        long age = now - timestamp;
        return age >= 0L && age <= BRITTLE_ICE_LOGGED_BREAK_TTL_MS;
    }

    private static void recordBrittleIcePropagation(Block block, Material brittleIceType, BrittleIceActor actor, long now) {
        World world = block.getWorld();
        if (world == null) {
            return;
        }
        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();
        for (int i = 0; i < ORTHOGONAL_OFFSETS.length; i += 3) {
            int nx = x + ORTHOGONAL_OFFSETS[i], ny = y + ORTHOGONAL_OFFSETS[i + 1], nz = z + ORTHOGONAL_OFFSETS[i + 2];
            if (ny < world.getMinHeight() || ny >= world.getMaxHeight() || !WorldUtils.ownsBlock(world, nx, nz)) {
                continue;
            }
            Block neighbour = world.getBlockAt(nx, ny, nz);
            if (neighbour != null && neighbour.getType() == brittleIceType) {
                BRITTLE_ICE_PROPAGATIONS.put(brittleIceKey(neighbour), new BrittleIceActor(actor.user, actor.isPlayer, now));
            }
        }
    }

    private static BrittleIceActor findStandingBrittleIceActor(Block block, long now, BrittleIceActor preferred) {
        World world = block.getWorld();
        if (world == null) {
            return null;
        }

        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();
        BoundingBox supportBox = new BoundingBox(x, y + 1.0D, z, x + 1.0D, y + 1.2D, z + 1.0D);
        Collection<Entity> nearby = world.getNearbyEntities(supportBox);
        if (nearby == null || nearby.isEmpty()) {
            return null;
        }

        List<Entity> eligible = resolveEligibleStandingEntities(world, nearby, x, y, z);
        if (eligible.isEmpty()) {
            return null;
        }

        return selectBestStandingActor(eligible, x + 0.5D, z + 0.5D, now, preferred);
    }

    private static List<Entity> resolveEligibleStandingEntities(World world, Collection<Entity> nearby, int x, int y, int z) {
        Tag<EntityType> immuneTag = getDoesNotBreakBrittleIceTag();
        List<Entity> candidates = new ArrayList<>();
        List<Entity> overBlock = new ArrayList<>();

        for (Entity entity : nearby) {
            if (!isStandingBrittleIceCandidate(entity, y, immuneTag)) {
                continue;
            }
            candidates.add(entity);
            Location location = entity.getLocation();
            if (location != null && location.getBlockX() == x && location.getBlockZ() == z) {
                overBlock.add(entity);
            }
        }

        if (!overBlock.isEmpty()) {
            return overBlock;
        }
        if (candidates.size() == 1) {
            return candidates;
        }
        return filterEntitiesOverAirAtLevel(world, candidates, y);
    }

    private static boolean isGroundedLivingCandidate(Entity entity) {
        if (!(entity instanceof LivingEntity) || (ConfigHandler.isFolia && !Bukkit.isOwnedByCurrentRegion(entity)) || !entity.isOnGround()) {
            return false;
        }
        return !(entity instanceof Player player) || player.getGameMode() != GameMode.SPECTATOR;
    }

    private static boolean isStandingBrittleIceCandidate(Entity entity, int y, Tag<EntityType> immuneTag) {
        if (!isGroundedLivingCandidate(entity)) {
            return false;
        }
        EntityType entityType = entity.getType();
        if (immuneTag != null && entityType != null && immuneTag.isTagged(entityType)) {
            return false;
        }
        BoundingBox entityBox = entity.getBoundingBox();
        if (entityBox != null && (entityBox.getMinY() < y + 0.99D || entityBox.getMinY() > y + 1.21D)) {
            return false;
        }
        return true;
    }

    private static List<Entity> filterEntitiesOverAirAtLevel(World world, List<Entity> candidates, int y) {
        List<Entity> eligible = new ArrayList<>();
        for (Entity entity : candidates) {
            Location location = entity.getLocation();
            if (location != null
                    && WorldUtils.ownsBlock(world, location.getBlockX(), location.getBlockZ())
                    && BlockUtils.isAir(world.getBlockAt(location.getBlockX(), y, location.getBlockZ()).getType())) {
                eligible.add(entity);
            }
        }
        return eligible;
    }

    private static BrittleIceActor selectBestStandingActor(List<Entity> eligible, double centerX, double centerZ,
            long now, BrittleIceActor preferred) {
        BrittleIceActor bestActor = null;
        int bestPriority = -1;
        double bestDistanceSq = Double.MAX_VALUE;

        for (Entity entity : eligible) {
            String user = EntityUtils.getBreakUser(entity, "#entity");
            if (user == null || user.isEmpty()) {
                continue;
            }

            boolean isPlayer = entity instanceof Player;
            int priority = computeActorPriority(user, isPlayer, preferred);
            double distanceSq = horizontalDistanceSquared(entity.getLocation(), centerX, centerZ);

            if (priority > bestPriority || (priority == bestPriority && distanceSq < bestDistanceSq)) {
                bestPriority = priority;
                bestDistanceSq = distanceSq;
                bestActor = new BrittleIceActor(user, isPlayer, now);
            }
        }

        return bestActor;
    }

    private static int computeActorPriority(String user, boolean isPlayer, BrittleIceActor preferred) {
        int priority = isPlayer ? 2 : 0;
        if (preferred != null && user.equals(preferred.user)) {
            priority += 1;
        }
        return priority;
    }

    private static double horizontalDistanceSquared(Location location, double centerX, double centerZ) {
        if (location == null) {
            return Double.MAX_VALUE;
        }
        double dx = location.getX() - centerX;
        double dz = location.getZ() - centerZ;
        return (dx * dx) + (dz * dz);
    }

    private static Tag<EntityType> getDoesNotBreakBrittleIceTag() {
        if (Bukkit.getServer() == null) {
            return null;
        }
        try {
            return Bukkit.getTag(Tag.REGISTRY_ENTITY_TYPES, NamespacedKey.minecraft("does_not_break_brittle_ice"), EntityType.class);
        }
        catch (IllegalStateException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void handleBrittleIceFade(BlockFadeEvent event, Block block, Material type, World world) {
        BlockState newState = event.getNewState();
        Material newType = newState != null ? newState.getType() : Material.AIR;
        boolean cracking = newType == type;
        long now = System.currentTimeMillis();

        if (!cracking && consumeLoggedBrittleIceBreak(block, now)) {
            return;
        }

        BrittleIceActor actor = cracking
                ? resolveCrackingBrittleIceActor(block, now)
                : resolveBreakingBrittleIceActor(block, type, now);

        Config config = Config.getConfig(world);
        if (!isBrittleIceLoggingAllowed(config, actor)) {
            return;
        }

        if (cracking) {
            if (config.BLOCK_PLACE) {
                BlockState before = block.getState();
                BlockData newData = newState.getBlockData();
                Queue.queueBlockPlace(actor.user, before, type, before, newType, -1, 0, newData != null ? newData.getAsString() : null);
            }
        }
        else if (config.BLOCK_BREAK) {
            BlockBreakListener.processBlockBreak(null, actor.user, block, true, BlockUtil.NONE);
        }
    }

    private static BrittleIceActor resolveCrackingBrittleIceActor(Block block, long now) {
        String key = brittleIceKey(block);
        BrittleIceActor pending = consumeActor(BRITTLE_ICE_PENDING_ACTORS, block, now, BRITTLE_ICE_PENDING_TTL_MS);
        if (pending != null) {
            BRITTLE_ICE_PROPAGATIONS.remove(key);
            BRITTLE_ICE_LAST_ACTORS.put(key, new BrittleIceActor(pending.user, pending.isPlayer, now));
            return pending;
        }
        BrittleIceActor propagated = consumeActor(BRITTLE_ICE_PROPAGATIONS, block, now, BRITTLE_ICE_PROPAGATION_TTL_MS);
        if (propagated != null) {
            return propagated;
        }
        BrittleIceActor standing = findStandingBrittleIceActor(block, now, null);
        if (standing != null) {
            BRITTLE_ICE_LAST_ACTORS.put(key, new BrittleIceActor(standing.user, standing.isPlayer, now));
            return standing;
        }
        return new BrittleIceActor("#brittle_ice", false, now);
    }

    private static BrittleIceActor resolveBreakingBrittleIceActor(Block block, Material type, long now) {
        BrittleIceActor pending = consumeActor(BRITTLE_ICE_PENDING_ACTORS, block, now, BRITTLE_ICE_PENDING_TTL_MS);
        BrittleIceActor last = consumeActor(BRITTLE_ICE_LAST_ACTORS, block, now, BRITTLE_ICE_LAST_ACTOR_TTL_MS);
        BrittleIceActor propagated = consumeActor(BRITTLE_ICE_PROPAGATIONS, block, now, BRITTLE_ICE_PROPAGATION_TTL_MS);
        if (pending != null) {
            recordBrittleIcePropagation(block, type, pending, now);
            return pending;
        }
        if (propagated != null) {
            return propagated;
        }
        BrittleIceActor standing = findStandingBrittleIceActor(block, now, last);
        BrittleIceActor actor = standing != null ? standing : new BrittleIceActor("#brittle_ice", false, now);
        recordBrittleIcePropagation(block, type, actor, now);
        return actor;
    }

    private static boolean isBrittleIceLoggingAllowed(Config config, BrittleIceActor actor) {
        FarmControlConfig farmConfig = FarmControlConfig.active();
        if (config == null) {
            return false;
        }
        boolean actorAllowed = actor.isPlayer ? farmConfig.isPlayerBlockModify() : config.ENTITY_CHANGE;
        return actorAllowed && farmConfig.isEntityChangeAllowed(actor.user);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockFade(BlockFadeEvent event) {
        Block block = event.getBlock();
        Material type = block.getType();
        if (event.isCancelled()) {
            clearCancelledBrittleIceState(block, type);
            return;
        }

        World world = block.getWorld();
        if (BlockGroup.FIRE.contains(type)) {
            handleFireFade(event, block, type, world);
        }
        else if (type.equals(Material.TURTLE_EGG)) {
            if (Config.getConfig(world).ENTITY_CHANGE) {
                Queue.queueBlockBreak("#turtle", block.getState(), type, block.getBlockData().getAsString(), 0);
            }
        }
        else if (type == Material.SCAFFOLDING) {
            handleScaffoldingFade(event, block, world);
        }
        else if (isBrittleIce(type)) {
            handleBrittleIceFade(event, block, type, world);
        }
    }

    private static void clearCancelledBrittleIceState(Block block, Material type) {
        if (isBrittleIce(type)) {
            String key = brittleIceKey(block);
            BRITTLE_ICE_PENDING_ACTORS.remove(key);
            BRITTLE_ICE_PROPAGATIONS.remove(key);
        }
    }

    private static void handleFireFade(BlockFadeEvent event, Block block, Material type, World world) {
        if (!Config.getConfig(world).FIRE_EXTINGUISH) {
            return;
        }
        Material newType = event.getNewState().getType();
        if (newType == Material.AIR || newType == Material.CAVE_AIR || newType == Material.VOID_AIR) {
            Queue.queueBlockBreak("#fire", block.getState(), type, block.getBlockData().getAsString(), 0);
        }
    }

    private static void handleScaffoldingFade(BlockFadeEvent event, Block block, World world) {
        if (event.getNewState().getType() == Material.SCAFFOLDING || BlockUtil.isFloatingScaffolding(block.getBlockData())) {
            return;
        }
        if (!Config.getConfig(world).NATURAL_BREAK) {
            CacheHandler.interactCache.remove(scaffoldingCacheKey(world, block.getX(), block.getY(), block.getZ()));
            return;
        }
        String user = consumeScaffoldingBreaker(world, block.getX(), block.getY(), block.getZ());
        BlockBreakListener.processBlockBreak(null, user, block, true, BlockUtil.NONE);
    }

    private static final class BrittleIceActor {
        private final String user;
        private final boolean isPlayer;
        private final long timestamp;

        private BrittleIceActor(String user, boolean isPlayer, long timestamp) {
            this.user = user;
            this.isPlayer = isPlayer;
            this.timestamp = timestamp;
        }
    }

}
