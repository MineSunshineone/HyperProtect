package top.minesunshineone.hyperprotect.farm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import net.coreprotect.model.BlockGroup;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Action;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Mode;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Scope;

/**
 * Zero-false-positive spatiotemporal farm & machine rate-control engine.
 *
 * <p>Backed by 64 Folia-Region-affine fixed-capacity flat primitive {@code long[]}
 * 4-way set-associative shards (0 GC allocations on the hot path, hard memory cap,
 * approximate LRU eviction, no background sweeper threads).
 */
public final class FarmControlEngine {

    public static final int SHARD_COUNT = 64;
    private static final int WAYS = 4;
    private static final int BASE_POINT_SLOTS_PER_SHARD = 4096;   // 64 * 4096 = 262,144 slots (4 MB at 1x)
    private static final int BASE_REGION_SLOTS_PER_SHARD = 1024;  // 64 * 1024 =  65,536 slots (1 MB at 1x)
    private static final int BASE_INTERACT_SLOTS_PER_SHARD = 1024;// 64 * 1024 =  65,536 slots (1 MB at 1x)
    private static final int MAX_WITHER_TRACKERS = 4096;
    private static final int MAX_HOTSPOTS = 2048;

    // Epoch base so 30-bit relative seconds covers 34+ years (2023..2057) without wrapping
    private static final long EPOCH_BASE_SECONDS = 1_700_000_000L;

    public enum Decision {
        ALLOW,
        SUPPRESS_DROP,
        SUPPRESS_VALUABLE_ONLY,
        COALESCE_BULK
    }

    /**
     * Mob-farm classification categories (4-bit code 1..14 fits directly into the existing
     * 64-shard {@code long[]} {@code regionTable} tag with 0 extra heap collections).
     */
    public enum MobFarmCategory {
        PIGLIN(1, "piglin", false),
        ENDERMAN(2, "enderman", false),
        IRON_GOLEM(3, "iron_golem", false),
        GUARDIAN(4, "guardian", false),
        WITHER_SKELETON(5, "wither_skeleton", false),
        BLAZE(6, "blaze", false),
        WITCH(7, "witch", false),
        SLIME(8, "slime", false),
        RAID(9, "raid", false),
        GHAST(10, "ghast", false),
        DROWNED(11, "drowned", false),
        CREEPER(12, "creeper", false),
        GENERIC_MOB(13, "generic", false),
        LIVESTOCK(14, "livestock", true);

        private final int code;
        private final String configKey;
        private final boolean environmentalOnly;

        MobFarmCategory(int code, String configKey, boolean environmentalOnly) {
            this.code = code;
            this.configKey = configKey;
            this.environmentalOnly = environmentalOnly;
        }

        public int code() {
            return code;
        }

        public String configKey() {
            return configKey;
        }

        public boolean isEnvironmentalOnly() {
            return environmentalOnly;
        }

        public static MobFarmCategory fromConfigKey(String key) {
            if (key == null || key.isEmpty()) {
                return null;
            }
            String normalized = key.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            for (MobFarmCategory c : values()) {
                if (c.configKey.equals(normalized)) {
                    return c;
                }
            }
            return null;
        }
    }

    public record HotspotSnapshot(
            String worldName,
            int x,
            int y,
            int z,
            String actor,
            String ruleKey,
            long suppressedCount,
            double suppressedPerSecond,
            long lastSeenMillis) {
    }

    private static volatile FarmControlEngine ACTIVE = new FarmControlEngine(FarmControlConfig.active(), () -> System.currentTimeMillis() / 1000L);

    private volatile FarmControlConfig config;
    private final LongSupplier clockSeconds;

    private final ShardedLongTable pointTable;
    private final ShardedLongTable regionTable;
    private final ShardedPlayerInteractTable playerInteractTable;
    private final Cache<UUID, WitherCageState> witherCageStates;

    private final ConcurrentHashMap<String, Integer> worldIndexMap = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Long, HotspotEntry> hotspots = new ConcurrentHashMap<>();
    private final LongAdder totalSuppressed = new LongAdder();
    private final LongAdder totalCoalesced = new LongAdder();

    public FarmControlEngine(FarmControlConfig config) {
        this(config, () -> System.currentTimeMillis() / 1000L);
    }

    public FarmControlEngine(FarmControlConfig config, LongSupplier clockSeconds) {
        this.config = Objects.requireNonNull(config, "config");
        this.clockSeconds = Objects.requireNonNull(clockSeconds, "clockSeconds");

        double scale = config.getScaleFactor();
        int pointSlotsPerShard = clampPow2((int) Math.round(BASE_POINT_SLOTS_PER_SHARD * scale), 256, 16384);
        int regionSlotsPerShard = clampPow2((int) Math.round(BASE_REGION_SLOTS_PER_SHARD * scale), 128, 4096);
        int interactSlotsPerShard = clampPow2((int) Math.round(BASE_INTERACT_SLOTS_PER_SHARD * scale), 128, 4096);

        this.pointTable = new ShardedLongTable(pointSlotsPerShard);
        this.regionTable = new ShardedLongTable(regionSlotsPerShard);
        this.playerInteractTable = new ShardedPlayerInteractTable(interactSlotsPerShard);
        this.witherCageStates = Caffeine.newBuilder()
                .maximumSize(MAX_WITHER_TRACKERS)
                .build();
    }

    public static FarmControlEngine active() {
        return ACTIVE;
    }

    public static void setActive(FarmControlEngine engine) {
        ACTIVE = Objects.requireNonNull(engine, "engine");
    }

    public static void reload(FarmControlConfig newConfig) {
        FarmControlConfig.setActive(newConfig);
        ACTIVE = new FarmControlEngine(newConfig);
    }

    public FarmControlConfig config() {
        return config;
    }

    public void updateConfig(FarmControlConfig newConfig) {
        this.config = Objects.requireNonNull(newConfig, "newConfig");
    }

    /**
     * Folia Region-affine shard index: 8x8 chunk (128x128 block) granularity.
     * Equivalent to {@code ((chunkX >> 3) * 31 ^ (chunkZ >> 3)) & 63}.
     */
    public static int shardIndex(int x, int z) {
        int regionX = x >> 7; // (x >> 4) >> 3
        int regionZ = z >> 7;
        return ((regionX * 31) ^ regionZ) & (SHARD_COUNT - 1);
    }

    public static boolean effectiveObserveOnly(FarmControlConfig cfg, RuleConfig rule) {
        if (rule != null && rule.modeOverride() != null) {
            return rule.modeOverride() == Mode.OBSERVE;
        }
        return cfg.isObserveOnly();
    }

    /**
     * Evaluates a block event against a specific farm-control rule.
     * Guarantees 0% false positives for real players and protected blocks.
     */
    public Decision evaluateBlockEvent(
            RuleId ruleId,
            String actor,
            World world,
            int x,
            int y,
            int z,
            Material material) {
        return evaluateBlockEvent(ruleId, actor, world == null ? "world" : world.getName(), x, y, z, material, null, null);
    }

    /**
     * Evaluates a block event (optionally with an entity UUID for Wither cage detection).
     */
    public Decision evaluateBlockEvent(
            RuleId ruleId,
            String actor,
            String worldName,
            int x,
            int y,
            int z,
            Material material,
            UUID entityUuid) {
        return evaluateBlockEvent(ruleId, actor, worldName, x, y, z, material, null, entityUuid);
    }

