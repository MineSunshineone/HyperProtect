package top.minesunshineone.hyperprotect.cleanup;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

public record CleanupSettings(boolean enabled, LocalTime time, ZoneId timezone, long catchupDelaySeconds,
        int batchSize, long batchPauseMs, int maxDurationMinutes, boolean skipCompressedChunks, List<CleanupRule> rules) {
    public static final CleanupSettings DISABLED = new CleanupSettings(false, LocalTime.of(4, 0), ZoneId.of("Asia/Shanghai"),
            60, 5000, 150, 90, true, List.of());
    private static final Pattern RETENTION = Pattern.compile("([0-9]+)(mo|[smhdwy])");
    private static final Set<String> RULE_KEYS = Set.of("name", "enabled", "tables", "retain", "actor-mode", "actors", "exclude-actors", "worlds");

    public CleanupSettings {
        rules = List.copyOf(rules);
    }

    public static Duration parseRetention(String value) {
        Matcher m = RETENTION.matcher(value == null ? "" : value.strip().toLowerCase(Locale.ROOT));
        if (m.matches()) {
            long unit = switch (m.group(2)) {
                case "s" -> 1L;
                case "m" -> 60L;
                case "h" -> 3600L;
                case "d" -> 86400L;
                case "w" -> 7 * 86400L;
                case "mo" -> 30 * 86400L;
                case "y" -> 365 * 86400L;
                default -> throw new AssertionError();
            };
            try {
                long seconds = Math.multiplyExact(Long.parseLong(m.group(1)), unit);
                if (seconds > 0 && seconds <= Long.MAX_VALUE / 1000) {
                    return Duration.ofSeconds(seconds);
                }
            }
            catch (ArithmeticException | NumberFormatException ignored) {
                // Report all invalid or overflowing durations as a configuration error.
            }
        }
        throw new IllegalArgumentException("保留期应为正整数加时间单位（例如 12h、7d、4w、6mo）");
    }

    public static CleanupSettings parse(String yaml, Consumer<String> warning) {
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            Object root = new Yaml(new SafeConstructor(options)).load(yaml);
            if (!(root instanceof Map<?, ?> config) || !config.containsKey("scheduled-cleanup")) {
                return DISABLED;
            }
            if (!(config.get("scheduled-cleanup") instanceof Map<?, ?> section)) {
                throw new IllegalArgumentException("应为 YAML 配置段");
            }
            boolean enabled = bool(section, "enabled", false);
            String timeText = text(value(section, "time", "04:00"), "time");
            if (!timeText.matches("[0-9]{2}:[0-9]{2}")) {
                throw new IllegalArgumentException("time 应为带引号的 24 小时时间，例如 \"04:00\"");
            }
            LocalTime time = LocalTime.parse(timeText);
            ZoneId zone = ZoneId.of(text(value(section, "timezone", DISABLED.timezone().getId()), "timezone"));
            return new CleanupSettings(enabled, time, zone,
                    number(section, "catchup-delay-seconds", DISABLED.catchupDelaySeconds(), 0, Integer.MAX_VALUE),
                    (int) number(section, "batch-size", DISABLED.batchSize(), 1, 100_000),
                    number(section, "batch-pause-ms", DISABLED.batchPauseMs(), 0, Integer.MAX_VALUE),
                    (int) number(section, "max-duration-minutes", DISABLED.maxDurationMinutes(), 1, Integer.MAX_VALUE),
                    bool(section, "skip-compressed-chunks", true), rules(section, warning));
        }
        catch (YAMLException ex) {
            // Parser exception snippets may contain credentials from unrelated config sections.
            warning.accept("scheduled-cleanup：config.yml 的 YAML 语法无效，已关闭清理");
        }
        catch (IllegalArgumentException | DateTimeException ex) {
            warning.accept("scheduled-cleanup 配置无效，已关闭清理：" + ex.getMessage());
        }
        return DISABLED;
    }

    private static List<CleanupRule> rules(Map<?, ?> section, Consumer<String> warning) {
        if (!(value(section, "rules", List.of()) instanceof List<?> source)) {
            throw new IllegalArgumentException("rules 应为规则列表");
        }
        List<CleanupRule> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < source.size(); i++) {
            String label = "rules[" + i + "]";
            try {
                if (!(source.get(i) instanceof Map<?, ?> rule)) {
                    throw new IllegalArgumentException("应为规则对象");
                }
                if (!bool(rule, "enabled", true)) {
                    continue;
                }
                String name = text(rule.get("name"), "name");
                label += " (" + name + ")";
                // Reject unknown fields: a typo in an exclusion must never silently widen deletion.
                for (Object key : rule.keySet()) {
                    if (!(key instanceof String field) || !RULE_KEYS.contains(field)) {
                        throw new IllegalArgumentException("存在未知规则字段：" + key);
                    }
                }
                CleanupRule parsed = new CleanupRule(name, strings(rule, "tables"), parseRetention(text(rule.get("retain"), "retain")),
                        text(rule.get("actor-mode"), "actor-mode"), strings(rule, "actors"), strings(rule, "exclude-actors"), strings(rule, "worlds"));
                if (!names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("规则名重复");
                }
                result.add(parsed);
            }
            catch (IllegalArgumentException ex) {
                warning.accept("scheduled-cleanup：跳过 " + label + "：" + ex.getMessage());
            }
        }
        return result;
    }

    private static Object value(Map<?, ?> source, String key, Object fallback) {
        return source.containsKey(key) ? source.get(key) : fallback;
    }

    private static String text(Object value, String key) {
        if (value instanceof String s && !s.isBlank()) {
            return s.strip();
        }
        throw new IllegalArgumentException(key + " 应为非空字符串");
    }

    private static List<String> strings(Map<?, ?> source, String key) {
        if (!(value(source, key, List.of()) instanceof List<?> entries)) {
            throw new IllegalArgumentException(key + " 应为字符串列表");
        }
        return entries.stream().map(e -> text(e, key)).distinct().toList();
    }

    private static boolean bool(Map<?, ?> source, String key, boolean fallback) {
        if (value(source, key, fallback) instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalArgumentException(key + " 应为 true 或 false");
    }

    private static long number(Map<?, ?> source, String key, long fallback, long min, long max) {
        Object value = value(source, key, fallback);
        if (value instanceof Integer || value instanceof Long) {
            long n = ((Number) value).longValue();
            if (n >= min && n <= max) {
                return n;
            }
        }
        throw new IllegalArgumentException(key + " 应为 " + min + " ~ " + max + " 的整数");
    }
}
