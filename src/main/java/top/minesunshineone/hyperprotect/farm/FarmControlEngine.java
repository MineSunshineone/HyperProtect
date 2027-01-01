package top.minesunshineone.hyperprotect.farm;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.ItemStack;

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
    private static final int MAX_WITHER_TRACKERS = 4096;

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

    private volatile FarmControlConfig config;
    private final LongSupplier clockSeconds;

    private final FarmRateTables tables;
    private final FarmHotspots stats;
    private final Cache<UUID, WitherCageState> witherCageStates;

    public FarmControlEngine(FarmControlConfig config) {
        this(config, () -> System.currentTimeMillis() / 1000L);
    }

    public FarmControlEngine(FarmControlConfig config, LongSupplier clockSeconds) {
        this.config = Objects.requireNonNull(config, "config");
        this.clockSeconds = Objects.requireNonNull(clockSeconds, "clockSeconds");

        this.tables = new FarmRateTables(config.getScaleFactor());
        this.stats = new FarmHotspots(clockSeconds);
        this.witherCageStates = Caffeine.newBuilder()
                .maximumSize(MAX_WITHER_TRACKERS)
                .build();
    }

    public static FarmControlEngine active() {
        return RuntimeFarmControl.active().engine();
    }

    public static void setActive(FarmControlEngine engine) {
        RuntimeFarmControl.active().setEngine(engine);
    }

    public static void reload(FarmControlConfig newConfig) {
        RuntimeFarmControl.active().setEngine(new FarmControlEngine(newConfig));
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
        if (isExemptBlockEvent(cfg, ruleId, actor, material, customBlockId)) {
            return Decision.ALLOW;
        }

        RuleConfig rule = cfg.getRule(ruleId);
        if (rule == null || isExcludedByFarmableMaterialGuard(ruleId, rule, material)) {
            return Decision.ALLOW;
        }

        int wid = tables.worldId(worldName);
        if (wid < 0) {
            return Decision.ALLOW;
        }
        int tag = packTag(wid, ruleId.code(), encodeActor(actor));
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);

        if (checkWitherCageAcceleration(ruleId, rule, entityUuid, worldName, x, y, z, nowSec)) {
            return evaluateAcceleratedWitherBreak(cfg, rule, ruleId, actor, worldName, wid, shard, x, y, z, tag, nowSec);
        }
        if (!evaluateScopedBlockRule(rule, ruleId, wid, shard, x, y, z, tag, nowSec)) {
            return Decision.ALLOW;
        }
        stats.recordHotspot(worldName, wid, x, y, z, actor, ruleId);
        if (effectiveObserveOnly(cfg, rule)) {
            return Decision.ALLOW;
        }
        return rule.action() == Action.VALUABLE_ONLY ? Decision.SUPPRESS_VALUABLE_ONLY : Decision.SUPPRESS_DROP;
    }

    private static boolean isExemptBlockEvent(
            FarmControlConfig cfg,
            RuleId ruleId,
            String actor,
            Material material,
            String customBlockId) {
        if (!cfg.isEnabled() || ruleId == null) {
            return true;
        }
        // Iron Law 1: Real players NEVER enter block DROP suppression
        if (cfg.isNeverSuppressPlayers() && !FarmControlConfig.isMachineActor(actor)) {
            return true;
        }
        // Iron Law 2: Protected high-value blocks (including #beds/#doors/CraftEngine IDs) are NEVER suppressed
        return cfg.isProtectedBlock(material, customBlockId);
    }

    private static boolean isExcludedByFarmableMaterialGuard(RuleId ruleId, RuleConfig rule, Material material) {
        if (!rule.farmableMaterialsOnly() || material == null) {
            return false;
        }
        if (ruleId == RuleId.LIQUID_COBBLE_AND_FLUSH) {
            return !isFarmableLiquidMaterial(material);
        }
        if (ruleId == RuleId.WITHER_CAGE) {
            return !isFarmableWitherMaterial(material);
        }
        return false;
    }

    private boolean checkWitherCageAcceleration(RuleId ruleId, RuleConfig rule, UUID entityUuid,
            String worldName, int x, int y, int z, int nowSec) {
        if (ruleId != RuleId.WITHER_CAGE || !rule.enableEntityCageDetector() || entityUuid == null) {
            return false;
        }
        WitherCageState state = witherCageStates.get(entityUuid, ignored -> new WitherCageState());
        return state.recordBreak(worldName, packPointKey(x, y, z), x, y, z, nowSec);
    }

    private Decision evaluateAcceleratedWitherBreak(
            FarmControlConfig cfg,
            RuleConfig rule,
            RuleId ruleId,
            String actor,
            String worldName,
            int wid,
            int shard,
            int x,
            int y,
            int z,
            int tag,
            int nowSec) {
        // Caged Wither breaking farmable blocks inside its 5x5x5 cage: allow first break at a brand-new
        // coordinate even in cage (Iron Law 3), suppress revisits >= 2
        long pointKey = packPointKey(x, y, z);
        int effectiveBurst = Math.min(rule.burstAllow(), 1);
        boolean suppress = tables.points.evaluate(shard, pointKey, tag, nowSec,
                rule.windowSeconds(), effectiveBurst, rule.action() == Action.SAMPLE,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (suppress) {
            stats.recordHotspot(worldName, wid, x, y, z, actor, ruleId);
            return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    private boolean evaluateScopedBlockRule(
            RuleConfig rule,
            RuleId ruleId,
            int wid,
            int shard,
            int x,
            int y,
            int z,
            int tag,
            int nowSec) {
        boolean sampleMode = rule.action() == Action.SAMPLE;
        if (rule.scope() == Scope.REGION_8X8X8) {
            long regionKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
            return tables.regions.evaluate(shard, regionKey, tag, nowSec,
                    rule.windowSeconds(), rule.burstAllow(), sampleMode,
                    rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        }
        long pointKey = packPointKey(x, y, z);
        return tables.points.evaluate(shard, pointKey, tag, nowSec,
                rule.windowSeconds(), rule.burstAllow(), sampleMode,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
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
        int wid = tables.worldId(worldName);
        if (wid < 0) {
            return Decision.ALLOW;
        }
        int actorCode = encodeActor(actor);
        int nowSec = currentRelativeSec();
        int shard = shardIndex(x, z);
        long pointKey = packPointKey(x, y, z);
        int tag = packTag(wid, RuleId.MACHINE_CONTAINER.code(), actorCode);

        boolean hot = tables.points.evaluate(shard, pointKey, tag, nowSec,
                rule.windowSeconds(), rule.burstAllow(), false,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (hot) {
            if (effectiveObserveOnly(cfg, rule)) {
                stats.recordHotspot(worldName, wid, x, y, z, actor, RuleId.MACHINE_CONTAINER);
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
        int wid = tables.worldId(worldName);
        if (wid >= 0) {
            stats.recordHotspot(worldName, wid, x, y, z, actor, RuleId.MACHINE_CONTAINER);
        }
    }

    /**
     * Records a lossless hot-bulk container coalescing batch for {@code /hp farmtop} observability
     * without inflating {@link #totalSuppressedCount()}.
     */
    public void recordContainerCoalescing(String worldName, int x, int y, int z, String actor) {
        int wid = tables.worldId(worldName);
        if (wid >= 0) {
            stats.coalesced(worldName, wid, x, y, z, actor);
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
        MobFarmCategory category = resolveKillableCategory(actor, entityTypeName, protectedEntity);
        if (category == null) {
            return Decision.ALLOW;
        }

        FarmControlConfig cfg = this.config;
        int wid = tables.worldId(worldName);
        int nowSec = currentRelativeSec();
        boolean environmental = isEnvironmentalKill(actor, cause);

        // Explicit per-farm-type hard switch (logging.mob-farms.types.<type>: false)
        // Always takes effect regardless of farm-control.mode (protected entities already returned ALLOW above),
        // but NEVER suppresses manual player killing of environmental-only livestock categories (cows/sheep/pigs/chickens).
        if (!cfg.isMobFarmTypeEnabled(category) && (environmental || !category.isEnvironmentalOnly())) {
            RuleId ruleId = environmental ? RuleId.ENTITY_KILLS_ENVIRONMENTAL : RuleId.MOB_FARM_KILLS;
            return evaluateHardDisabledMobRule(cfg, actor, worldName, wid, x, y, z, nowSec, ruleId, category, null);
        }

        if (environmental) {
            return evaluateActiveMobRule(cfg, actor, worldName, wid, x, y, z, nowSec,
                    RuleId.ENTITY_KILLS_ENVIRONMENTAL, cfg.isEntityKillsEnvironmental(), category, null);
        }
        return evaluateNonEnvironmentalMobKill(cfg, actor, worldName, wid, x, y, z, nowSec, category);
    }

    private static MobFarmCategory resolveKillableCategory(String actor, String entityTypeName, boolean protectedEntity) {
        if (protectedEntity || entityTypeName == null || entityTypeName.isEmpty()) {
            return null;
        }
        if ("#command".equals(actor) || isProtectedEntityTypeName(entityTypeName)) {
            return null;
        }
        return classifyMobFarmCategory(entityTypeName);
    }

    private Decision evaluateNonEnvironmentalMobKill(
            FarmControlConfig cfg,
            String actor,
            String worldName,
            int wid,
            int x,
            int y,
            int z,
            int nowSec,
            MobFarmCategory category) {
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
        return evaluateActiveMobRule(cfg, actor, worldName, wid, x, y, z, nowSec,
                RuleId.MOB_FARM_KILLS, cfg.isMobFarmKills(), category, playerKey);
    }

    private Decision evaluateActiveMobRule(
            FarmControlConfig cfg,
            String actor,
            String worldName,
            int wid,
            int x,
            int y,
            int z,
            int nowSec,
            RuleId ruleId,
            boolean hardEnabled,
            MobFarmCategory category,
            String playerKey) {
        if (!hardEnabled) {
            return evaluateHardDisabledMobRule(cfg, actor, worldName, wid, x, y, z, nowSec, ruleId, category, playerKey);
        }
        RuleConfig rule = cfg.getRule(ruleId);
        if (!cfg.isEnabled() || wid < 0 || rule == null) {
            return Decision.ALLOW;
        }
        if (evaluateMobKillRegion(wid, x, y, z, nowSec, ruleId, rule, category, playerKey)) {
            stats.recordMobFarmHotspot(worldName, wid, x, y, z, actor, ruleId, category);
            return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    private Decision evaluateHardDisabledMobRule(
            FarmControlConfig cfg,
            String actor,
            String worldName,
            int wid,
            int x,
            int y,
            int z,
            int nowSec,
            RuleId ruleId,
            MobFarmCategory category,
            String playerKey) {
        RuleConfig rule = cfg.getRule(ruleId);
        if (wid >= 0 && rule != null) {
            boolean isHotspot = evaluateMobKillRegion(wid, x, y, z, nowSec, ruleId, rule, category, playerKey);
            if (cfg.isEnabled() && isHotspot) {
                stats.recordMobFarmHotspot(worldName, wid, x, y, z, actor, ruleId, category);
            }
        }
        return Decision.SUPPRESS_DROP;
    }

    private boolean evaluateMobKillRegion(
            int wid,
            int x,
            int y,
            int z,
            int nowSec,
            RuleId ruleId,
            RuleConfig rule,
            MobFarmCategory category,
            String playerKey) {
        int shard = shardIndex(x, z);
        long regionKey = packRegionKey(wid, ruleId.code(), x >> 3, y >> 3, z >> 3);
        int tag = packTag(wid, ruleId.code(), category.code());
        return tables.regions.evaluate(shard, regionKey, tag, playerKey, nowSec,
                rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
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

        int wid = tables.worldId(worldName);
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
                stats.recordMobFarmHotspot(worldName, wid, x, y, z, playerName, RuleId.MOB_FARM_DROPS_PICKUP, category);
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
        boolean suppress = tables.regions.evaluate(shard, regionKey, tag, nowSec,
                rule.windowSeconds(), rule.burstAllow(), rule.action() == Action.SAMPLE,
                rule.sampleIntervalSeconds(), rule.cooldownSeconds());
        if (suppress) {
            stats.recordMobFarmHotspot(worldName, wid, x, y, z, playerName, RuleId.MOB_FARM_DROPS_PICKUP, category);
            return effectiveObserveOnly(cfg, rule) ? Decision.ALLOW : Decision.SUPPRESS_DROP;
        }
        return Decision.ALLOW;
    }

    /**
     * Checks whether the {@code 8x8x8} micro-region containing {@code (worldName, x, y, z)} is currently
     * an active mob-farm kill hotspot (0 allocations, O(1) lookup in {@code regionTable}).
     */
    public boolean isMobFarmRegionHot(String worldName, int x, int y, int z) {
        Integer wid = tables.findWorld(worldName);
        if (wid == null) {
            return false;
        }
        return isMobFarmRegionHotInternal(wid, shardIndex(x, z), x, y, z, currentRelativeSec(), this.config);
    }

    private boolean isMobFarmRegionHotInternal(int wid, int shard, int x, int y, int z, int nowSec, FarmControlConfig cfg) {
        RuleConfig killRule = cfg.getRule(RuleId.MOB_FARM_KILLS);
        if (killRule != null) {
            long killKey = packRegionKey(wid, RuleId.MOB_FARM_KILLS.code(), x >> 3, y >> 3, z >> 3);
            if (tables.regions.isKeyHot(shard, killKey, wid, nowSec, Math.max(killRule.windowSeconds(), killRule.cooldownSeconds()))) {
                return true;
            }
        }
        RuleConfig envRule = cfg.getRule(RuleId.ENTITY_KILLS_ENVIRONMENTAL);
        if (envRule != null) {
            long envKey = packRegionKey(wid, RuleId.ENTITY_KILLS_ENVIRONMENTAL.code(), x >> 3, y >> 3, z >> 3);
            if (tables.regions.isKeyHot(shard, envKey, wid, nowSec, Math.max(envRule.windowSeconds(), envRule.cooldownSeconds()))) {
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
        Integer wid = tables.findWorld(worldName);
        if (wid == null) {
            return; // No farm has registered this world yet.
        }
        int shard = shardIndex(x, z);
        long pointKey = packPointKey(x, y, z);
        tables.points.invalidateCoordinate(shard, pointKey, wid);
        // Also clear dispenser-bonemeal 8x8x8 region slot covering this coordinate
        long regionKey = packRegionKey(wid, RuleId.DISPENSER_BONEMEAL.code(), x >> 3, y >> 3, z >> 3);
        tables.regions.invalidateExactKey(shard, regionKey);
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
        int wid = tables.worldId(worldName);
        if (wid < 0) {
            return true;
        }
        int shard = shardIndex(x, z);
        long key = packPointKey(x, y, z);
        int playerHash = hashPlayer(playerName);
        int nowSec = currentRelativeSec();
        return tables.interactions.checkAndUpdate(shard, key, wid, playerHash, nowSec, Math.max(1, cooldownSeconds));
    }

    public boolean shouldLogPlayerEntityInteraction(String worldName, UUID entityUuid, String playerName) {
        FarmControlConfig cfg = this.config;
        if (!cfg.isEnabled() || !cfg.isPlayerInteractionDedupEnabled() || entityUuid == null || playerName == null || playerName.isEmpty()) {
            return true;
        }
        int wid = tables.worldId(worldName);
        if (wid < 0) {
            return true;
        }
        long key = entityUuid.getMostSignificantBits() ^ Long.rotateLeft(entityUuid.getLeastSignificantBits(), 17);
        int shard = (int) ((key ^ (key >>> 32)) & (SHARD_COUNT - 1));
        int playerHash = hashPlayer(playerName);
        int nowSec = currentRelativeSec();
        return tables.interactions.checkAndUpdate(shard, key, wid, playerHash, nowSec, cfg.getPlayerEntityCooldownSeconds());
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
        return stats.totalSuppressedCount();
    }

    public long totalCoalescedCount() {
        return stats.totalCoalescedCount();
    }

    public int trackedHotspotCount() {
        return stats.trackedHotspotCount();
    }

    public List<HotspotSnapshot> getTopHotspots(int limit) {
        return stats.getTopHotspots(limit);
    }

    public void resetStats() {
        stats.resetStats();
    }

    public void resetAll() {
        tables.clear();
        witherCageStates.invalidateAll();
        stats.resetStats();
    }

    public long estimatedTableBytes() {
        return tables.estimatedBytes();
    }

    public int pointTableTotalSlots() {
        return tables.points.totalSlots();
    }

    public int regionTableTotalSlots() {
        return tables.regions.totalSlots();
    }

    public void onWorldUnload(String worldName) {
        if (worldName == null || worldName.isEmpty()) return;
        witherCageStates.asMap().values().removeIf(state -> state.inWorld(worldName));
        tables.unload(worldName);
        stats.unload(worldName);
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
}