    /**
     * Evaluates a block event with optional CraftEngine custom block ID and entity UUID.
     */
    public Decision evaluateBlockEvent(
            RuleId ruleId,
            String actor,
            String worldName,
            int x,
            int y,
            int z,
            Material material,
            String customBlockId,
            UUID entityUuid) {
        FarmControlConfig cfg = this.config;
        if (!cfg.isEnabled() || ruleId == null) {
            return Decision.ALLOW;
        }
        // Iron Law 1: Real players NEVER enter block DROP suppression
        if (cfg.isNeverSuppressPlayers() && !FarmControlConfig.isMachineActor(actor)) {
            return Decision.ALLOW;
        }
        // Iron Law 2: Protected high-value blocks (including #beds/#doors/CraftEngine IDs) are NEVER suppressed
        if (cfg.isProtectedBlock(material, customBlockId)) {
            return Decision.ALLOW;
        }

        RuleConfig rule = cfg.getRule(ruleId);
        if (rule == null) {
            return Decision.ALLOW;
        }

        // Liquid cobble/flush farmable-material guardrail: never suppress torches, redstone, rails, buttons, building blocks
        if (ruleId == RuleId.LIQUID_COBBLE_AND_FLUSH) {
            if (rule.farmableMaterialsOnly() && material != null && !isFarmableLiquidMaterial(material)) {
                return Decision.ALLOW;
            }
        }

        // Wither-specific farmable-material guardrail & UUID cage detector
        boolean witherCageAccelerated = false;
        if (ruleId == RuleId.WITHER_CAGE) {
            if (rule.farmableMaterialsOnly() && material != null && !isFarmableWitherMaterial(material)) {
                return Decision.ALLOW;
            }
            if (rule.enableEntityCageDetector() && entityUuid != null) {
                int nowSec = currentRelativeSec();
                WitherCageState state = witherCageStates.get(entityUuid, ignored -> new WitherCageState());
                if (state != null) {
                    witherCageAccelerated = state.recordBreak(packPointKey(x, y, z), x, y, z, nowSec);
                }
            }
        }

        int wid = resolveWorldIndex(worldName);
        if (wid < 0) {
            return Decision.ALLOW;
        }
        int actorCode = encodeActor(actor);
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);

        if (witherCageAccelerated) {
            // Caged Wither breaking farmable blocks inside its 5x5x5 cage: still allow first-time
            // coordinate registration via pointTable, or accelerate directly via region sampling
            long pointKey = packPointKey(x, y, z);
            int tag = packTag(wid, ruleId.code(), actorCode);
            // Allow first break at a brand-new coordinate even in cage (Iron Law 3), suppress revisits >= 2
            int effectiveBurst = Math.min(rule.burstAllow(), 1);
            boolean suppress = pointTable.evaluate(shard, pointKey, tag, nowSec,
                    rule.windowSeconds(), effectiveBurst, rule.action() == Action.SAMPLE,
                    rule.sampleIntervalSeconds(), rule.cooldownSeconds());
            if (suppress) {
                recordHotspot(worldName, wid, x, y, z, actor, ruleId);
                return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
            }
            return Decision.ALLOW;
        }

