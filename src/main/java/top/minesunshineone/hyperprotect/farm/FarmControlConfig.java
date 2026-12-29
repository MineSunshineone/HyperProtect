package top.minesunshineone.hyperprotect.farm;

import java.io.File;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.WindowSetting;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.MobFarmCategory;
import net.coreprotect.model.BlockGroup;

/**
 * Layered configuration model for fine-grained machine logging switches,
 * zero-false-positive guardrails, hotspot governance rules, container coalescing,
 * and heap-proportional memory scaling.
 */
public final class FarmControlConfig {

    public enum Mode {
        /** Hotspot detection and /hp farmtop visibility only; never drops or samples any logs. */
        OBSERVE,
        /** Active throttling/sampling/VALUABLE_ONLY suppression once burst thresholds are exceeded. */
        ENFORCE;

        public static Mode parse(String value, Mode fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "observe", "monitor", "dry-run", "dryrun", "audit" -> OBSERVE;
                case "enforce", "limit", "throttle", "active" -> ENFORCE;
                default -> fallback;
            };
        }

        /**
         * Parses an optional per-rule mode override ({@code inherit} returns {@code null}).
         */
        public static Mode parseOverride(String value, Mode fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            if ("inherit".equals(normalized) || "default".equals(normalized) || "global".equals(normalized)) {
                return null;
            }
            return parse(normalized, fallback);
        }
    }

    public enum Scope {
        POINT,
        REGION_8X8X8
    }

    public enum Action {
        DROP,
        SAMPLE,
        VALUABLE_ONLY,
        COALESCE
    }

    public enum RuleId {
        DISPENSER_BONEMEAL(0, "dispenser-bonemeal"),
        DISPENSER_LIQUID(1, "dispenser-liquid"),
        WITHER_CAGE(2, "wither-cage"),
        LIQUID_COBBLE_AND_FLUSH(3, "liquid-cobble-and-flush"),
        PISTON_FARM(4, "piston-farm"),
        MOB_FARMING(5, "mob-farming"),
        MACHINE_CONTAINER(6, "machine-container"),
        ENTITY_KILLS_ENVIRONMENTAL(7, "entity-kills-environmental"),
        MOB_FARM_KILLS(8, "mob-farm-kills"),
        MOB_FARM_DROPS_PICKUP(9, "mob-farm-drops-pickup");

        private final int code;
        private final String configKey;

        RuleId(int code, String configKey) {
            this.code = code;
            this.configKey = configKey;
        }

        public int code() {
            return code;
        }

        public String configKey() {
            return configKey;
        }
    }

    public record RuleConfig(
            Scope scope,
            int windowSeconds,
            int burstAllow,
            Action action,
            int sampleIntervalSeconds,
            int cooldownSeconds,
            boolean enableEntityCageDetector,
            boolean farmableMaterialsOnly,
            Mode modeOverride) {

        public RuleConfig {
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(action, "action");
            windowSeconds = Math.max(1, windowSeconds);
            burstAllow = Math.max(1, burstAllow);
            sampleIntervalSeconds = Math.max(1, sampleIntervalSeconds);
            cooldownSeconds = Math.max(1, cooldownSeconds);
        }

        public RuleConfig(
                Scope scope,
                int windowSeconds,
                int burstAllow,
                Action action,
                int sampleIntervalSeconds,
                int cooldownSeconds,
                boolean enableEntityCageDetector,
                boolean farmableMaterialsOnly) {
            this(scope, windowSeconds, burstAllow, action, sampleIntervalSeconds, cooldownSeconds,
                    enableEntityCageDetector, farmableMaterialsOnly, null);
        }

        public RuleConfig withModeOverride(Mode modeOverride) {
            return new RuleConfig(scope, windowSeconds, burstAllow, action, sampleIntervalSeconds,
                    cooldownSeconds, enableEntityCageDetector, farmableMaterialsOnly, modeOverride);
        }

        public Mode resolveMode(Mode globalMode) {
            if (modeOverride != null) {
                return modeOverride;
            }
            return globalMode == null ? Mode.OBSERVE : globalMode;
        }
    }

    private static volatile FarmControlConfig ACTIVE = defaults();

    // Layer 1: Fine-grained machine & entity logging switches
    private final boolean hopperContainerTransfer;
    private final boolean hopperPickup;
    private final boolean hopperPickupKeepPlayerDrops;
    private final boolean hopperPickupKeepValuableMeta;
    private final boolean dispenserContainer;
    private final boolean dispenserBlockPlace;
    private final boolean dispenserBonemeal;
    private final boolean dispenserLiquid;
    private final boolean dispenserShear;
    private final boolean copperGolemTransactions;
    private final boolean crafterTransactions;
    private final boolean furnaceTransactions;
    private final boolean cobbleGenerator;
    private final boolean frostWalker;
    private final boolean spongeAbsorb;
    private final boolean cauldronChange;
    private final boolean cauldronNaturalChange;
    private final boolean playerBlockModify;
    private final boolean bucketEntity;
    private final boolean indirectPlayerAttribution;
    private final boolean explosionPlayerAttribution;
    private final int liquidTrackingMaxAgeSeconds;
    private final int fireTrackingMaxAgeSeconds;

    // Entity-change fine-grained switches
    private final boolean witherBlockChange;
    private final boolean enderdragonBlockChange;
    private final boolean endermanBlockChange;
    private final boolean villagerFarming;
    private final boolean sheepGrazing;
    private final boolean foxBerries;
    private final boolean snowmanSnow;
    private final boolean ravagerZombieSilverfish;
    private final boolean boatLilyPad;

    // Mob-farm fine-grained switches (logging.mob-farms.*)
    private final boolean entityKillsEnvironmental;
    private final boolean vehicleDestroyEnvironmental;
    private final boolean mobFarmKills;
    private final boolean mobFarmSpawns;
    private final boolean mobFarmDropsPickup;
    private final boolean protectEquippedMobs;
    private final boolean throttlePlayerAfkKills;
    private final Map<MobFarmCategory, Boolean> mobFarmTypes;
    private final Set<Material> mobFarmBulkDropMaterials;

    // Farm-control engine & guardrails
    private final boolean enabled;
    private final Mode mode;
    private final boolean neverSuppressPlayers;
    private final boolean protectContainers;
    private final boolean protectSigns;
    private final boolean protectBeds;
    private final boolean protectDoors;
    private final Set<Material> neverSuppressBlocks;
    private final Set<String> neverSuppressCustomBlocks;
    private final boolean keepItemMetaValuable;
    private final boolean protectShulkerBoxes;
    private final boolean protectBundles;
    private final boolean protectNetheriteGear;
    private final boolean protectDiamondGear;
    private final boolean protectSmithingTemplates;
    private final boolean protectHeads;
    private final boolean protectMusicDiscs;
    private final Set<Material> valuableItemMaterials;
    private final Set<String> valuableCustomItems;

    // Container coalescing
    private final boolean containerCoalescingEnabled;
    private final int containerCoalescingWindowSeconds;
    private final int containerCoalescingMaxStackPerBatch;
    private final int containerCoalescingMaxActiveContainers;
    private final int containerCoalescingHotSummaryMaxAmount;

    // Rules
    private final Map<RuleId, RuleConfig> rules;

    // Player interaction leading-edge dedup
    private final boolean playerInteractionDedupEnabled;
    private final int playerContainerCooldownSeconds;
    private final int playerRedstoneDoorCooldownSeconds;
    private final int playerEntityCooldownSeconds;

    // Heap-proportional scaling
    private final String farmControlScaleSpec;
    private final double scaleFactor;

    private FarmControlConfig(Builder b) {
        this.hopperContainerTransfer = b.hopperContainerTransfer;
        this.hopperPickup = b.hopperPickup;
        this.hopperPickupKeepPlayerDrops = b.hopperPickupKeepPlayerDrops;
        this.hopperPickupKeepValuableMeta = b.hopperPickupKeepValuableMeta;
        this.dispenserContainer = b.dispenserContainer;
        this.dispenserBlockPlace = b.dispenserBlockPlace;
        this.dispenserBonemeal = b.dispenserBonemeal;
        this.dispenserLiquid = b.dispenserLiquid;
        this.dispenserShear = b.dispenserShear;
        this.copperGolemTransactions = b.copperGolemTransactions;
        this.crafterTransactions = b.crafterTransactions;
        this.furnaceTransactions = b.furnaceTransactions;
        this.cobbleGenerator = b.cobbleGenerator;
        this.frostWalker = b.frostWalker;
        this.spongeAbsorb = b.spongeAbsorb;
        this.cauldronChange = b.cauldronChange;
        this.cauldronNaturalChange = b.cauldronNaturalChange;
        this.playerBlockModify = b.playerBlockModify;
        this.bucketEntity = b.bucketEntity;
        this.indirectPlayerAttribution = b.indirectPlayerAttribution;
        this.explosionPlayerAttribution = b.explosionPlayerAttribution;
        this.liquidTrackingMaxAgeSeconds = Math.max(5, b.liquidTrackingMaxAgeSeconds);
        this.fireTrackingMaxAgeSeconds = Math.max(5, b.fireTrackingMaxAgeSeconds);

        this.witherBlockChange = b.witherBlockChange;
        this.enderdragonBlockChange = b.enderdragonBlockChange;
        this.endermanBlockChange = b.endermanBlockChange;
        this.villagerFarming = b.villagerFarming;
        this.sheepGrazing = b.sheepGrazing;
        this.foxBerries = b.foxBerries;
        this.snowmanSnow = b.snowmanSnow;
        this.ravagerZombieSilverfish = b.ravagerZombieSilverfish;
        this.boatLilyPad = b.boatLilyPad;

        this.entityKillsEnvironmental = b.entityKillsEnvironmental;
        this.vehicleDestroyEnvironmental = b.vehicleDestroyEnvironmental;
        this.mobFarmKills = b.mobFarmKills;
        this.mobFarmSpawns = b.mobFarmSpawns;
        this.mobFarmDropsPickup = b.mobFarmDropsPickup;
        this.protectEquippedMobs = b.protectEquippedMobs;
        this.throttlePlayerAfkKills = b.throttlePlayerAfkKills;
        EnumMap<MobFarmCategory, Boolean> typesCopy = new EnumMap<>(MobFarmCategory.class);
        for (MobFarmCategory c : MobFarmCategory.values()) {
            typesCopy.put(c, b.mobFarmTypes.getOrDefault(c, Boolean.TRUE));
        }
        this.mobFarmTypes = Collections.unmodifiableMap(typesCopy);
        this.mobFarmBulkDropMaterials = Collections.unmodifiableSet(EnumSet.copyOf(b.mobFarmBulkDropMaterials));

        this.enabled = b.enabled;
        this.mode = b.mode == null ? Mode.OBSERVE : b.mode;
        this.neverSuppressPlayers = b.neverSuppressPlayers;
        this.protectContainers = b.protectContainers;
        this.protectSigns = b.protectSigns;
        this.protectBeds = b.protectBeds;
        this.protectDoors = b.protectDoors;
        this.neverSuppressBlocks = Collections.unmodifiableSet(EnumSet.copyOf(b.neverSuppressBlocks));
        this.neverSuppressCustomBlocks = Collections.unmodifiableSet(new LinkedHashSet<>(b.neverSuppressCustomBlocks));
        this.keepItemMetaValuable = b.keepItemMetaValuable;
        this.protectShulkerBoxes = b.protectShulkerBoxes;
        this.protectBundles = b.protectBundles;
        this.protectNetheriteGear = b.protectNetheriteGear;
        this.protectDiamondGear = b.protectDiamondGear;
        this.protectSmithingTemplates = b.protectSmithingTemplates;
        this.protectHeads = b.protectHeads;
        this.protectMusicDiscs = b.protectMusicDiscs;
        this.valuableItemMaterials = Collections.unmodifiableSet(EnumSet.copyOf(b.valuableItemMaterials));
        this.valuableCustomItems = Collections.unmodifiableSet(new LinkedHashSet<>(b.valuableCustomItems));

        this.farmControlScaleSpec = b.farmControlScaleSpec;
        this.scaleFactor = resolveScaleFactor(b.farmControlScaleSpec, Runtime.getRuntime().maxMemory());

        this.containerCoalescingEnabled = b.containerCoalescingEnabled;
        this.containerCoalescingWindowSeconds = Math.max(0, b.containerCoalescingWindowSeconds);
        this.containerCoalescingMaxStackPerBatch = Math.max(64, b.containerCoalescingMaxStackPerBatch);
        this.containerCoalescingMaxActiveContainers = clampInt(
                (int) Math.round(b.containerCoalescingMaxActiveContainers * this.scaleFactor), 1024, 65536);
        this.containerCoalescingHotSummaryMaxAmount = clampInt(b.containerCoalescingHotSummaryMaxAmount, 64, 1_000_000);

        EnumMap<RuleId, RuleConfig> copy = new EnumMap<>(RuleId.class);
        copy.putAll(b.rules);
        this.rules = Collections.unmodifiableMap(copy);

        this.playerInteractionDedupEnabled = b.playerInteractionDedupEnabled;
        this.playerContainerCooldownSeconds = Math.max(1, b.playerContainerCooldownSeconds);
        this.playerRedstoneDoorCooldownSeconds = Math.max(1, b.playerRedstoneDoorCooldownSeconds);
        this.playerEntityCooldownSeconds = Math.max(1, b.playerEntityCooldownSeconds);
    }

    public static FarmControlConfig active() {
        return ACTIVE;
    }

    public static void setActive(FarmControlConfig config) {
        ACTIVE = Objects.requireNonNull(config, "config");
    }

    public static FarmControlConfig defaults() {
        return new Builder().build();
    }

    public static FarmControlConfig loadFromFile(File file) {
        if (file == null || !file.isFile()) {
            return defaults();
        }
        return fromYaml(YamlConfiguration.loadConfiguration(file));
    }

    public static FarmControlConfig fromYaml(ConfigurationSection root) {
        if (root == null) {
            return defaults();
        }
        Builder b = new Builder();

        ConfigurationSection logging = root.getConfigurationSection("logging");
        if (logging != null) {
            b.hopperContainerTransfer = logging.getBoolean("hopper-container-transfer", b.hopperContainerTransfer);
            b.hopperPickup = logging.getBoolean("hopper-pickup", b.hopperPickup);
            b.hopperPickupKeepPlayerDrops = logging.getBoolean("hopper-pickup-keep-player-drops", b.hopperPickupKeepPlayerDrops);
            b.hopperPickupKeepValuableMeta = logging.getBoolean("hopper-pickup-keep-valuable-meta", b.hopperPickupKeepValuableMeta);
            b.dispenserContainer = logging.getBoolean("dispenser-container", b.dispenserContainer);
            b.dispenserBlockPlace = logging.getBoolean("dispenser-block-place", b.dispenserBlockPlace);
            b.dispenserBonemeal = logging.getBoolean("dispenser-bonemeal", b.dispenserBonemeal);
            b.dispenserLiquid = logging.getBoolean("dispenser-liquid", b.dispenserLiquid);
            b.dispenserShear = logging.getBoolean("dispenser-shear", b.dispenserShear);
            b.copperGolemTransactions = logging.getBoolean("copper-golem-transactions", b.copperGolemTransactions);
            b.crafterTransactions = logging.getBoolean("crafter-transactions", b.crafterTransactions);
            b.furnaceTransactions = logging.getBoolean("furnace-transactions", b.furnaceTransactions);
            b.cobbleGenerator = logging.getBoolean("cobble-generator", b.cobbleGenerator);
            b.frostWalker = logging.getBoolean("frost-walker", b.frostWalker);
            b.spongeAbsorb = logging.getBoolean("sponge-absorb", b.spongeAbsorb);
            b.cauldronChange = logging.getBoolean("cauldron-change", b.cauldronChange);
            b.cauldronNaturalChange = logging.getBoolean("cauldron-natural-change", b.cauldronNaturalChange);
            b.playerBlockModify = logging.getBoolean("player-block-modify", b.playerBlockModify);
            b.bucketEntity = logging.getBoolean("bucket-entity", b.bucketEntity);
            b.indirectPlayerAttribution = logging.getBoolean("indirect-player-attribution", b.indirectPlayerAttribution);
            b.explosionPlayerAttribution = logging.getBoolean("explosion-player-attribution", b.explosionPlayerAttribution);
            b.liquidTrackingMaxAgeSeconds = logging.getInt("liquid-tracking-max-age-seconds", b.liquidTrackingMaxAgeSeconds);
            b.fireTrackingMaxAgeSeconds = logging.getInt("fire-tracking-max-age-seconds", b.fireTrackingMaxAgeSeconds);
            if (logging.contains("vehicle-destroy-environmental")) {
                b.vehicleDestroyEnvironmental = logging.getBoolean("vehicle-destroy-environmental", b.vehicleDestroyEnvironmental);
            }

            ConfigurationSection entityChange = logging.getConfigurationSection("entity-change");
            if (entityChange != null) {
                b.witherBlockChange = entityChange.getBoolean("wither-block-change", b.witherBlockChange);
                b.enderdragonBlockChange = entityChange.getBoolean("enderdragon", b.enderdragonBlockChange);
                b.endermanBlockChange = entityChange.getBoolean("enderman", b.endermanBlockChange);
                b.villagerFarming = entityChange.getBoolean("villager-farming", b.villagerFarming);
                b.sheepGrazing = entityChange.getBoolean("sheep-grazing", b.sheepGrazing);
                b.foxBerries = entityChange.getBoolean("fox-berries", b.foxBerries);
                b.snowmanSnow = entityChange.getBoolean("snowman-snow", b.snowmanSnow);
                b.ravagerZombieSilverfish = entityChange.getBoolean("ravager-zombie-silverfish", b.ravagerZombieSilverfish);
                b.boatLilyPad = entityChange.getBoolean("boat-lily-pad", b.boatLilyPad);
            }

            ConfigurationSection mobFarms = logging.getConfigurationSection("mob-farms");
            if (mobFarms != null) {
                b.entityKillsEnvironmental = mobFarms.getBoolean("entity-kills-environmental", b.entityKillsEnvironmental);
                if (mobFarms.contains("vehicle-destroy-environmental")) {
                    b.vehicleDestroyEnvironmental = mobFarms.getBoolean("vehicle-destroy-environmental", b.vehicleDestroyEnvironmental);
                }
                b.mobFarmKills = mobFarms.getBoolean("mob-farm-kills", b.mobFarmKills);
                b.mobFarmSpawns = mobFarms.getBoolean("mob-farm-spawns", b.mobFarmSpawns);
                b.mobFarmDropsPickup = mobFarms.getBoolean("mob-farm-drops-pickup", b.mobFarmDropsPickup);
                b.protectEquippedMobs = mobFarms.getBoolean("protect-equipped-mobs", b.protectEquippedMobs);
                b.throttlePlayerAfkKills = mobFarms.getBoolean("throttle-player-afk-kills", b.throttlePlayerAfkKills);
                ConfigurationSection typesSec = mobFarms.getConfigurationSection("types");
                if (typesSec != null) {
                    for (String rawKey : typesSec.getKeys(false)) {
                        MobFarmCategory cat = MobFarmCategory.fromConfigKey(rawKey);
                        if (cat != null) {
                            b.mobFarmTypes.put(cat, typesSec.getBoolean(rawKey, true));
                        }
                    }
                }
                if (mobFarms.isList("bulk-drop-materials")) {
                    b.mobFarmBulkDropMaterials.clear();
                    for (String name : mobFarms.getStringList("bulk-drop-materials")) {
                        Material mat = parseMaterial(name);
                        if (mat != null) {
                            b.mobFarmBulkDropMaterials.add(mat);
                        }
                    }
                }
            }
        }

        ConfigurationSection memory = root.getConfigurationSection("memory");
        if (memory != null) {
            String rawTracker = null;
            if (memory.contains("farm-tracker")) {
                rawTracker = String.valueOf(memory.get("farm-tracker", "auto")).trim();
            }
            else if (memory.contains("farm-control-scale")) {
                rawTracker = String.valueOf(memory.get("farm-control-scale", "auto")).trim();
            }
            if (rawTracker != null && !rawTracker.isEmpty() && !"auto".equalsIgnoreCase(rawTracker)) {
                b.farmControlScaleSpec = rawTracker;
            }
            else if (memory.contains("profile")) {
                String profileSpec = String.valueOf(memory.get("profile", "auto")).trim().toLowerCase(Locale.ROOT);
                if (!profileSpec.isEmpty() && !"auto".equals(profileSpec)) {
                    b.farmControlScaleSpec = profileSpec;
                }
            }
        }

        ConfigurationSection fc = root.getConfigurationSection("farm-control");
        if (fc != null) {
            b.enabled = fc.getBoolean("enabled", b.enabled);
            b.mode = Mode.parse(fc.getString("mode"), b.mode);
            b.neverSuppressPlayers = fc.getBoolean("never-suppress-players", b.neverSuppressPlayers);
            if (fc.contains("scale")) {
                b.farmControlScaleSpec = String.valueOf(fc.get("scale", b.farmControlScaleSpec));
            }
            if (fc.isList("never-suppress-blocks")) {
                List<String> list = fc.getStringList("never-suppress-blocks");
                b.neverSuppressBlocks.clear();
                b.neverSuppressCustomBlocks.clear();
                b.protectContainers = false;
                b.protectSigns = false;
                b.protectBeds = false;
                b.protectDoors = false;
                for (String entry : list) {
                    if (entry == null) {
                        continue;
                    }
                    String trimmed = entry.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    if ("#containers".equalsIgnoreCase(trimmed)) {
                        b.protectContainers = true;
                    }
                    else if ("#signs".equalsIgnoreCase(trimmed)) {
                        b.protectSigns = true;
                    }
                    else if ("#beds".equalsIgnoreCase(trimmed) || "#bed".equalsIgnoreCase(trimmed)) {
                        b.protectBeds = true;
                    }
                    else if ("#doors".equalsIgnoreCase(trimmed) || "#door".equalsIgnoreCase(trimmed)) {
                        b.protectDoors = true;
                    }
                    else if (trimmed.contains(":")) {
                        String normalized = normalizeCustomBlockId(trimmed);
                        if (normalized != null) {
                            if (normalized.startsWith("minecraft:")) {
                                Material mat = parseMaterial(normalized.substring("minecraft:".length()));
                                if (mat != null) {
                                    b.neverSuppressBlocks.add(mat);
                                }
                            }
                            else {
                                b.neverSuppressCustomBlocks.add(normalized);
                            }
                        }
                    }
                    else {
                        Material mat = parseMaterial(trimmed);
                        if (mat != null) {
                            b.neverSuppressBlocks.add(mat);
                        }
                    }
                }
            }

            ConfigurationSection valuable = fc.getConfigurationSection("never-suppress-valuable-items");
            if (valuable != null) {
                b.keepItemMetaValuable = valuable.getBoolean("keep-item-meta", b.keepItemMetaValuable);
                if (valuable.isList("materials")) {
                    b.valuableItemMaterials.clear();
                    b.valuableCustomItems.clear();
                    b.protectShulkerBoxes = false;
                    b.protectBundles = false;
                    b.protectNetheriteGear = false;
                    b.protectDiamondGear = false;
                    b.protectSmithingTemplates = false;
                    b.protectHeads = false;
                    b.protectMusicDiscs = false;
                    for (String raw : valuable.getStringList("materials")) {
                        if (raw == null) {
                            continue;
                        }
                        String trimmed = raw.trim();
                        if (trimmed.isEmpty()) {
                            continue;
                        }
                        if ("#shulker_boxes".equalsIgnoreCase(trimmed) || "#shulker_box".equalsIgnoreCase(trimmed)) {
                            b.protectShulkerBoxes = true;
                        }
                        else if ("#bundles".equalsIgnoreCase(trimmed) || "#bundle".equalsIgnoreCase(trimmed)) {
                            b.protectBundles = true;
                        }
                        else if ("#netherite_gear".equalsIgnoreCase(trimmed)) {
                            b.protectNetheriteGear = true;
                        }
                        else if ("#diamond_gear".equalsIgnoreCase(trimmed)) {
                            b.protectDiamondGear = true;
                        }
                        else if ("#smithing_templates".equalsIgnoreCase(trimmed)) {
                            b.protectSmithingTemplates = true;
                        }
                        else if ("#heads".equalsIgnoreCase(trimmed) || "#skulls".equalsIgnoreCase(trimmed)) {
                            b.protectHeads = true;
                        }
                        else if ("#music_discs".equalsIgnoreCase(trimmed)) {
                            b.protectMusicDiscs = true;
                        }
                        else if (trimmed.contains(":")) {
                            String normalized = normalizeCustomBlockId(trimmed);
                            if (normalized != null) {
                                if (normalized.startsWith("minecraft:")) {
                                    Material mat = parseMaterial(normalized.substring("minecraft:".length()));
                                    if (mat != null) {
                                        b.valuableItemMaterials.add(mat);
                                    }
                                }
                                else {
                                    b.valuableCustomItems.add(normalized);
                                }
                            }
                        }
                        else {
                            Material mat = parseMaterial(trimmed);
                            if (mat != null) {
                                b.valuableItemMaterials.add(mat);
                            }
                        }
                    }
                }
            }

            ConfigurationSection coalescing = fc.getConfigurationSection("container-coalescing");
            if (coalescing != null) {
                b.containerCoalescingEnabled = coalescing.getBoolean("enabled", b.containerCoalescingEnabled);
                b.containerCoalescingWindowSeconds = WindowSetting.parse("farm-control.container-coalescing.window-seconds",
                        coalescing.getString("window-seconds", "auto"), 1, 86400);
                b.containerCoalescingMaxStackPerBatch = coalescing.getInt("max-stack-per-batch", b.containerCoalescingMaxStackPerBatch);
                b.containerCoalescingMaxActiveContainers = coalescing.getInt("max-active-containers", b.containerCoalescingMaxActiveContainers);
                b.containerCoalescingHotSummaryMaxAmount = coalescing.getInt("hot-summary-max-amount", b.containerCoalescingHotSummaryMaxAmount);
            }

            ConfigurationSection rulesSec = fc.getConfigurationSection("rules");
            if (rulesSec != null) {
                for (RuleId id : RuleId.values()) {
                    ConfigurationSection rs = rulesSec.getConfigurationSection(id.configKey());
                    if (rs != null) {
                        RuleConfig def = b.rules.get(id);
                        Scope scope = parseScope(rs.getString("scope"), def.scope());
                        Action action = parseAction(rs.getString("action"), def.action());
                        Mode modeOverride = Mode.parseOverride(rs.getString("mode"), def.modeOverride());
                        b.rules.put(id, new RuleConfig(
                                scope,
                                rs.getInt("window-seconds", def.windowSeconds()),
                                rs.getInt("burst-allow", def.burstAllow()),
                                action,
                                rs.getInt("sample-interval-seconds", def.sampleIntervalSeconds()),
                                rs.getInt("cooldown-seconds", def.cooldownSeconds()),
                                rs.getBoolean("enable-entity-cage-detector", def.enableEntityCageDetector()),
                                rs.getBoolean("farmable-materials-only", def.farmableMaterialsOnly()),
                                modeOverride));
                    }
                }
            }

            ConfigurationSection dedup = fc.getConfigurationSection("player-interaction-dedup");
            if (dedup != null) {
                b.playerInteractionDedupEnabled = dedup.getBoolean("enabled", b.playerInteractionDedupEnabled);
                b.playerContainerCooldownSeconds = dedup.getInt("container-cooldown-seconds", b.playerContainerCooldownSeconds);
                b.playerRedstoneDoorCooldownSeconds = dedup.getInt("redstone-door-cooldown-seconds", b.playerRedstoneDoorCooldownSeconds);
                b.playerEntityCooldownSeconds = dedup.getInt("entity-cooldown-seconds", b.playerEntityCooldownSeconds);
            }
        }

        return b.build();
    }

    public static double resolveScaleFactor(String spec, long maxHeapBytes) {
        if (spec != null) {
            String trimmed = spec.trim().toLowerCase(Locale.ROOT);
            switch (trimmed) {
                case "low":
                case "small":
                    return 0.5;
                case "balanced":
                case "medium":
                    return 1.0;
                case "high":
                case "large":
                    return 2.0;
                case "xlarge":
                    return 4.0;
                case "auto":
                case "":
                    break;
                default:
                    try {
                        double parsed = Double.parseDouble(trimmed);
                        if (Double.isFinite(parsed)) {
                            return Math.max(0.25, Math.min(4.0, parsed));
                        }
                    }
                    catch (NumberFormatException ignored) {
                    }
                    break;
            }
        }
        // Proportional to JVM max heap: 8 GiB -> 1.0x, 2 GiB -> 0.5x, 32+ GiB -> 2.0x, 128+ GiB -> 4.0x
        long heapMb = Math.max(256L, maxHeapBytes / (1024L * 1024L));
        if (heapMb <= 2048L) {
            return 0.25;
        }
        if (heapMb <= 6144L) {
            return 0.5;
        }
        if (heapMb <= 16384L) {
            return 1.0;
        }
        if (heapMb <= 65536L) {
            return 2.0;
        }
        return 4.0;
    }

    public boolean isProtectedBlock(Material material) {
        return isProtectedBlock(material, null);
    }

    public boolean isProtectedBlock(Material material, String customBlockId) {
        if (customBlockId != null && !customBlockId.isEmpty() && !neverSuppressCustomBlocks.isEmpty()) {
            String normalized = normalizeCustomBlockId(customBlockId);
            if (normalized != null && neverSuppressCustomBlocks.contains(normalized)) {
                return true;
            }
        }
        if (material == null) {
            return false;
        }
        if (neverSuppressBlocks.contains(material)) {
            return true;
        }
        if (protectContainers && isContainerMaterial(material)) {
            return true;
        }
        if (protectSigns && isSignMaterial(material)) {
            return true;
        }
        if (protectBeds && isBedMaterial(material)) {
            return true;
        }
        if (protectDoors && isDoorMaterial(material)) {
            return true;
        }
        return false;
    }

    public boolean isValuableItem(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) {
            return false;
        }
        String customItemId = safeCustomItemId(item);
        if (customItemId != null) {
            if (keepItemMetaValuable || valuableCustomItems.contains(customItemId)) {
                return true;
            }
        }
        Material type = item.getType();
        if (isValuableItemMaterial(type)) {
            return true;
        }
        if (keepItemMetaValuable && safeHasItemMeta(item)) {
            return true;
        }
        return false;
    }

    public boolean isValuableItemMaterial(Material type) {
        if (type == null || type == Material.AIR) {
            return false;
        }
        if (valuableItemMaterials.contains(type)) {
            return true;
        }
        if (protectShulkerBoxes && isShulkerBox(type)) {
            return true;
        }
        if (protectBundles && isBundle(type)) {
            return true;
        }
        String name = type.name();
        if (protectNetheriteGear && isNetheriteGearName(name)) {
            return true;
        }
        if (protectDiamondGear && isDiamondGearName(name)) {
            return true;
        }
        if (protectSmithingTemplates && name.endsWith("_SMITHING_TEMPLATE")) {
            return true;
        }
        if (protectHeads && (name.endsWith("_HEAD") || name.endsWith("_SKULL"))) {
            return true;
        }
        if (protectMusicDiscs && name.startsWith("MUSIC_DISC_")) {
            return true;
        }
        return false;
    }

    private static boolean isNetheriteGearName(String name) {
        return name.startsWith("NETHERITE_") && !name.equals("NETHERITE_INGOT")
                && !name.equals("NETHERITE_SCRAP") && !name.equals("NETHERITE_BLOCK")
                && !name.endsWith("_SMITHING_TEMPLATE");
    }

    private static boolean isDiamondGearName(String name) {
        return name.startsWith("DIAMOND_") && !name.equals("DIAMOND_BLOCK") && !name.equals("DIAMOND_ORE");
    }

    private static String safeCustomItemId(ItemStack item) {
        try {
            String id = top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge.getCustomItemId(item);
            return id == null ? null : normalizeCustomBlockId(id);
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    public boolean isMobFarmBulkDrop(Material material) {
        if (material == null || material == Material.AIR) {
            return false;
        }
        if (isValuableItemMaterial(material)) {
            return false;
        }
        return mobFarmBulkDropMaterials.contains(material);
    }

    public boolean isEntityChangeAllowed(String actor) {
        if (actor == null || actor.isEmpty() || !actor.startsWith("#")) {
            return true;
        }
        switch (actor) {
            case "#wither":
                return witherBlockChange;
            case "#enderdragon":
                return enderdragonBlockChange;
            case "#enderman":
                return endermanBlockChange;
            case "#villager":
                return villagerFarming;
            case "#sheep":
                return sheepGrazing;
            case "#fox":
                return foxBerries;
            case "#snowman":
                return snowmanSnow;
            case "#ravager":
            case "#zombie":
            case "#vindicator":
            case "#silverfish":
                return ravagerZombieSilverfish;
            case "#boat":
                return boatLilyPad;
            default:
                return true;
        }
    }

    public boolean isContainerActorAllowed(String actor) {
        if (actor == null || !actor.startsWith("#")) {
            return true;
        }
        switch (actor) {
            case "#hopper":
            case "#dropper":
                return hopperContainerTransfer;
            case "#dispenser":
                return dispenserContainer;
            case "#copper_golem":
                return copperGolemTransactions;
            case "#crafter":
                return crafterTransactions;
            case "#furnace":
                return furnaceTransactions;
            default:
                return true;
        }
    }

    public static boolean isMachineActor(String actor) {
        return actor != null && actor.startsWith("#");
    }

    public static boolean isContainerMaterial(Material material) {
        if (material == null) {
            return false;
        }
        if (BlockGroup.CONTAINERS.contains(material)) {
            return true;
        }
        String name = material.name();
        return name.endsWith("SHULKER_BOX") || name.endsWith("_CHEST") || name.equals("CRAFTER") || name.equals("DECORATED_POT") || name.equals("CHISELED_BOOKSHELF");
    }

    public static boolean isSignMaterial(Material material) {
        if (material == null) {
            return false;
        }
        if (BlockGroup.SIGNS.contains(material)) {
            return true;
        }
        String name = material.name();
        return name.endsWith("_SIGN") || name.endsWith("_HANGING_SIGN");
    }

    public static boolean isBedMaterial(Material material) {
        return material != null && material.name().endsWith("_BED");
    }

    public static boolean isDoorMaterial(Material material) {
        if (material == null) {
            return false;
        }
        if (BlockGroup.DOORS.contains(material)) {
            return true;
        }
        return material.name().endsWith("_DOOR");
    }

    public static String normalizeCustomBlockId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int bracket = trimmed.indexOf('[');
        if (bracket > 0) {
            trimmed = trimmed.substring(0, bracket).trim();
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static boolean isShulkerBox(Material material) {
        return material != null && (BlockGroup.SHULKER_BOXES.contains(material) || material.name().endsWith("SHULKER_BOX"));
    }

    public static boolean isBundle(Material material) {
        return material != null && (material == Material.BUNDLE || material.name().endsWith("_BUNDLE"));
    }

    private static boolean safeHasItemMeta(ItemStack item) {
        try {
            return item.hasItemMeta();
        }
        catch (Throwable ignored) {
            return false;
        }
    }

    private static Material parseMaterial(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return Material.getMaterial(name.trim().toUpperCase(Locale.ROOT));
    }

    private static Scope parseScope(String raw, Scope fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Scope.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        }
        catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static Action parseAction(String raw, Action fallback) {
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("MERGE".equals(normalized) || "SUMMARY".equals(normalized)) {
            return Action.COALESCE;
        }
        try {
            return Action.valueOf(normalized);
        }
        catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public boolean isHopperContainerTransfer() {
        return hopperContainerTransfer;
    }

    public boolean isHopperPickup() {
        return hopperPickup;
    }

    public boolean isHopperPickupKeepPlayerDrops() {
        return hopperPickupKeepPlayerDrops;
    }

    public boolean isHopperPickupKeepValuableMeta() {
        return hopperPickupKeepValuableMeta;
    }

    public boolean isDispenserContainer() {
        return dispenserContainer;
    }

    public boolean isDispenserBlockPlace() {
        return dispenserBlockPlace;
    }

    public boolean isDispenserBonemeal() {
        return dispenserBonemeal;
    }

    public boolean isDispenserLiquid() {
        return dispenserLiquid;
    }

    public boolean isCopperGolemTransactions() {
        return copperGolemTransactions;
    }

    public boolean isCrafterTransactions() {
        return crafterTransactions;
    }

    public boolean isFurnaceTransactions() {
        return furnaceTransactions;
    }

    public boolean isCobbleGenerator() {
        return cobbleGenerator;
    }

    public int getLiquidTrackingMaxAgeSeconds() {
        return liquidTrackingMaxAgeSeconds;
    }

    public long getLiquidTrackingMaxAgeMillis() {
        return liquidTrackingMaxAgeSeconds * 1000L;
    }

    public boolean isWitherBlockChange() {
        return witherBlockChange;
    }

    public boolean isEnderdragonBlockChange() {
        return enderdragonBlockChange;
    }

    public boolean isEndermanBlockChange() {
        return endermanBlockChange;
    }

    public boolean isVillagerFarming() {
        return villagerFarming;
    }

    public boolean isSheepGrazing() {
        return sheepGrazing;
    }

    public boolean isFoxBerries() {
        return foxBerries;
    }

    public boolean isSnowmanSnow() {
        return snowmanSnow;
    }

    public boolean isRavagerZombieSilverfish() {
        return ravagerZombieSilverfish;
    }

    public boolean isBoatLilyPad() {
        return boatLilyPad;
    }

    public boolean isDispenserShear() {
        return dispenserShear;
    }

    public boolean isFrostWalker() {
        return frostWalker;
    }

    public boolean isSpongeAbsorb() {
        return spongeAbsorb;
    }

    public boolean isCauldronChange() {
        return cauldronChange;
    }

    public boolean isCauldronNaturalChange() {
        return cauldronNaturalChange;
    }

    public boolean isPlayerBlockModify() {
        return playerBlockModify;
    }

    public boolean isBucketEntity() {
        return bucketEntity;
    }

    public boolean isIndirectPlayerAttribution() {
        return indirectPlayerAttribution;
    }

    public boolean isExplosionPlayerAttribution() {
        return explosionPlayerAttribution;
    }

    public int getFireTrackingMaxAgeSeconds() {
        return fireTrackingMaxAgeSeconds;
    }

    public long getFireTrackingMaxAgeMillis() {
        return fireTrackingMaxAgeSeconds * 1000L;
    }

    public boolean isEntityKillsEnvironmental() {
        return entityKillsEnvironmental;
    }

    public boolean isVehicleDestroyEnvironmental() {
        return vehicleDestroyEnvironmental;
    }

    public boolean isMobFarmKills() {
        return mobFarmKills;
    }

    public boolean isMobFarmSpawns() {
        return mobFarmSpawns;
    }

    public boolean isMobFarmDropsPickup() {
        return mobFarmDropsPickup;
    }

    public boolean isProtectEquippedMobs() {
        return protectEquippedMobs;
    }

    public boolean isThrottlePlayerAfkKills() {
        return throttlePlayerAfkKills;
    }

    public boolean isMobFarmTypeEnabled(MobFarmCategory category) {
        if (category == null) {
            return true;
        }
        return mobFarmTypes.getOrDefault(category, Boolean.TRUE);
    }

    public Map<MobFarmCategory, Boolean> getMobFarmTypes() {
        return mobFarmTypes;
    }

    public Set<Material> getMobFarmBulkDropMaterials() {
        return mobFarmBulkDropMaterials;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isObserveOnly() {
        return mode == Mode.OBSERVE;
    }

    public boolean isEnforcing() {
        return enabled && mode == Mode.ENFORCE;
    }

    public boolean isNeverSuppressPlayers() {
        return neverSuppressPlayers;
    }

    public boolean isKeepItemMetaValuable() {
        return keepItemMetaValuable;
    }

    public Set<Material> getNeverSuppressBlocks() {
        return neverSuppressBlocks;
    }

    public Set<String> getNeverSuppressCustomBlocks() {
        return neverSuppressCustomBlocks;
    }

    public boolean isProtectContainers() {
        return protectContainers;
    }

    public boolean isProtectSigns() {
        return protectSigns;
    }

    public boolean isProtectBeds() {
        return protectBeds;
    }

    public boolean isProtectDoors() {
        return protectDoors;
    }

    public Set<Material> getValuableItemMaterials() {
        return valuableItemMaterials;
    }

    public boolean isContainerCoalescingEnabled() {
        return enabled && containerCoalescingEnabled;
    }

    /** Zero selects the adaptive window. */
    public int getContainerCoalescingWindowSeconds() {
        return containerCoalescingWindowSeconds;
    }

    public int getContainerCoalescingMaxStackPerBatch() {
        return containerCoalescingMaxStackPerBatch;
    }

    public int getContainerCoalescingMaxActiveContainers() {
        return containerCoalescingMaxActiveContainers;
    }

    public int getContainerCoalescingHotSummaryMaxAmount() {
        return containerCoalescingHotSummaryMaxAmount;
    }

    public RuleConfig getRule(RuleId id) {
        return rules.get(id);
    }

    public boolean isPlayerInteractionDedupEnabled() {
        return playerInteractionDedupEnabled;
    }

    public int getPlayerContainerCooldownSeconds() {
        return playerContainerCooldownSeconds;
    }

    public int getPlayerRedstoneDoorCooldownSeconds() {
        return playerRedstoneDoorCooldownSeconds;
    }

    public int getPlayerEntityCooldownSeconds() {
        return playerEntityCooldownSeconds;
    }

    public String getFarmControlScaleSpec() {
        return farmControlScaleSpec;
    }

    public double getScaleFactor() {
        return scaleFactor;
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        b.hopperContainerTransfer = this.hopperContainerTransfer;
        b.hopperPickup = this.hopperPickup;
        b.hopperPickupKeepPlayerDrops = this.hopperPickupKeepPlayerDrops;
        b.hopperPickupKeepValuableMeta = this.hopperPickupKeepValuableMeta;
        b.dispenserContainer = this.dispenserContainer;
        b.dispenserBlockPlace = this.dispenserBlockPlace;
        b.dispenserBonemeal = this.dispenserBonemeal;
        b.dispenserLiquid = this.dispenserLiquid;
        b.dispenserShear = this.dispenserShear;
        b.copperGolemTransactions = this.copperGolemTransactions;
        b.crafterTransactions = this.crafterTransactions;
        b.furnaceTransactions = this.furnaceTransactions;
        b.cobbleGenerator = this.cobbleGenerator;
        b.frostWalker = this.frostWalker;
        b.spongeAbsorb = this.spongeAbsorb;
        b.cauldronChange = this.cauldronChange;
        b.cauldronNaturalChange = this.cauldronNaturalChange;
        b.playerBlockModify = this.playerBlockModify;
        b.bucketEntity = this.bucketEntity;
        b.indirectPlayerAttribution = this.indirectPlayerAttribution;
        b.explosionPlayerAttribution = this.explosionPlayerAttribution;
        b.liquidTrackingMaxAgeSeconds = this.liquidTrackingMaxAgeSeconds;
        b.fireTrackingMaxAgeSeconds = this.fireTrackingMaxAgeSeconds;
        b.witherBlockChange = this.witherBlockChange;
        b.enderdragonBlockChange = this.enderdragonBlockChange;
        b.endermanBlockChange = this.endermanBlockChange;
        b.villagerFarming = this.villagerFarming;
        b.sheepGrazing = this.sheepGrazing;
        b.foxBerries = this.foxBerries;
        b.snowmanSnow = this.snowmanSnow;
        b.ravagerZombieSilverfish = this.ravagerZombieSilverfish;
        b.boatLilyPad = this.boatLilyPad;
        b.entityKillsEnvironmental = this.entityKillsEnvironmental;
        b.vehicleDestroyEnvironmental = this.vehicleDestroyEnvironmental;
        b.mobFarmKills = this.mobFarmKills;
        b.mobFarmSpawns = this.mobFarmSpawns;
        b.mobFarmDropsPickup = this.mobFarmDropsPickup;
        b.protectEquippedMobs = this.protectEquippedMobs;
        b.throttlePlayerAfkKills = this.throttlePlayerAfkKills;
        b.mobFarmTypes.putAll(this.mobFarmTypes);
        b.mobFarmBulkDropMaterials = EnumSet.copyOf(this.mobFarmBulkDropMaterials);
        b.enabled = this.enabled;
        b.mode = this.mode;
        b.neverSuppressPlayers = this.neverSuppressPlayers;
        b.protectContainers = this.protectContainers;
        b.protectSigns = this.protectSigns;
        b.protectBeds = this.protectBeds;
        b.protectDoors = this.protectDoors;
        b.neverSuppressBlocks = EnumSet.copyOf(this.neverSuppressBlocks);
        b.neverSuppressCustomBlocks = new LinkedHashSet<>(this.neverSuppressCustomBlocks);
        b.keepItemMetaValuable = this.keepItemMetaValuable;
        b.protectShulkerBoxes = this.protectShulkerBoxes;
        b.protectBundles = this.protectBundles;
        b.protectNetheriteGear = this.protectNetheriteGear;
        b.protectDiamondGear = this.protectDiamondGear;
        b.protectSmithingTemplates = this.protectSmithingTemplates;
        b.protectHeads = this.protectHeads;
        b.protectMusicDiscs = this.protectMusicDiscs;
        b.valuableItemMaterials = EnumSet.copyOf(this.valuableItemMaterials);
        b.valuableCustomItems = new LinkedHashSet<>(this.valuableCustomItems);
        b.containerCoalescingEnabled = this.containerCoalescingEnabled;
        b.containerCoalescingWindowSeconds = this.containerCoalescingWindowSeconds;
        b.containerCoalescingMaxStackPerBatch = this.containerCoalescingMaxStackPerBatch;
        b.containerCoalescingMaxActiveContainers = this.containerCoalescingMaxActiveContainers;
        b.containerCoalescingHotSummaryMaxAmount = this.containerCoalescingHotSummaryMaxAmount;
        b.rules.putAll(this.rules);
        b.playerInteractionDedupEnabled = this.playerInteractionDedupEnabled;
        b.playerContainerCooldownSeconds = this.playerContainerCooldownSeconds;
        b.playerRedstoneDoorCooldownSeconds = this.playerRedstoneDoorCooldownSeconds;
        b.playerEntityCooldownSeconds = this.playerEntityCooldownSeconds;
        b.farmControlScaleSpec = this.farmControlScaleSpec;
        return b;
    }

    public static final class Builder {
        private boolean hopperContainerTransfer = true;
        private boolean hopperPickup = false;
        private boolean hopperPickupKeepPlayerDrops = true;
        private boolean hopperPickupKeepValuableMeta = true;
        private boolean dispenserContainer = true;
        private boolean dispenserBlockPlace = true;
        private boolean dispenserBonemeal = true;
        private boolean dispenserLiquid = true;
        private boolean dispenserShear = false;
        private boolean copperGolemTransactions = true;
        private boolean crafterTransactions = false;
        private boolean furnaceTransactions = false;
        private boolean cobbleGenerator = true;
        private boolean frostWalker = false;
        private boolean spongeAbsorb = true;
        private boolean cauldronChange = true;
        private boolean cauldronNaturalChange = false;
        private boolean playerBlockModify = true;
        private boolean bucketEntity = true;
        private boolean indirectPlayerAttribution = true;
        private boolean explosionPlayerAttribution = false;
        private int liquidTrackingMaxAgeSeconds = 120;
        private int fireTrackingMaxAgeSeconds = 120;

        private boolean witherBlockChange = true;
        private boolean enderdragonBlockChange = true;
        private boolean endermanBlockChange = true;
        private boolean villagerFarming = false;
        private boolean sheepGrazing = false;
        private boolean foxBerries = false;
        private boolean snowmanSnow = false;
        private boolean ravagerZombieSilverfish = true;
        private boolean boatLilyPad = true;

        private boolean entityKillsEnvironmental = true;
        private boolean vehicleDestroyEnvironmental = false;
        private boolean mobFarmKills = true;
        private boolean mobFarmSpawns = false;
        private boolean mobFarmDropsPickup = true;
        private boolean protectEquippedMobs = true;
        private boolean throttlePlayerAfkKills = true;
        private final Map<MobFarmCategory, Boolean> mobFarmTypes = defaultMobFarmTypes();
        private Set<Material> mobFarmBulkDropMaterials = defaultMobFarmBulkDrops();

        private boolean enabled = true;
        private Mode mode = Mode.OBSERVE;
        private boolean neverSuppressPlayers = true;
        private boolean protectContainers = true;
        private boolean protectSigns = true;
        private boolean protectBeds = true;
        private boolean protectDoors = true;
        private Set<Material> neverSuppressBlocks = defaultProtectedBlocks();
        private Set<String> neverSuppressCustomBlocks = new LinkedHashSet<>();
        private boolean keepItemMetaValuable = true;
        private boolean protectShulkerBoxes = true;
        private boolean protectBundles = true;
        private boolean protectNetheriteGear = true;
        private boolean protectDiamondGear = true;
        private boolean protectSmithingTemplates = true;
        private boolean protectHeads = true;
        private boolean protectMusicDiscs = true;
        private Set<Material> valuableItemMaterials = defaultValuableMaterials();
        private Set<String> valuableCustomItems = new LinkedHashSet<>();

        private boolean containerCoalescingEnabled = true;
        private int containerCoalescingWindowSeconds; // 0 = auto
        private int containerCoalescingMaxStackPerBatch = 4096;
        private int containerCoalescingMaxActiveContainers = 16384;
        private int containerCoalescingHotSummaryMaxAmount = 9999;

        private final Map<RuleId, RuleConfig> rules = defaultRules();

        private boolean playerInteractionDedupEnabled = false;
        private int playerContainerCooldownSeconds = 10;
        private int playerRedstoneDoorCooldownSeconds = 60;
        private int playerEntityCooldownSeconds = 30;

        private String farmControlScaleSpec = "auto";

        private static Set<Material> defaultProtectedBlocks() {
            EnumSet<Material> set = EnumSet.noneOf(Material.class);
            for (String name : new String[] {
                    "BEACON", "DRAGON_EGG", "SPAWNER", "TRIAL_SPAWNER", "VAULT",
                    "RESPAWN_ANCHOR", "CONDUIT", "ENCHANTING_TABLE", "ENDER_CHEST", "ANVIL",
                    "CHIPPED_ANVIL", "DAMAGED_ANVIL", "LODESTONE"
            }) {
                Material m = Material.getMaterial(name);
                if (m != null) {
                    set.add(m);
                }
            }
            return set;
        }

        private static Set<Material> defaultValuableMaterials() {
            EnumSet<Material> set = EnumSet.noneOf(Material.class);
            for (String name : new String[] {
                    "ANCIENT_DEBRIS", "NETHERITE_SCRAP", "NETHERITE_INGOT", "NETHERITE_BLOCK",
                    "DIAMOND", "DIAMOND_BLOCK", "EMERALD", "EMERALD_BLOCK",
                    "GOLD_INGOT", "GOLD_BLOCK", "IRON_BLOCK", "COPPER_BLOCK",
                    "LAPIS_BLOCK", "REDSTONE_BLOCK", "COAL_BLOCK", "QUARTZ_BLOCK",
                    "AMETHYST_SHARD", "GHAST_TEAR",
                    "NETHER_STAR", "BEACON", "CONDUIT", "DRAGON_EGG", "HEART_OF_THE_SEA",
                    "ELYTRA", "TOTEM_OF_UNDYING", "ENCHANTED_GOLDEN_APPLE", "GOLDEN_APPLE",
                    "TRIDENT", "MACE", "HEAVY_CORE", "ENCHANTED_BOOK",
                    "SHULKER_SHELL", "SPONGE", "WET_SPONGE", "ECHO_SHARD", "RECOVERY_COMPASS",
                    "SNIFFER_EGG", "TRIAL_KEY", "OMINOUS_TRIAL_KEY", "OMINOUS_BOTTLE",
                    "BREEZE_ROD", "END_CRYSTAL", "DRAGON_BREATH", "SADDLE", "NAME_TAG",
                    "WITHER_SKELETON_SKULL"
            }) {
                Material m = Material.getMaterial(name);
                if (m != null) {
                    set.add(m);
                }
            }
            return set;
        }

        private static Set<Material> defaultMobFarmBulkDrops() {
            EnumSet<Material> set = EnumSet.noneOf(Material.class);
            for (String name : new String[] {
                    // Piglin / Gold farm
                    "GOLD_NUGGET", "GOLD_INGOT", "ROTTEN_FLESH", "GOLDEN_SWORD",
                    // Enderman farm
                    "ENDER_PEARL",
                    // Guardian farm
                    "PRISMARINE_SHARD", "PRISMARINE_CRYSTALS", "COD",
                    // Iron farm
                    "IRON_INGOT", "POPPY",
                    // Wither skeleton / Blaze / Ghast / Slime / Drowned / Creeper / Witch / Spawner farms
                    "COAL", "BONE", "ARROW", "GUNPOWDER", "STRING", "SPIDER_EYE",
                    "SLIME_BALL", "MAGMA_CREAM", "BLAZE_ROD", "GHAST_TEAR",
                    "COPPER_INGOT", "REDSTONE", "GLOWSTONE_DUST", "SUGAR",
                    "GLASS_BOTTLE", "STICK", "PHANTOM_MEMBRANE", "BREEZE_ROD",
                    "INK_SAC", "GLOW_INK_SAC", "FEATHER"
            }) {
                Material m = Material.getMaterial(name);
                if (m != null) {
                    set.add(m);
                }
            }
            return set;
        }

        private static Map<MobFarmCategory, Boolean> defaultMobFarmTypes() {
            EnumMap<MobFarmCategory, Boolean> map = new EnumMap<>(MobFarmCategory.class);
            for (MobFarmCategory c : MobFarmCategory.values()) {
                map.put(c, Boolean.TRUE);
            }
            return map;
        }

        private static Map<RuleId, RuleConfig> defaultRules() {
            EnumMap<RuleId, RuleConfig> map = new EnumMap<>(RuleId.class);
            map.put(RuleId.DISPENSER_BONEMEAL, new RuleConfig(Scope.REGION_8X8X8, 120, 8, Action.DROP, 300, 600, false, false));
            map.put(RuleId.DISPENSER_LIQUID, new RuleConfig(Scope.POINT, 300, 2, Action.DROP, 300, 600, false, false));
            map.put(RuleId.WITHER_CAGE, new RuleConfig(Scope.POINT, 300, 2, Action.SAMPLE, 300, 600, true, true));
            map.put(RuleId.LIQUID_COBBLE_AND_FLUSH, new RuleConfig(Scope.POINT, 300, 2, Action.DROP, 300, 600, false, true));
            map.put(RuleId.PISTON_FARM, new RuleConfig(Scope.POINT, 120, 4, Action.DROP, 300, 300, false, false));
            map.put(RuleId.MOB_FARMING, new RuleConfig(Scope.POINT, 600, 2, Action.DROP, 300, 600, false, false));
            map.put(RuleId.MACHINE_CONTAINER, new RuleConfig(Scope.POINT, 600, 32, Action.COALESCE, 300, 600, false, false));
            map.put(RuleId.ENTITY_KILLS_ENVIRONMENTAL, new RuleConfig(Scope.REGION_8X8X8, 120, 8, Action.DROP, 300, 600, false, false));
            map.put(RuleId.MOB_FARM_KILLS, new RuleConfig(Scope.REGION_8X8X8, 120, 16, Action.SAMPLE, 300, 600, false, false));
            map.put(RuleId.MOB_FARM_DROPS_PICKUP, new RuleConfig(Scope.REGION_8X8X8, 60, 24, Action.DROP, 120, 300, false, false));
            return map;
        }

        public Builder hopperContainerTransfer(boolean value) {
            this.hopperContainerTransfer = value;
            return this;
        }

        public Builder hopperPickup(boolean value) {
            this.hopperPickup = value;
            return this;
        }

        public Builder hopperPickupKeepPlayerDrops(boolean value) {
            this.hopperPickupKeepPlayerDrops = value;
            return this;
        }

        public Builder hopperPickupKeepValuableMeta(boolean value) {
            this.hopperPickupKeepValuableMeta = value;
            return this;
        }

        public Builder dispenserContainer(boolean value) {
            this.dispenserContainer = value;
            return this;
        }

        public Builder dispenserBlockPlace(boolean value) {
            this.dispenserBlockPlace = value;
            return this;
        }

        public Builder dispenserBonemeal(boolean value) {
            this.dispenserBonemeal = value;
            return this;
        }

        public Builder dispenserLiquid(boolean value) {
            this.dispenserLiquid = value;
            return this;
        }

        public Builder copperGolemTransactions(boolean value) {
            this.copperGolemTransactions = value;
            return this;
        }

        public Builder crafterTransactions(boolean value) {
            this.crafterTransactions = value;
            return this;
        }

        public Builder furnaceTransactions(boolean value) {
            this.furnaceTransactions = value;
            return this;
        }

        public Builder cobbleGenerator(boolean value) {
            this.cobbleGenerator = value;
            return this;
        }

        public Builder indirectPlayerAttribution(boolean value) {
            this.indirectPlayerAttribution = value;
            return this;
        }

        public Builder explosionPlayerAttribution(boolean value) {
            this.explosionPlayerAttribution = value;
            return this;
        }

        public Builder liquidTrackingMaxAgeSeconds(int seconds) {
            this.liquidTrackingMaxAgeSeconds = seconds;
            return this;
        }

        public Builder witherBlockChange(boolean value) {
            this.witherBlockChange = value;
            return this;
        }

        public Builder villagerFarming(boolean value) {
            this.villagerFarming = value;
            return this;
        }

        public Builder sheepGrazing(boolean value) {
            this.sheepGrazing = value;
            return this;
        }

        public Builder foxBerries(boolean value) {
            this.foxBerries = value;
            return this;
        }

        public Builder snowmanSnow(boolean value) {
            this.snowmanSnow = value;
            return this;
        }

        public Builder entityKillsEnvironmental(boolean value) {
            this.entityKillsEnvironmental = value;
            return this;
        }

        public Builder vehicleDestroyEnvironmental(boolean value) {
            this.vehicleDestroyEnvironmental = value;
            return this;
        }

        public Builder mobFarmKills(boolean value) {
            this.mobFarmKills = value;
            return this;
        }

        public Builder mobFarmSpawns(boolean value) {
            this.mobFarmSpawns = value;
            return this;
        }

        public Builder mobFarmDropsPickup(boolean value) {
            this.mobFarmDropsPickup = value;
            return this;
        }

        public Builder protectEquippedMobs(boolean value) {
            this.protectEquippedMobs = value;
            return this;
        }

        public Builder throttlePlayerAfkKills(boolean value) {
            this.throttlePlayerAfkKills = value;
            return this;
        }

        public Builder mobFarmType(MobFarmCategory category, boolean enabled) {
            if (category != null) {
                this.mobFarmTypes.put(category, enabled);
            }
            return this;
        }

        public Builder mobFarmTypes(Map<MobFarmCategory, Boolean> types) {
            if (types != null) {
                this.mobFarmTypes.putAll(types);
            }
            return this;
        }

        public Builder protectBeds(boolean value) {
            this.protectBeds = value;
            return this;
        }

        public Builder protectDoors(boolean value) {
            this.protectDoors = value;
            return this;
        }

        public Builder addNeverSuppressCustomBlock(String customBlockId) {
            String normalized = normalizeCustomBlockId(customBlockId);
            if (normalized != null) {
                this.neverSuppressCustomBlocks.add(normalized);
            }
            return this;
        }

        public Builder neverSuppressCustomBlocks(Set<String> customBlockIds) {
            this.neverSuppressCustomBlocks.clear();
            if (customBlockIds != null) {
                for (String id : customBlockIds) {
                    addNeverSuppressCustomBlock(id);
                }
            }
            return this;
        }

        public Builder enabled(boolean value) {
            this.enabled = value;
            return this;
        }

        public Builder mode(Mode mode) {
            this.mode = mode == null ? Mode.OBSERVE : mode;
            return this;
        }

        public Builder neverSuppressPlayers(boolean value) {
            this.neverSuppressPlayers = value;
            return this;
        }

        public Builder containerCoalescingWindowSeconds(int seconds) {
            this.containerCoalescingWindowSeconds = seconds;
            return this;
        }

        public Builder containerCoalescingMaxActiveContainers(int max) {
            this.containerCoalescingMaxActiveContainers = max;
            return this;
        }

        public Builder rule(RuleId id, RuleConfig rule) {
            this.rules.put(id, Objects.requireNonNull(rule, "rule"));
            return this;
        }

        public Builder farmControlScaleSpec(String spec) {
            this.farmControlScaleSpec = spec;
            return this;
        }

        public Builder playerInteractionDedupEnabled(boolean value) {
            this.playerInteractionDedupEnabled = value;
            return this;
        }

        public FarmControlConfig build() {
            return new FarmControlConfig(this);
        }
    }
}
