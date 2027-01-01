package net.coreprotect.config;

import java.io.File;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import net.coreprotect.consumer.BoundedDiskSpillQueue;
import top.minesunshineone.hyperprotect.config.MemoryPolicy;
import top.minesunshineone.hyperprotect.database.postgres.PostgresTuningGenerator;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;

/**
 * Unified, human-friendly memory configuration for HyperProtect.
 *
 * <p>Supports one-line {@code memory.profile} presets ({@code auto | low | balanced | high})
 * and per-subsystem overrides in {@code auto}, percentage ({@code 0.2%}), or explicit size
 * ({@code 64M}, {@code 256MB}, {@code 1G}, {@code 0}) syntax while preserving proportional
 * {@code -Xmx} scaling by default.
 */
public final class MemoryConfig {

    public static final long KIB = 1024L;
    public static final long MIB = 1024L * 1024L;
    public static final long GIB = 1024L * 1024L * 1024L;

    private static final long MIN_QUEUE_BYTES = 4L * MIB;
    private static final long MAX_QUEUE_BYTES = 2L * GIB;
    private static final long MIN_SPILL_BYTES = 8L * MIB;
    private static final long MAX_SPILL_BYTES = 32L * GIB;
    private static final long MIN_CACHE_BYTES = 4L * MIB;
    private static final long MAX_CACHE_BYTES = 1L * GIB;
    private static final long MIN_DEDUP_BYTES = 1L * MIB;
    private static final long MAX_DEDUP_BYTES = 512L * MIB;
    private static final long BASE_CACHE_REFERENCE_BYTES = 16L * MIB;
    private static final Set<String> ZERO_KEYWORDS = Set.of("0", "off", "false", "none", "disabled");

    public enum Profile {
        AUTO("auto", MemoryPolicy.AUTO),
        LOW("low", MemoryPolicy.LOW),
        BALANCED("balanced", MemoryPolicy.BALANCED),
        HIGH("high", MemoryPolicy.HIGH);

        private final String key;
        private final MemoryPolicy policy;

        Profile(String key, MemoryPolicy policy) {
            this.key = key;
            this.policy = policy;
        }

        public String key() {
            return key;
        }