        boolean suppress;
        if (rule.scope() == Scope.REGION_8X8X8) {
            long regionKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
            int tag = packTag(wid, ruleId.code(), actorCode);
            suppress = regionTable.evaluate(shard, regionKey, tag, nowSec,
                    rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                    rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        }
        else {
            long pointKey = packPointKey(x, y, z);
            int tag = packTag(wid, ruleId.code(), actorCode);
            suppress = pointTable.evaluate(shard, pointKey, tag, nowSec,
                    rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                    rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        }

        if (suppress) {
            recordHotspot(worldName, wid, x, y, z, actor, ruleId);
            if (effectiveObserveOnly(cfg, rule)) {
                return Decision.ALLOW;
            }
            return rule.action() == Action.VALUABLE_ONLY ? Decision.SUPPRESS_VALUABLE_ONLY : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    /**
     * Evaluates whether a machine container batch has entered hot state (VALUABLE_ONLY).
     * First {@code burstAllow} (default 32) batches on any container are 100% ALLOW to prevent theft blind spots.
     */
    public Decision evaluateMachineContainer(String actor, String worldName, int x, int y, int z) {
        FarmControlConfig cfg = this.config;
        if (!cfg.isEnabled()) {
            return Decision.ALLOW;
        }
        if (cfg.isNeverSuppressPlayers() && !FarmControlConfig.isMachineActor(actor)) {
            return Decision.ALLOW;
        }
        RuleConfig rule = cfg.getRule(RuleId.MACHINE_CONTAINER);
        if (rule == null) {
            return Decision.ALLOW;
        }
        int wid = resolveWorldIndex(worldName);
        if (wid < 0) {
            return Decision.ALLOW;
        }
        int actorCode = encodeActor(actor);
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);
        long pointKey = packPointKey(x, y, z);
        int tag = packTag(wid, RuleId.MACHINE_CONTAINER.code(), actorCode);

        boolean hot = pointTable.evaluate(shard, pointKey, tag, nowSec,
                rule.windowSeconds(), rule.burstAllow(), false,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (hot) {
            if (effectiveObserveOnly(cfg, rule)) {
                recordHotspot(worldName, wid, x, y, z, actor, RuleId.MACHINE_CONTAINER);
                return Decision.ALLOW;
            }
            return rule.action() == Action.COALESCE ? Decision.COALESCE_BULK : Decision.SUPPRESS_VALUABLE_ONLY;
        }
        return Decision.ALLOW;
    }

    /**
     * Records a suppressed container item event for {@code /hp farmtop} observability.
     */
    public void recordContainerSuppression(String worldName, int x, int y, int z, String actor) {
        int wid = resolveWorldIndex(worldName);
        if (wid >= 0) {
            recordHotspot(worldName, wid, x, y, z, actor, RuleId.MACHINE_CONTAINER);
        }
    }

    /**
     * Records a lossless hot-bulk container coalescing batch for {@code /hp farmtop} observability
     * without inflating {@link #totalSuppressedCount()}.
     */
    public void recordContainerCoalescing(String worldName, int x, int y, int z, String actor) {
        int wid = resolveWorldIndex(worldName);
        if (wid >= 0) {
            long baseKey = packRegionKey(wid, RuleId.MACHINE_CONTAINER.code(), x >> 3, y >> 3, z >> 3);
            long hotspotKey = baseKey ^ 0x517CC1B727220A95L;
            recordHotspotInternal(worldName, x, y, z, actor, hotspotKey,
                    RuleId.MACHINE_CONTAINER.configKey() + ":coalesce", false);
        }
    }

    /**
     * Evaluates an entity death event against fine-grained mob-farm rules
     * ({@link RuleId#ENTITY_KILLS_ENVIRONMENTAL} and {@link RuleId#MOB_FARM_KILLS}).
     *
     * <p>Zero-false-positive iron law: named entities, villagers, wandering traders, allays,
     * copper golems, tamed pets, mounts (including Happy Ghast), rare passive mobs, display/frame
     * entities, bosses, player-built iron golems, tracked player-spawned entities, and mobs with
     * custom/valuable equipment are NEVER suppressed.
     */
    public Decision evaluateMobFarmKill(String actor, LivingEntity entity, DamageCause cause) {
        FarmControlConfig cfg = this.config;
        if (entity == null) {
            return Decision.ALLOW;
        }
        if (isProtectedEntity(entity, cfg)) {
            return Decision.ALLOW;
        }
        Location loc = entity.getLocation();
        if (loc == null) {
            return Decision.ALLOW;
        }
        World world = loc.getWorld();
        String worldName = world == null ? "world" : world.getName();
        return evaluateMobFarmKill(actor, worldName, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(),
                MobFarmPolicy.safeEntityTypeName(entity), cause, false);
    }

    /**
     * Evaluates a mob-farm kill using primitive coordinates and entity type name
     * (1.21.1–26.4 version-safe string classification; zero heap allocations on hot path).
     */
    public Decision evaluateMobFarmKill(
            String actor,
            String worldName,
            int x,
            int y,
            int z,
            String entityTypeName,
            DamageCause cause,
            boolean protectedEntity) {
        FarmControlConfig cfg = this.config;
        if (protectedEntity || entityTypeName == null || entityTypeName.isEmpty()) {
            return Decision.ALLOW;
        }
        if ("#command".equals(actor) || isProtectedEntityTypeName(entityTypeName)) {
            return Decision.ALLOW;
        }

        MobFarmCategory category = classifyMobFarmCategory(entityTypeName);
        if (category == null) {
            return Decision.ALLOW;
        }

        int wid = resolveWorldIndex(worldName);
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);
        boolean environmental = isEnvironmentalKill(actor, cause);

        // Explicit per-farm-type hard switch (logging.mob-farms.types.<type>: false)
        // Always takes effect regardless of farm-control.mode (protected entities already returned ALLOW above),
        // but NEVER suppresses manual player killing of environmental-only livestock categories (cows/sheep/pigs/chickens).
        if (!cfg.isMobFarmTypeEnabled(category) && (environmental || !category.isEnvironmentalOnly())) {
            RuleId ruleId = environmental ? RuleId.ENTITY_KILLS_ENVIRONMENTAL : RuleId.MOB_FARM_KILLS;
            if (wid >= 0) {
                RuleConfig r = cfg.getRule(ruleId);
                boolean isHotspot = false;
                if (r != null) {
                    long regionKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
                    int tag = packTag(wid, ruleId.code(), category.code());
                    isHotspot = regionTable.evaluate(shard, regionKey, tag, nowSec,
                            r.windowSeconds(), r.burstAllow(), r.action() == Action.SAMPLE,
                            r.sampleIntervalSeconds(), r.cooldownSeconds());
                }
                if (cfg.isEnabled() && isHotspot) {
                    recordMobFarmHotspot(worldName, wid, x, y, z, actor, ruleId, category);
                }
            }
            return Decision.SUPPRESS_DROP;
        }

        if (environmental) {
            RuleConfig rule = cfg.getRule(RuleId.ENTITY_KILLS_ENVIRONMENTAL);
            // Explicit hard switch (logging.mob-farms.entity-kills-environmental: false)
            if (!cfg.isEntityKillsEnvironmental()) {
                if (wid >= 0) {
                    boolean isHotspot = false;
                    if (rule != null) {
                        long regionKey = packRegionKey(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), x >> 3, y >> 3, z >> 3);
                        int tag = packTag(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), category.code());
                        isHotspot = regionTable.evaluate(shard, regionKey, tag, nowSec,
                                rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
                    }
                    if (cfg.isEnabled() && isHotspot) {
                        recordMobFarmHotspot(worldName, wid, x, y, z, actor, RuleId.ENTITY_KILLS_ENVIRONMENTAL, category);
                    }
                }
                return Decision.SUPPRESS_DROP;
            }
            if (!cfg.isEnabled() || wid < 0 || rule == null) {
                return Decision.ALLOW;
            }
            long regionKey = packRegionKey(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), x >> 3, y >> 3, z >> 3);
            int tag = packTag(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), category.code());
            boolean suppress = regionTable.evaluate(shard, regionKey, tag, nowSec,
                    rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                    rule.sampleIntervalSeconds(), rule.cooldownSeconds());
            if (suppress) {
                recordMobFarmHotspot(worldName, wid, x, y, z, actor, RuleId.ENTITY_KILLS_ENVIRONMENTAL, category);
                return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
            }
            return Decision.ALLOW;
        }

        // Non-environmental kills (e.g. player AFK grinding or mob-vs-mob):
        // Never throttle manual player killing of livestock (cows/sheep/pigs/chickens).
        if (category.isEnvironmentalOnly()) {
            return Decision.ALLOW;
        }
        boolean realPlayerActor = !FarmControlConfig.isMachineActor(actor);
        if (realPlayerActor && !cfg.isThrottlePlayerAfkKills()) {
            return Decision.ALLOW;
        }
        String playerKey = realPlayerActor ? (actor == null ? "" : actor.toLowerCase(Locale.ROOT)) : null;
        RuleConfig rule = cfg.getRule(RuleId.MOB_FARM_KILLS);
        // Explicit hard switch (logging.mob-farms.mob-farm-kills: false)
        if (!cfg.isMobFarmKills()) {
            if (wid >= 0) {
                boolean isHotspot = false;
                if (rule != null) {
                    long regionKey = packRegionKey(wid, RuleId.MOB_FARM_KILLS.code(), x >> 3, y >> 3, z >> 3);
                    int tag = packTag(wid, RuleId.MOB_FARM_KILLS.code(), category.code());
                    isHotspot = regionTable.evaluate(shard, regionKey, tag, playerKey, nowSec,
                            rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                            rule.sampleIntervalSeconds(), rule.cooldownSeconds());
                }
                if (cfg.isEnabled() && isHotspot) {
                    recordMobFarmHotspot(worldName, wid, x, y, z, actor, RuleId.MOB_FARM_KILLS, category);
                }
            }
            return Decision.SUPPRESS_DROP;
        }
        if (!cfg.isEnabled() || wid < 0 || rule == null) {
            return Decision.ALLOW;
        }
        long regionKey = packRegionKey(wid, RuleId.MOB_FARM_KILLS.code(), x >> 3, y >> 3, z >> 3);
        int tag = packTag(wid, RuleId.MOB_FARM_KILLS.code(), category.code());
        boolean suppress = regionTable.evaluate(shard, regionKey, tag, playerKey, nowSec,
                rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (suppress) {
            recordMobFarmHotspot(worldName, wid, x, y, z, actor, RuleId.MOB_FARM_KILLS, category);
            return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    /**
     * Evaluates a ground-item pickup in a potential mob-farm hotspot.
     * Enchanted items, items with custom NBT/ItemMeta, and valuable materials are ALWAYS 100% preserved.
     */
    public Decision evaluateMobFarmDropPickup(
            String playerName,
            String worldName,
            int x,
            int y,
            int z,
            ItemStack itemStack) {
        FarmControlConfig cfg = this.config;
        if (itemStack == null || itemStack.getType() == Material.AIR) {
            return Decision.ALLOW;
        }
        // Iron Law: enchanted, custom NBT/ItemMeta, or valuable items are NEVER suppressed
        if (cfg.isValuableItem(itemStack) || MobFarmPolicy.hasCustomMetaOrEnchants(itemStack)) {
            return Decision.ALLOW;
        }
        Material mat = itemStack.getType();
        if (!cfg.isMobFarmBulkDrop(mat)) {
            return Decision.ALLOW;
        }

        int wid = resolveWorldIndex(worldName);
        if (wid < 0) {
            return Decision.ALLOW;
        }
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);
        MobFarmCategory category = classifyBulkDropCategory(mat);

        // Guardrail: never suppress or rate-limit plain bulk item pickups outside an active
        // 8x8x8 mob-farm kill hotspot (prevents false positives when picking up bulk ores/ingots
        // from broken storage chests under global farm-control.mode: enforce).
        if (!isMobFarmRegionHotInternal(wid, shard, x, y, z, nowSec, cfg)) {
            return Decision.ALLOW;
        }

        // Explicit hard switch (logging.mob-farms.mob-farm-drops-pickup: false):
        // When this 8x8x8 region is an active mob-farm kill zone, always suppress plain bulk drops regardless of observe mode.
        if (!cfg.isMobFarmDropsPickup()) {
            if (cfg.isEnabled()) {
                recordMobFarmHotspot(worldName, wid, x, y, z, playerName, RuleId.MOB_FARM_DROPS_PICKUP, category);
            }
            return Decision.SUPPRESS_DROP;
        }

        if (!cfg.isEnabled()) {
            return Decision.ALLOW;
        }
        RuleConfig rule = cfg.getRule(RuleId.MOB_FARM_DROPS_PICKUP);
        if (rule == null) {
            return Decision.ALLOW;
        }
        long regionKey = packRegionKey(wid, RuleId.MOB_FARM_DROPS_PICKUP.code(), x >> 3, y >> 3, z >> 3);
        int tag = packTag(wid, RuleId.MOB_FARM_DROPS_PICKUP.code(), category.code());
        boolean suppress = regionTable.evaluate(shard, regionKey, tag, nowSec,
                rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (suppress) {
            recordMobFarmHotspot(worldName, wid, x, y, z, playerName, RuleId.MOB_FARM_DROPS_PICKUP, category);
            return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    /**
     * Checks whether the {@code 8x8x8} micro-region containing {@code (worldName, x, y, z)} is currently
     * an active mob-farm kill hotspot (0 allocations, O(1) lookup in {@code regionTable}).
     */
    public boolean isMobFarmRegionHot(String worldName, int x, int y, int z) {
        Integer wid = worldIndexMap.get(worldName == null ? "" : worldName);
        if (wid == null) {
            return false;
        }
        return isMobFarmRegionHotInternal(wid, shardIndex(x, z), x, y, z, currentRelativeSec(), this.config);
    }

    private boolean isMobFarmRegionHotInternal(int wid, int shard, int x, int y, int z, int nowSec, FarmControlConfig cfg) {
        RuleConfig killRule = cfg.getRule(RuleId.MOB_FARM_KILLS);
        if (killRule != null) {
            long killKey = packRegionKey(wid, RuleId.MOB_FARM_KILLS.code(), x >> 3, y >> 3, z >> 3);
            if (regionTable.isKeyHot(shard, killKey, wid, nowSec, Math.max(killRule.windowSeconds(), killRule.cooldownSeconds()))) {
                return true;
            }
        }
        RuleConfig envRule = cfg.getRule(RuleId.ENTITY_KILLS_ENVIRONMENTAL);
        if (envRule != null) {
            long envKey = packRegionKey(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), x >> 3, y >> 3, z >> 3);
            if (regionTable.isKeyHot(shard, envKey, wid, nowSec, Math.max(envRule.windowSeconds(), envRule.cooldownSeconds()))) {
                return true;
            }
        }
        return false;
    }

    public static boolean isProtectedEntity(Entity entity, FarmControlConfig cfg) {
        return MobFarmPolicy.isProtectedEntity(entity, cfg);
    }

    public static boolean isProtectedEntityTypeName(String entityTypeName) {
        return MobFarmPolicy.isProtectedEntityTypeName(entityTypeName);
    }

    public static MobFarmCategory classifyMobFarmCategory(String entityTypeName) {
        return MobFarmPolicy.classifyMobFarmCategory(entityTypeName);
    }

    public static MobFarmCategory classifyBulkDropCategory(Material material) {
        return MobFarmPolicy.classifyBulkDropCategory(material);
    }

    public static boolean isEnvironmentalKill(String actor, DamageCause cause) {
        return MobFarmPolicy.isEnvironmentalKill(actor, cause);
    }

    /**
     * Anti-pollution hook: called when a real player places or breaks a block.
     * Immediately zeroes all POINT slots for {@code (world, x, y, z)} and clears
     * the enclosing {@code 8x8x8} REGION slot so newly built structures get 100% logging.
     */
    public void onPlayerBlockMutation(World world, int x, int y, int z) {
        if (world == null) {
            return;
        }
        onPlayerBlockMutation(world.getName(), x, y, z);
    }

    public void onPlayerBlockMutation(String worldName, int x, int y, int z) {
        Integer wid = worldIndexMap.get(worldName == null ? "" : worldName);
        if (wid == null) {
            return; // No farm has registered this world yet.
        }
        int shard = shardIndex(x, z);
        long pointKey = packPointKey(x, y, z);
        pointTable.invalidateCoordinate(shard, pointKey, wid);
        // Also clear dispenser-bonemeal 8x8x8 region slot covering this coordinate
        long regionKey = packRegionKey(wid, RuleId.DISPENSER_BONEMEAL.code(), x >> 3, y >> 3, z >> 3);
        regionTable.invalidateExactKey(shard, regionKey);
    }

    /**
     * Leading-edge + player-change player interaction deduplication.
     * Always logs the FIRST click and ALWAYS logs whenever a DIFFERENT player clicks the coordinate.
     *
     * @return {@code true} if the interaction should be logged, {@code false} if suppressed as spam
     */
    public boolean shouldLogPlayerInteraction(World world, int x, int y, int z, String playerName, Material blockType) {
        return shouldLogPlayerInteraction(world == null ? "world" : world.getName(), x, y, z, playerName, cooldownForBlock(blockType));
    }

    public boolean shouldLogPlayerInteraction(String worldName, int x, int y, int z, String playerName, int cooldownSeconds) {
        FarmControlConfig cfg = this.config;
        if (!cfg.isEnabled() || !cfg.isPlayerInteractionDedupEnabled() || playerName == null || playerName.isEmpty()) {
            return true;
        }
        int wid = resolveWorldIndex(worldName);
        if (wid < 0) {
            return true;
        }
        int shard = shardIndex(x, z);
        long key = packPointKey(x, y, z);
        int playerHash = hashPlayer(playerName);
        int nowSec = currentRelativeSec();
        return playerInteractTable.checkAndUpdate(shard, key, wid, playerHash, nowSec, Math.max(1, cooldownSeconds));
    }

    public boolean shouldLogPlayerEntityInteraction(String worldName, UUID entityUuid, String playerName) {
        FarmControlConfig cfg = this.config;
        if (!cfg.isEnabled() || !cfg.isPlayerInteractionDedupEnabled() || entityUuid == null || playerName == null || playerName.isEmpty()) {
            return true;
        }
        int wid = resolveWorldIndex(worldName);
        if (wid < 0) {
            return true;
        }
        long key = entityUuid.getMostSignificantBits() ^ Long.rotateLeft(entityUuid.getLeastSignificantBits(), 17);
        int shard = (int) ((key ^ (key >>> 32)) & (SHARD_COUNT - 1));
        int playerHash = hashPlayer(playerName);
        int nowSec = currentRelativeSec();
        return playerInteractTable.checkAndUpdate(shard, key, wid, playerHash, nowSec, cfg.getPlayerEntityCooldownSeconds());
    }

    private int cooldownForBlock(Material blockType) {
        FarmControlConfig cfg = this.config;
        if (blockType != null && (BlockGroup.CONTAINERS.contains(blockType) || FarmControlConfig.isContainerMaterial(blockType))) {
            return cfg.getPlayerContainerCooldownSeconds();
        }
        return cfg.getPlayerRedstoneDoorCooldownSeconds();
    }

    public boolean isWitherCaged(UUID witherUuid) {
        if (witherUuid == null) {
            return false;
        }
        WitherCageState state = witherCageStates.getIfPresent(witherUuid);
        return state != null && state.isCaged();
    }

    public long totalSuppressedCount() {
        return totalSuppressed.sum();
    }

    public long totalCoalescedCount() {
        return totalCoalesced.sum();
    }

    public int trackedHotspotCount() {
        return hotspots.size();
    }

    public List<HotspotSnapshot> getTopHotspots(int limit) {
        int max = Math.max(1, Math.min(limit, 50));
        long nowMillis = clockSeconds.getAsLong() * 1000L;
        List<HotspotSnapshot> list = new ArrayList<>(Math.min(hotspots.size(), 64));
        for (HotspotEntry entry : hotspots.values()) {
            long count = entry.suppressed.sum();
            if (count <= 0L) {
                continue;
            }
            long elapsedMillis = Math.max(1000L, nowMillis - entry.firstSeenMillis);
            double rate = (count * 1000.0) / elapsedMillis;
            list.add(new HotspotSnapshot(
                    entry.worldName,
                    entry.x,
                    entry.y,
                    entry.z,
                    entry.actor,
                    entry.ruleKey,
                    count,
                    rate,
                    entry.lastSeenMillis));
        }
        list.sort(Comparator.comparingLong(HotspotSnapshot::suppressedCount).reversed());
        if (list.size() > max) {
            return new ArrayList<>(list.subList(0, max));
        }
        return list;
    }

    public void resetStats() {
        hotspots.clear();
        totalSuppressed.reset();
        totalCoalesced.reset();
    }

    public void resetAll() {
        pointTable.clear();
        regionTable.clear();
        playerInteractTable.clear();
        witherCageStates.invalidateAll();
        resetStats();
    }

    /** Payload of the live primitive tables, plus lazily allocated shard arrays. No entry scan. */
    public long estimatedTableBytes() {
        long interactSlots = (long) playerInteractTable.shards.length * playerInteractTable.shards[0].keys.length;
        return (pointTable.totalSlots() + regionTable.totalSlots() + interactSlots) * 2L * Long.BYTES
                + pointTable.sidecarBytes() + regionTable.sidecarBytes();
    }

    public int pointTableTotalSlots() {
        return pointTable.totalSlots();
    }

    public int regionTableTotalSlots() {
        return regionTable.totalSlots();
    }

    private void recordHotspot(String worldName, int wid, int x, int y, int z, String actor, RuleId ruleId) {
        recordHotspotInternal(worldName, x, y, z, actor,
                packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3),
                ruleId.configKey());
    }

    private void recordMobFarmHotspot(String worldName, int wid, int x, int y, int z, String actor,
            RuleId ruleId, MobFarmCategory category) {
        long baseKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
        long hotspotKey = category == null ? baseKey : (baseKey ^ (category.code() * 0x9E3779B97F4A7C15L));
        String ruleKey = category == null ? ruleId.configKey() : (ruleId.configKey() + ":" + category.configKey());
        recordHotspotInternal(worldName, x, y, z, actor, hotspotKey, ruleKey);
    }

    private void recordHotspotInternal(String worldName, int x, int y, int z, String actor, long hotspotKey, String ruleKey) {
        recordHotspotInternal(worldName, x, y, z, actor, hotspotKey, ruleKey, true);
    }

    private void recordHotspotInternal(String worldName, int x, int y, int z, String actor, long hotspotKey, String ruleKey, boolean countAsSuppressed) {
        if (countAsSuppressed) {
            totalSuppressed.increment();
        }
        else {
            totalCoalesced.increment();
        }
        long nowMillis = clockSeconds.getAsLong() * 1000L;
        HotspotEntry existing = hotspots.get(hotspotKey);
        if (existing != null) {
            existing.suppressed.increment();
            existing.lastSeenMillis = nowMillis;
            return;
        }
        if (hotspots.size() >= MAX_HOTSPOTS) {
            evictLowestHotspot();
        }
        HotspotEntry created = hotspots.computeIfAbsent(hotspotKey,
                ignored -> new HotspotEntry(worldName == null ? "world" : worldName, x, y, z,
                        actor == null ? "#unknown" : actor, ruleKey, nowMillis));
        created.suppressed.increment();
        created.lastSeenMillis = nowMillis;
    }

    private void evictLowestHotspot() {
        Long victimKey = null;
        long victimScore = Long.MAX_VALUE;
        int checked = 0;
        for (Map.Entry<Long, HotspotEntry> entry : hotspots.entrySet()) {
            long c = entry.getValue().suppressed.sum();
            if (c < victimScore) {
                victimScore = c;
                victimKey = entry.getKey();
            }
            if (++checked >= 64) {
                break;
            }
        }
        if (victimKey != null) {
            hotspots.remove(victimKey);
        }
    }

    /**
     * Reclaims the 5-bit world index slot and scrubs all hash-table entries for an unloaded world
     * so dynamic/minigame world churn never exhausts the 31-world capacity.
     */
    public void onWorldUnload(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return;
        }
        synchronized (worldIndexMap) {
            Integer wid = worldIndexMap.remove(worldName);
            if (wid == null) return;
            // Do not let another world reuse this ID until all three tables are clear.
            pointTable.clearWorld(wid);
            regionTable.clearWorld(wid);
            playerInteractTable.clearWorld(wid);
        }
        hotspots.entrySet().removeIf(entry -> worldName.equals(entry.getValue().worldName));
    }

    private int resolveWorldIndex(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return 0;
        }
        Integer id = worldIndexMap.get(worldName);
        if (id != null) {
            return id;
        }
        // Five bits are stored in the table tag. Never recycle a live world's slot.
        if (worldIndexMap.size() >= 31) {
            return -1;
        }
        synchronized (worldIndexMap) {
            id = worldIndexMap.get(worldName);
            if (id != null) {
                return id;
            }
            int usedMask = 0;
            for (Integer existing : worldIndexMap.values()) {
                if (existing != null && existing >= 1 && existing <= 31) {
                    usedMask |= (1 << existing);
                }
            }
            int next = -1;
            for (int candidate = 1; candidate <= 31; candidate++) {
                if ((usedMask & (1 << candidate)) == 0) {
                    next = candidate;
                    break;
                }
            }
            if (next < 0) {
                return -1;
            }
            worldIndexMap.put(worldName, next);
            return next;
        }
    }