        public static Profile parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return AUTO;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "low", "small", "lite", "min" -> LOW;
                case "balanced", "medium", "normal", "standard" -> BALANCED;
                case "high", "large", "xlarge", "max" -> HIGH;
                default -> AUTO;
            };
        }
    }

    private static volatile MemoryConfig ACTIVE = defaults();

    private final long maxHeapBytes;
    private final Profile profile;
    private final String queueSpec;
    private final String diskSpillSpec;
    private final String cacheSpec;
    private final String dedupCacheSpec;
    private final String farmTrackerSpec;

    private final long queueBytes;
    private final int queueCapacity;
    private final long diskSpillBytes;
    private final long rollbackBytes;
    private final boolean elasticRollback;
    private final long cacheBytes;
    private final double cacheScale;
    private final long dedupCacheBytes;
    private final double farmTrackerScale;

    private MemoryConfig(
            long maxHeapBytes,
            Profile profile,
            String queueSpec,
            String diskSpillSpec,
            String cacheSpec,
            String dedupCacheSpec,
            String farmTrackerSpec, String rollbackSpec) {
        this.maxHeapBytes = Math.max(256L * MIB, maxHeapBytes);
        this.profile = profile == null ? Profile.AUTO : profile;
        this.queueSpec = normalizeSpec(queueSpec);
        this.diskSpillSpec = normalizeSpec(diskSpillSpec);
        this.cacheSpec = normalizeSpec(cacheSpec);
        this.dedupCacheSpec = normalizeSpec(dedupCacheSpec);
        this.farmTrackerSpec = normalizeSpec(farmTrackerSpec);

        MemoryPolicy policy = this.profile.policy;
        // A valid explicit size is a user ceiling, even when it equals the profile's target.
        long requestedRollback = parseSizeSpec(rollbackSpec, this.maxHeapBytes, -1L, false);
        this.elasticRollback = requestedRollback <= 0L;
        this.rollbackBytes = elasticRollback ? policy.rollback().bytes(this.maxHeapBytes)
                : clampLong(requestedRollback, 4L * MIB, this.maxHeapBytes);

        long defaultQueueBytes = policy.queue().bytes(this.maxHeapBytes);
        long rawQueueBytes = parseSizeSpec(this.queueSpec, this.maxHeapBytes, defaultQueueBytes, false);
        this.queueBytes = clampLong(rawQueueBytes, MIN_QUEUE_BYTES, Math.min(MAX_QUEUE_BYTES, Math.max(MIN_QUEUE_BYTES, this.maxHeapBytes / 4L)));
        this.queueCapacity = BoundedDiskSpillQueue.computeCapacityFromBytes(this.queueBytes);

        long defaultSpillBytes = this.queueBytes * policy.spillMultiplier();
        long rawSpillBytes = parseSizeSpec(this.diskSpillSpec, this.maxHeapBytes, defaultSpillBytes, true);
        this.diskSpillBytes = rawSpillBytes <= 0L ? 0L : clampLong(rawSpillBytes, MIN_SPILL_BYTES, MAX_SPILL_BYTES);

        long defaultCacheBytes = policy.cache().bytes(this.maxHeapBytes);
        long rawCacheBytes = parseSizeSpec(this.cacheSpec, this.maxHeapBytes, defaultCacheBytes, false);
        this.cacheBytes = clampLong(rawCacheBytes, MIN_CACHE_BYTES, Math.min(MAX_CACHE_BYTES, Math.max(MIN_CACHE_BYTES, this.maxHeapBytes / 4L)));
        this.cacheScale = Math.max(0.25d, Math.min(32.0d, (double) this.cacheBytes / (double) BASE_CACHE_REFERENCE_BYTES));

        long defaultDedupBytes = policy.dedup().bytes(this.maxHeapBytes);
        long rawDedupBytes = parseSizeSpec(this.dedupCacheSpec, this.maxHeapBytes, defaultDedupBytes, false);
        this.dedupCacheBytes = clampLong(rawDedupBytes, MIN_DEDUP_BYTES, Math.min(MAX_DEDUP_BYTES, Math.max(MIN_DEDUP_BYTES, this.maxHeapBytes / 8L)));

        this.farmTrackerScale = resolveFarmTrackerScale(this.farmTrackerSpec, this.profile, this.maxHeapBytes);
    }

    public static MemoryConfig active() {
        return ACTIVE;
    }

    public static void setActive(MemoryConfig config) {
        ACTIVE = Objects.requireNonNull(config, "config");
    }

    public static MemoryConfig defaults() {
        return defaultsForHeap(Runtime.getRuntime().maxMemory());
    }

    public static MemoryConfig defaultsForHeap(long maxHeapBytes) {
        return new MemoryConfig(maxHeapBytes, Profile.AUTO, "auto", "auto", "auto", "auto", "auto", "auto");
    }

    public static MemoryConfig loadFromFile(File file) {
        if (file == null || !file.isFile()) {
            return defaults();
        }
        return fromYaml(YamlConfiguration.loadConfiguration(file), Runtime.getRuntime().maxMemory());
    }

    public static MemoryConfig fromYaml(ConfigurationSection root) {
        return fromYaml(root, Runtime.getRuntime().maxMemory());
    }

    public static MemoryConfig fromYaml(ConfigurationSection root, long maxHeapBytes) {
        if (root == null) {
            return defaultsForHeap(maxHeapBytes);
        }
        ConfigurationSection memory = root.getConfigurationSection("memory");
        ConfigurationSection farmControl = root.getConfigurationSection("farm-control");

        Profile profile = Profile.AUTO;
        String queueSpec = "auto";
        String diskSpillSpec = "auto";
        String cacheSpec = "auto";
        String dedupCacheSpec = "auto";
        String farmTrackerSpec = "auto";

        if (memory != null) {
            if (memory.contains("profile")) {
                profile = Profile.parse(String.valueOf(memory.get("profile", "auto")));
            }
            if (memory.contains("queue")) {
                queueSpec = String.valueOf(memory.get("queue", "auto"));
            }
            if (memory.contains("disk-spill")) {
                diskSpillSpec = String.valueOf(memory.get("disk-spill", "auto"));
            }
            if (memory.contains("cache")) {
                cacheSpec = String.valueOf(memory.get("cache", "auto"));
            }
            if (memory.contains("dedup-cache")) {
                dedupCacheSpec = String.valueOf(memory.get("dedup-cache", "auto"));
            }
            if (memory.contains("farm-tracker")) {
                farmTrackerSpec = String.valueOf(memory.get("farm-tracker", "auto"));
            }
            else if (memory.contains("farm-control-scale")) {
                farmTrackerSpec = String.valueOf(memory.get("farm-control-scale", "auto"));
            }
        }
        if ("auto".equals(normalizeSpec(farmTrackerSpec)) && farmControl != null && farmControl.contains("scale")) {
            farmTrackerSpec = String.valueOf(farmControl.get("scale", "auto"));
        }

        return new MemoryConfig(maxHeapBytes, profile, queueSpec, diskSpillSpec, cacheSpec, dedupCacheSpec, farmTrackerSpec,
                memory == null ? "auto" : String.valueOf(memory.get("rollback", "auto")));
    }

    public static long parseSizeSpec(String spec, long maxHeapBytes, long defaultBytes, boolean allowZero) {
        if (spec == null || spec.isBlank()) {
            return defaultBytes;
        }
        String s = spec.trim().toLowerCase(Locale.ROOT).replace("_", "").replace(" ", "");
        if (isDefaultSizeKeyword(s)) {
            return defaultBytes;
        }
        if (allowZero && ZERO_KEYWORDS.contains(s)) {
            return 0L;
        }
        if (s.endsWith("%")) {
            return parsePercentageSpec(s, maxHeapBytes, defaultBytes, allowZero);
        }
        return parseByteSizeSpec(s, defaultBytes, allowZero);
    }

    private static boolean isDefaultSizeKeyword(String s) {
        return s.isEmpty() || "auto".equals(s) || "default".equals(s);
    }

    private static long parsePercentageSpec(String s, long maxHeapBytes, long defaultBytes, boolean allowZero) {
        String numPart = s.substring(0, s.length() - 1).trim();
        double pct = parseValidNonNegativeDouble(numPart, allowZero);
        if (Double.isNaN(pct)) {
            return defaultBytes;
        }
        if (pct == 0.0d) {
            return 0L;
        }
        long safeHeap = Math.max(256L * MIB, maxHeapBytes);
        return Math.round(safeHeap * (pct / 100.0d));
    }

    private static long parseByteSizeSpec(String s, long defaultBytes, boolean allowZero) {
        ScaledNumber scaled = extractScaledNumber(s);
        double value = parseValidNonNegativeDouble(scaled.numberPart(), allowZero);
        if (Double.isNaN(value)) {
            return defaultBytes;
        }
        if (value == 0.0d) {
            return 0L;
        }
        double bytes = value * (double) scaled.multiplier();
        if (bytes >= (double) Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(1L, Math.round(bytes));
    }

    private static double parseValidNonNegativeDouble(String numPart, boolean allowZero) {
        try {
            double value = Double.parseDouble(numPart);
            if (!Double.isFinite(value) || value < 0.0d) {
                return Double.NaN;
            }
            if (!allowZero && value == 0.0d) {
                return Double.NaN;
            }
            return value;
        }
        catch (NumberFormatException ignored) {
            // Invalid numeric input falls back to caller default.
            return Double.NaN;
        }
    }

    private record ScaledNumber(String numberPart, long multiplier) {
    }

    private static ScaledNumber extractScaledNumber(String s) {
        if (hasAnySuffix(s, "gib", "gb", "g")) {
            return new ScaledNumber(stripSuffix(s, "gib", "gb", "g"), GIB);
        }
        if (hasAnySuffix(s, "mib", "mb", "m")) {
            return new ScaledNumber(stripSuffix(s, "mib", "mb", "m"), MIB);
        }
        if (hasAnySuffix(s, "kib", "kb", "k")) {
            return new ScaledNumber(stripSuffix(s, "kib", "kb", "k"), KIB);
        }
        if (s.endsWith("b")) {
            return new ScaledNumber(s.substring(0, s.length() - 1), 1L);
        }
        return new ScaledNumber(s, MIB); // bare numbers default to MiB
    }

    private static boolean hasAnySuffix(String value, String... suffixes) {
        for (String suffix : suffixes) {
            if (value.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    public static double resolveFarmTrackerScale(String spec, Profile profile, long maxHeapBytes) {
        String normalized = normalizeSpec(spec);
        if (!"auto".equals(normalized)) {
            return switch (normalized) {
                case "low", "small" -> 0.5d;
                case "balanced", "medium" -> 1.0d;
                case "high", "large" -> 2.0d;
                case "xlarge" -> 4.0d;
                default -> FarmControlConfig.resolveScaleFactor(normalized, maxHeapBytes);
            };
        }
        Profile effectiveProfile = profile == null ? Profile.AUTO : profile;
        return switch (effectiveProfile) {
            case LOW -> 0.5d;
            case BALANCED -> 1.0d;
            case HIGH -> maxHeapBytes > 64L * GIB ? 4.0d : 2.0d;
            case AUTO -> FarmControlConfig.resolveScaleFactor("auto", maxHeapBytes);
        };
    }

    public static String formatCompactSize(long bytes) {
        if (bytes <= 0L) {
            return "0";
        }
        if (bytes >= GIB) {
            if (bytes % GIB == 0L) {
                return (bytes / GIB) + "G";
            }
            return String.format(Locale.ROOT, "%.1fG", (double) bytes / (double) GIB);
        }
        long mib = Math.max(1L, Math.round((double) bytes / (double) MIB));
        return mib + "M";
    }

    public long maxHeapBytes() {
        return maxHeapBytes;
    }

    public Profile profile() {
        return profile;
    }

    public String queueSpec() {
        return queueSpec;
    }

    public String diskSpillSpec() {
        return diskSpillSpec;
    }

    public String cacheSpec() {
        return cacheSpec;
    }

    public String dedupCacheSpec() {
        return dedupCacheSpec;
    }

    public String farmTrackerSpec() {
        return farmTrackerSpec;
    }

    public long queueBytes() {
        return queueBytes;
    }

    public int queueCapacity() {
        return queueCapacity;
    }

    /** Initial planning window in auto mode, otherwise the explicit per-operation ceiling. */
    public long rollbackBytes() { return rollbackBytes; }

    public boolean elasticRollback() { return elasticRollback; }

    public long diskSpillBytes() {
        return diskSpillBytes;
    }

    public long cacheBytes() {
        return cacheBytes;
    }

    public double cacheScale() {
        return cacheScale;
    }

    public long dedupCacheBytes() {
        return dedupCacheBytes;
    }

    public double farmTrackerScale() {
        return farmTrackerScale;
    }

    public PostgresTuningGenerator.PluginMemoryBudget toPluginMemoryBudget() {
        return new PostgresTuningGenerator.PluginMemoryBudget(
                maxHeapBytes,
                queueBytes,
                cacheBytes,
                dedupCacheBytes,
                10_000);
    }

    private static String normalizeSpec(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String stripSuffix(String value, String... suffixes) {
        for (String suffix : suffixes) {
            if (value.endsWith(suffix)) {
                return value.substring(0, value.length() - suffix.length());
            }
        }
        return value;
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }
}