    private int currentRelativeSec() {
        long rel = clockSeconds.getAsLong() - EPOCH_BASE_SECONDS;
        if (rel < 1L) {
            // Handle synthetic test clocks starting at e.g. 0 or 1000
            rel = Math.max(1L, clockSeconds.getAsLong() & 0x3FFFFFFFL);
        }
        return (int) (rel & 0x3FFFFFFFL);
    }

    static long packPointKey(int x, int y, int z) {
        return (((long) (x & 0x3FFFFFF)) << 38)
                | (((long) (z & 0x3FFFFFF)) << 12)
                | ((long) ((y + 2048) & 0xFFF));
    }

    static long packRegionKey(int wid, int ruleCode, int rx, int ry, int rz) {
        return (((long) (wid & 0x1F)) << 59)
                | (((long) (ruleCode & 0xF)) << 55)
                | (((long) (rx & 0x7FFFFF)) << 32)
                | (((long) (rz & 0x7FFFFF)) << 9)
                | ((long) ((ry + 256) & 0x1FF));
    }

    static int packTag(int wid, int ruleCode, int actorCode) {
        // 13 bits: [wid: 5][rule: 4][actor: 4]
        return ((wid & 0x1F) << 8) | ((ruleCode & 0xF) << 4) | (actorCode & 0xF);
    }

    private static int encodeActor(String actor) {
        if (actor == null) {
            return 0;
        }
        switch (actor) {
            case "#dispenser":
                return 1;
            case "#wither":
                return 2;
            case "#water":
                return 3;
            case "#lava":
                return 4;
            case "#piston":
                return 5;
            case "#hopper":
                return 6;
            case "#dropper":
                return 7;
            case "#villager":
                return 8;
            case "#sheep":
                return 9;
            case "#fox":
                return 10;
            case "#snowman":
                return 11;
            case "#copper_golem":
                return 12;
            case "#crafter":
                return 13;
            case "#furnace":
                return 14;
            default:
                return 15;
        }
    }

    private static int hashPlayer(String playerName) {
        int h = playerName.toLowerCase(Locale.ROOT).hashCode();
        h ^= (h >>> 16);
        int masked = h & 0xFFFFF; // 20-bit player fingerprint
        return masked == 0 ? 1 : masked;
    }

    public static boolean isFarmableLiquidMaterial(Material material) {
        if (material == null) {
            return false;
        }
        switch (material) {
            case COBBLESTONE:
            case STONE:
            case BASALT:
            case OBSIDIAN:
            case WATER:
            case LAVA:
            case SNOW:
            case MOSS_BLOCK:
            case MOSS_CARPET:
            case SHORT_GRASS:
            case TALL_GRASS:
            case WHEAT:
            case CARROTS:
            case POTATOES:
            case BEETROOTS:
            case NETHER_WART:
            case SUGAR_CANE:
            case BAMBOO:
            case KELP:
            case KELP_PLANT:
            case RED_MUSHROOM:
            case BROWN_MUSHROOM:
            case SNOW_BLOCK:
            case ICE:
            case PACKED_ICE:
            case BLUE_ICE:
                return true;
            default:
                String name = material.name();
                return name.endsWith("_CONCRETE")
                        || name.endsWith("_CONCRETE_POWDER")
                        || name.startsWith("PALE_MOSS");
        }
    }

    public static boolean isFarmableWitherMaterial(Material material) {
        if (material == null) {
            return false;
        }
        switch (material) {
            case COBBLESTONE:
            case STONE:
            case DEEPSLATE:
            case COBBLED_DEEPSLATE:
            case BASALT:
            case SMOOTH_BASALT:
            case OBSIDIAN:
            case MOSS_BLOCK:
            case MOSS_CARPET:
            case WATER:
            case LAVA:
            case SNOW:
            case SNOW_BLOCK:
            case ICE:
            case PACKED_ICE:
            case MUD:
            case CLAY:
            case DIRT:
            case ROOTED_DIRT:
            case COARSE_DIRT:
            case GRASS_BLOCK:
            case MYCELIUM:
            case NETHERRACK:
            case END_STONE:
            case SUGAR_CANE:
            case BAMBOO:
            case CACTUS:
            case PUMPKIN:
            case MELON:
            case VINE:
            case KELP:
            case KELP_PLANT:
            case SEAGRASS:
            case TALL_SEAGRASS:
            case AZALEA:
            case FLOWERING_AZALEA:
            case DRIPSTONE_BLOCK:
            case POINTED_DRIPSTONE:
            case SCULK:
            case SCULK_VEIN:
                return true;
            default:
                String name = material.name();
                return name.endsWith("_LOG")
                        || name.endsWith("_WOOD")
                        || name.endsWith("_LEAVES")
                        || name.endsWith("_STEM")
                        || name.endsWith("_HYPHAE")
                        || name.endsWith("_ROOTS")
                        || name.endsWith("_FUNGUS")
                        || name.endsWith("_NYLIUM")
                        || name.startsWith("PALE_MOSS")
                        || name.endsWith("_VINES")
                        || name.endsWith("_VINES_PLANT");
        }
    }

    private static int clampPow2(int value, int min, int max) {
        int clamped = Math.max(min, Math.min(max, value));
        int pow2 = Integer.highestOneBit(clamped);
        if (pow2 < clamped) {
            pow2 <<= 1;
        }
        return Math.max(min, Math.min(max, pow2));
    }

    private static int mix64ToInt(long k, int salt) {
        long z = k ^ ((long) salt * 0x9E3779B97F4A7C15L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) (z ^ (z >>> 31));
    }

    /**
     * 64-shard fixed-capacity 4-way set-associative primitive {@code long[]} table.
     *
     * <p>Meta layout (64 bits):
     * <ul>
     *   <li>bits 34..63 (30 bits): {@code lastSec} (relative seconds, 0 = empty slot)</li>
     *   <li>bits 22..33 (12 bits): {@code count} (saturating up to 4095)</li>
     *   <li>bits  9..21 (13 bits): {@code tag} ({@code [wid:5][rule:4][actor:4]})</li>
     *   <li>bit   8     ( 1 bit ): {@code hot} flag</li>
     *   <li>bits 0..7 are reserved; exact sample times use a bounded, lazily allocated sidecar</li>
     * </ul>
     */
    private static final class ShardedLongTable {
        private final Shard[] shards = new Shard[SHARD_COUNT];
        private final int slotsPerShard;

        ShardedLongTable(int slotsPerShard) {
            this.slotsPerShard = slotsPerShard;
            int setsPerShard = Math.max(1, slotsPerShard / WAYS);
            for (int i = 0; i < SHARD_COUNT; i++) {
                shards[i] = new Shard(setsPerShard);
            }
        }

        int totalSlots() {
            return slotsPerShard * SHARD_COUNT;
        }

        long sidecarBytes() {
            long bytes = 0L;
            for (Shard shard : shards) {
                synchronized (shard) {
                    if (shard.extended != null) bytes += (long) shard.extended.length * Integer.BYTES;
                    // Approximate compressed references; player strings may be shared with the server.
                    if (shard.players != null) bytes += (long) shard.players.length * Integer.BYTES;
                }
            }
            return bytes;
        }

        boolean evaluate(int shardIdx, long key, int tag, int nowSec, int windowSec, int burstAllow,
                boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
            return evaluate(shardIdx, key, tag, null, nowSec, windowSec, burstAllow, sampleMode, sampleIntervalSec, cooldownSec);
        }

        boolean evaluate(int shardIdx, long key, int tag, String player, int nowSec, int windowSec, int burstAllow,
                boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
            return shards[shardIdx].evaluate(key, tag, player, nowSec, windowSec, burstAllow, sampleMode, sampleIntervalSec, cooldownSec);
        }

        boolean isKeyHot(int shardIdx, long key, int wid, int nowSec, int activeWindowSec) {
            return shards[shardIdx].isKeyHot(key, wid, nowSec, activeWindowSec);
        }

        void invalidateCoordinate(int shardIdx, long key, int wid) {
            shards[shardIdx].invalidateCoordinate(key, wid);
        }

        void invalidateExactKey(int shardIdx, long key) {
            shards[shardIdx].invalidateExactKey(key);
        }

        void clear() {
            for (Shard shard : shards) {
                shard.clear();
            }
        }

        void clearWorld(int wid) {
            for (Shard shard : shards) {
                shard.clearWorld(wid);
            }
        }

        private static final class Shard {
            private final long[] keys;
            private final long[] meta;
            private final int setMask;
            // Lazy, fixed-size sidecar: exact last-sample second for hot SAMPLE slots, or
            // extended burst count for cold slots whose configured limit exceeds 4095.
            private int[] extended;
            // Only regions with player kills need this bounded sidecar. Keep the category in
            // the tag and the region key intact so hot-region lookups still see every actor.
            private String[] players;

            private void setExtended(int slot, int value) {
                if (extended == null) extended = new int[keys.length];
                extended[slot] = value;
            }

            Shard(int setsPerShard) {
                int len = setsPerShard * WAYS;
                this.keys = new long[len];
                this.meta = new long[len];
                this.setMask = setsPerShard - 1;
            }

            synchronized boolean evaluate(long key, int tag, String player, int nowSec, int windowSec, int burstAllow,
                    boolean sampleMode, int sampleIntervalSec, int cooldownSec) {
                int setIdx = mix64ToInt(key, tag >> 8) & setMask;
                int base = setIdx << 2;

                int hitSlot = -1;
                int victimSlot = base;
                int oldestSec = Integer.MAX_VALUE;

                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m == 0L) {
                        if (hitSlot < 0) {
                            victimSlot = idx;
                            oldestSec = -1;
                        }
                        continue;
                    }
                    int slotTag = (int) ((m >>> 9) & 0x1FFFL);
                    if (keys[idx] == key && slotTag == tag && Objects.equals(players == null ? null : players[idx], player)) {
                        hitSlot = idx;
                        break;
                    }
                    int slotSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                    if (slotSec < oldestSec) {
                        oldestSec = slotSec;
                        victimSlot = idx;
                    }
                }

                if (hitSlot < 0) {
                    if (players == null && player != null) players = new String[keys.length];
                    if (players != null) players[victimSlot] = player;
                    keys[victimSlot] = key;
                    meta[victimSlot] = packMeta(nowSec, 1, tag, false);
                    return false; // 1st event ALWAYS allowed
                }

                long m = meta[hitSlot];
                int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                int count = (int) ((m >>> 22) & 0xFFFL);
                boolean wasHot = ((m >>> 8) & 1L) != 0L;


                int elapsed = nowSec - lastSec;
                int activeWindow = wasHot ? Math.max(windowSec, cooldownSec) : windowSec;
                if (elapsed < 0 || elapsed > activeWindow) {
                    // Window expired: cool down completely
                    meta[hitSlot] = packMeta(nowSec, 1, tag, false);
                    return false;
                }

                if (!wasHot) {
                    int seen = count == 4095 && burstAllow > 4095 && extended != null ? extended[hitSlot] : count;
                    if (seen < burstAllow) {
                        int next = seen + 1;
                        if (next >= 4095 && burstAllow > 4095) setExtended(hitSlot, next);
                        // Cold slots store the start, not the timestamp of the most recent event.
                        meta[hitSlot] = packMeta(lastSec, Math.min(4095, next), tag, false);
                        return false;
                    }
                    if (sampleMode) setExtended(hitSlot, lastSec);
                }
                meta[hitSlot] = packMeta(nowSec, 0, tag, true);
                if (sampleMode && (extended == null || nowSec - extended[hitSlot] >= sampleIntervalSec)) {
                    setExtended(hitSlot, nowSec);
                    return false;
                }
                return true; // Suppress!
            }

            synchronized boolean isKeyHot(long key, int wid, int nowSec, int activeWindowSec) {
                int setIdx = mix64ToInt(key, wid & 0x1F) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m != 0L && keys[idx] == key) {
                        boolean wasHot = ((m >>> 8) & 1L) != 0L;
                        if (!wasHot) {
                            continue;
                        }
                        int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                        int elapsed = nowSec - lastSec;
                        if (elapsed >= 0 && elapsed <= activeWindowSec) {
                            return true;
                        }
                    }
                }
                return false;
            }

            synchronized void invalidateCoordinate(long key, int wid) {
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m != 0L && keys[idx] == key) {
                        int slotWid = (int) ((m >>> 17) & 0x1FL);
                        if (slotWid == (wid & 0x1F)) {
                            meta[idx] = 0L;
                            keys[idx] = 0L;
                            if (players != null) players[idx] = null;
                        }
                    }
                }
            }

            synchronized void invalidateExactKey(long key) {
                // Region key already contains wid; extract wid from bits 59..63
                int wid = (int) ((key >>> 59) & 0x1FL);
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;
                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    if (meta[idx] != 0L && keys[idx] == key) {
                        meta[idx] = 0L;
                        keys[idx] = 0L;
                        if (players != null) players[idx] = null;
                    }
                }
            }

            synchronized void clear() {
                java.util.Arrays.fill(keys, 0L);
                java.util.Arrays.fill(meta, 0L);
                players = null;
                if (extended != null) {
                    java.util.Arrays.fill(extended, 0);
                }
            }

            synchronized void clearWorld(int targetWid) {
                int masked = targetWid & 0x1F;
                for (int i = 0; i < meta.length; i++) {
                    long m = meta[i];
                    if (m != 0L && ((int) ((m >>> 17) & 0x1FL)) == masked) {
                        meta[i] = 0L;
                        keys[i] = 0L;
                        if (players != null) players[i] = null;
                        if (extended != null) {
                            extended[i] = 0;
                        }
                    }
                }
            }

            private static long packMeta(int sec, int count, int tag, boolean hot) {
                return (((long) (sec & 0x3FFFFFFF)) << 34)
                        | (((long) (count & 0xFFF)) << 22)
                        | (((long) (tag & 0x1FFF)) << 9)
                        | (hot ? (1L << 8) : 0L);
            }
        }
    }

    /**
     * 64-shard fixed-capacity leading-edge player interaction dedup table.
     *
     * <p>Meta layout (64 bits):
     * <ul>
     *   <li>bits 34..63 (30 bits): {@code lastSec}</li>
     *   <li>bits 29..33 ( 5 bits): {@code wid}</li>
     *   <li>bits  9..28 (20 bits): {@code playerHash}</li>
     *   <li>bits  0..8  ( 9 bits): reserved (non-zero sentinel bit 0 = 1)</li>
     * </ul>
     */
    private static final class ShardedPlayerInteractTable {
        private final Shard[] shards = new Shard[SHARD_COUNT];

        ShardedPlayerInteractTable(int slotsPerShard) {
            int setsPerShard = Math.max(1, slotsPerShard / WAYS);
            for (int i = 0; i < SHARD_COUNT; i++) {
                shards[i] = new Shard(setsPerShard);
            }
        }

        boolean checkAndUpdate(int shardIdx, long key, int wid, int playerHash, int nowSec, int cooldownSec) {
            return shards[shardIdx].checkAndUpdate(key, wid, playerHash, nowSec, cooldownSec);
        }

        void clear() {
            for (Shard shard : shards) {
                shard.clear();
            }
        }

        void clearWorld(int wid) {
            for (Shard shard : shards) {
                shard.clearWorld(wid);
            }
        }

        private static final class Shard {
            private final long[] keys;
            private final long[] meta;
            private final int setMask;

            Shard(int setsPerShard) {
                int len = setsPerShard * WAYS;
                this.keys = new long[len];
                this.meta = new long[len];
                this.setMask = setsPerShard - 1;
            }

            synchronized boolean checkAndUpdate(long key, int wid, int playerHash, int nowSec, int cooldownSec) {
                int setIdx = mix64ToInt(key, wid) & setMask;
                int base = setIdx << 2;

                int hitSlot = -1;
                int victimSlot = base;
                int oldestSec = Integer.MAX_VALUE;
                int wMasked = wid & 0x1F;

                for (int w = 0; w < WAYS; w++) {
                    int idx = base + w;
                    long m = meta[idx];
                    if (m == 0L) {
                        if (hitSlot < 0) {
                            victimSlot = idx;
                            oldestSec = -1;
                        }
                        continue;
                    }
                    int slotWid = (int) ((m >>> 29) & 0x1FL);
                    if (keys[idx] == key && slotWid == wMasked) {
                        hitSlot = idx;
                        break;
                    }
                    int slotSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                    if (slotSec < oldestSec) {
                        oldestSec = slotSec;
                        victimSlot = idx;
                    }
                }

                if (hitSlot < 0) {
                    keys[victimSlot] = key;
                    meta[victimSlot] = pack(nowSec, wMasked, playerHash);
                    return true; // Leading edge: first click always logged
                }

                long m = meta[hitSlot];
                int lastSec = (int) ((m >>> 34) & 0x3FFFFFFFL);
                int lastPlayer = (int) ((m >>> 9) & 0xFFFFFL);
                int elapsed = nowSec - lastSec;

                if (lastPlayer != playerHash || elapsed < 0 || elapsed >= cooldownSec) {
                    meta[hitSlot] = pack(nowSec, wMasked, playerHash);
                    return true; // Different player or cooldown expired -> log immediately
                }

                return false; // Same player spamming within cooldown
            }

            synchronized void clear() {
                java.util.Arrays.fill(keys, 0L);
                java.util.Arrays.fill(meta, 0L);
            }

            synchronized void clearWorld(int targetWid) {
                int masked = targetWid & 0x1F;
                for (int i = 0; i < meta.length; i++) {
                    long m = meta[i];
                    if (m != 0L && ((int) ((m >>> 29) & 0x1FL)) == masked) {
                        meta[i] = 0L;
                        keys[i] = 0L;
                    }
                }
            }

            private static long pack(int sec, int wid, int playerHash) {
                return (((long) (sec & 0x3FFFFFFF)) << 34)
                        | (((long) (wid & 0x1F)) << 29)
                        | (((long) (playerHash & 0xFFFFF)) << 9)
                        | 1L;
            }
        }
    }

    /**
     * Lightweight per-Wither cage detector (~160B per tracked Wither, bounded at 4,096 Withers).
     * Detects when a Wither stays within a <=5x5x5 bounding box with >80% coordinate revisits;
     * instantaneously clears caged flag the moment the Wither breaks out of the 5-block span.
     */
    private static final class WitherCageState {
        private static final int WINDOW_SECONDS = 60;
        private static final int MAX_CAGE_SPAN = 5;
        private static final int MIN_SAMPLES = 8;
        private static final int RING_SIZE = 16;

        private final long[] recentCoords = new long[RING_SIZE];
        private int ringCount;
        private int ringCursor;
        private int windowStartSec;
        private int minX, maxX, minY, maxY, minZ, maxZ;
        private int totalBreaks;
        private int revisitBreaks;
        private volatile boolean caged;

        synchronized boolean recordBreak(long packedCoord, int x, int y, int z, int nowSec) {
            if (totalBreaks == 0 || (nowSec - windowStartSec) > WINDOW_SECONDS || nowSec < windowStartSec) {
                resetWindow(packedCoord, x, y, z, nowSec);
                return false;
            }

            int nextMinX = Math.min(minX, x);
            int nextMaxX = Math.max(maxX, x);
            int nextMinY = Math.min(minY, y);
            int nextMaxY = Math.max(maxY, y);
            int nextMinZ = Math.min(minZ, z);
            int nextMaxZ = Math.max(maxZ, z);

            boolean escaped = (nextMaxX - nextMinX) > MAX_CAGE_SPAN
                    || (nextMaxY - nextMinY) > MAX_CAGE_SPAN
                    || (nextMaxZ - nextMinZ) > MAX_CAGE_SPAN;

            if (escaped) {
                // Wither broke out of cage -> immediately disarm cage suppression!
                resetWindow(packedCoord, x, y, z, nowSec);
                return false;
            }

            minX = nextMinX;
            maxX = nextMaxX;
            minY = nextMinY;
            maxY = nextMaxY;
            minZ = nextMinZ;
            maxZ = nextMaxZ;

            boolean revisit = false;
            int limit = Math.min(ringCount, RING_SIZE);
            for (int i = 0; i < limit; i++) {
                if (recentCoords[i] == packedCoord) {
                    revisit = true;
                    break;
                }
            }
            if (!revisit) {
                recentCoords[ringCursor] = packedCoord;
                ringCursor = (ringCursor + 1) & (RING_SIZE - 1);
                if (ringCount < RING_SIZE) {
                    ringCount++;
                }
            }
            else {
                revisitBreaks++;
            }
            totalBreaks++;

            // Revisit ratio > 80% over at least MIN_SAMPLES breaks inside <= 5x5x5 box
            caged = totalBreaks >= MIN_SAMPLES && (revisitBreaks * 100 > totalBreaks * 80);
            return caged;
        }

        private void resetWindow(long packedCoord, int x, int y, int z, int nowSec) {
            this.windowStartSec = nowSec;
            this.minX = x;
            this.maxX = x;
            this.minY = y;
            this.maxY = y;
            this.minZ = z;
            this.maxZ = z;
            this.totalBreaks = 1;
            this.revisitBreaks = 0;
            this.ringCount = 1;
            this.ringCursor = 1;
            this.recentCoords[0] = packedCoord;
            this.caged = false;
        }

        boolean isCaged() {
            return caged;
        }
    }

    private static final class HotspotEntry {
        final String worldName;
        final int x;
        final int y;
        final int z;
        final String actor;
        final String ruleKey;
        final long firstSeenMillis;
        final LongAdder suppressed = new LongAdder();
        volatile long lastSeenMillis;

        HotspotEntry(String worldName, int x, int y, int z, String actor, String ruleKey, long firstSeenMillis) {
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.actor = actor;
            this.ruleKey = ruleKey;
            this.firstSeenMillis = firstSeenMillis;
            this.lastSeenMillis = firstSeenMillis;
        }
    }
}
