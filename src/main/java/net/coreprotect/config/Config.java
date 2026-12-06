package net.coreprotect.config;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import net.coreprotect.CoreProtect;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.VersionUtils;
import top.minesunshineone.hyperprotect.cleanup.CleanupSettings;

public class Config {

    private static final Map<String, String[]> HEADERS = new HashMap<>();
    private static final Map<String, String> DEFAULT_VALUES = new LinkedHashMap<>();
    private static final Set<String> HIDDEN_KEYS = Set.of(
            "enable-ssl",
            "mysql-allow-public-key-retrieval",
            "hover-events",
            "database-lock",
            "log-cancelled-chat",
            "hopper-filter-meta",
            "duplicate-suppression",
            "exclude-tnt",
            "network-debug",
            "unknown-logging",
            "maximum-pool-size",
            "use-mysql",
            "scheduled-cleanup",
            "auto-purge-time",
            "container-transactions",
            "player-usernames");
    private static final Map<String, Config> EXACT_CONFIG_BY_WORLD_NAME = new ConcurrentHashMap<>();
    private static final Map<String, Config> CONFIG_BY_WORLD_NAME = new ConcurrentHashMap<>();
    private static final String DEFAULT_FILE_HEADER = "# HyperProtect 配置文件";
    public static final String LINE_SEPARATOR = "\n";
    public static final int DEFAULT_LOOKUP_ROWS = 8;
    public static final int MIN_LOOKUP_ROWS = 1;
    public static final int MAX_LOOKUP_ROWS = 20;

    private static volatile Config global = new Config();
    private final HashMap<String, String> config;
    private Config defaults;

    public volatile String DATABASE_TYPE;
    public volatile String PREFIX;
    public String MYSQL_HOST;
    public String MYSQL_DATABASE;
    public String MYSQL_USERNAME;
    public String MYSQL_PASSWORD;
    public int TIMESCALE_HOT_WINDOW_SECONDS;
    public String POSTGRES_HOST;
    public String POSTGRES_DATABASE;
    public String POSTGRES_SCHEMA;
    public String POSTGRES_USERNAME;
    public String POSTGRES_PASSWORD;
    public String POSTGRES_SSL_MODE;
    public String LANGUAGE;
    public String AUTO_PURGE;
    public CleanupSettings SCHEDULED_CLEANUP = CleanupSettings.DISABLED;
    public String AUTO_PURGE_TIME;
    public boolean ENABLE_SSL;
    public boolean MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL;
    public boolean HOVER_EVENTS;
    public boolean DATABASE_LOCK;
    public boolean LOG_CANCELLED_CHAT;
    public boolean HOPPER_FILTER_META;
    public boolean DUPLICATE_SUPPRESSION;
    public boolean EXCLUDE_TNT;
    public boolean NETWORK_DEBUG;
    public volatile boolean MYSQL;
    public boolean CHECK_UPDATES;
    public boolean ERROR_REPORTING;
    public boolean API_ENABLED;
    public boolean VERBOSE;
    public boolean ROLLBACK_ITEMS;
    public boolean ROLLBACK_ENTITIES;
    public boolean SKIP_GENERIC_DATA;
    public boolean BLOCK_PLACE;
    public boolean BLOCK_BREAK;
    public boolean NATURAL_BREAK;
    public boolean BLOCK_MOVEMENT;
    public boolean PISTONS;
    public boolean DISPENSERS;
    public boolean BLOCK_BURN;
    public boolean BLOCK_IGNITE;
    public boolean FIRE_EXTINGUISH;
    public boolean EXPLOSIONS;
    public boolean ENTITY_CHANGE;
    public boolean ENTITY_KILLS;
    public boolean ENTITY_SPAWNS;
    public boolean SIGN_TEXT;
    public boolean BUCKETS;
    public boolean LEAF_DECAY;
    public boolean TREE_GROWTH;
    public boolean MUSHROOM_GROWTH;
    public boolean VINE_GROWTH;
    public boolean SCULK_SPREAD;
    public boolean PORTALS;
    public boolean WATER_FLOW;
    public boolean LAVA_FLOW;
    public boolean LIQUID_TRACKING;
    public boolean ITEM_TRANSACTIONS;
    public boolean CONTAINER_TRANSACTIONS;
    public boolean ITEM_DROPS;
    public boolean ITEM_PICKUPS;
    public boolean HOPPER_TRANSACTIONS;
    public boolean PLAYER_INTERACTIONS;
    public boolean PLAYER_MESSAGES;
    public boolean PLAYER_COMMANDS;
    public boolean PLAYER_SESSIONS;
    public boolean UNKNOWN_LOGGING;
    public boolean USERNAME_CHANGES;
    public boolean PLAYER_USERNAMES;
    public boolean WORLDEDIT;
    public int MAXIMUM_POOL_SIZE;
    public int MYSQL_PORT;
    public int POSTGRES_PORT;
    public int DEFAULT_RADIUS;
    public int MAX_RADIUS;
    public int LOOKUP_ROWS;

    static {
        DEFAULT_VALUES.put("database-type", "postgresql");
        DEFAULT_VALUES.put("table-prefix", "hp_");
        DEFAULT_VALUES.put("mysql-host", "127.0.0.1");
        DEFAULT_VALUES.put("mysql-port", "3306");
        DEFAULT_VALUES.put("mysql-database", "database");
        DEFAULT_VALUES.put("mysql-username", "root");
        DEFAULT_VALUES.put("mysql-password", "");
        DEFAULT_VALUES.put("timescaledb-hot-window", "auto");
        DEFAULT_VALUES.put("postgresql-host", "127.0.0.1");
        DEFAULT_VALUES.put("postgresql-port", "5432");
        DEFAULT_VALUES.put("postgresql-database", "hyperprotect");
        DEFAULT_VALUES.put("postgresql-schema", "public");
        DEFAULT_VALUES.put("postgresql-username", "hyperprotect");
        DEFAULT_VALUES.put("postgresql-password", "");
        DEFAULT_VALUES.put("postgresql-sslmode", "prefer");
        DEFAULT_VALUES.put("language", "zh-cn");
        DEFAULT_VALUES.put("auto-purge", "false");
        DEFAULT_VALUES.put("check-updates", "false");
        DEFAULT_VALUES.put("error-reporting", "true");
        DEFAULT_VALUES.put("api-enabled", "true");
        DEFAULT_VALUES.put("verbose", "true");
        DEFAULT_VALUES.put("default-radius", "10");
        DEFAULT_VALUES.put("max-radius", "100");
        DEFAULT_VALUES.put("lookup-rows", "8");
        DEFAULT_VALUES.put("rollback-items", "true");
        DEFAULT_VALUES.put("rollback-entities", "true");
        DEFAULT_VALUES.put("skip-generic-data", "true");
        DEFAULT_VALUES.put("block-place", "true");
        DEFAULT_VALUES.put("block-break", "true");
        DEFAULT_VALUES.put("natural-break", "true");
        DEFAULT_VALUES.put("block-movement", "true");
        DEFAULT_VALUES.put("pistons", "true");
        DEFAULT_VALUES.put("dispensers", "true");
        DEFAULT_VALUES.put("block-burn", "true");
        DEFAULT_VALUES.put("block-ignite", "true");
        DEFAULT_VALUES.put("fire-extinguish", "false");
        DEFAULT_VALUES.put("explosions", "true");
        DEFAULT_VALUES.put("entity-change", "true");
        DEFAULT_VALUES.put("entity-kills", "true");
        DEFAULT_VALUES.put("entity-spawns", "true");
        DEFAULT_VALUES.put("sign-text", "true");
        DEFAULT_VALUES.put("buckets", "true");
        DEFAULT_VALUES.put("leaf-decay", "false");
        DEFAULT_VALUES.put("tree-growth", "false");
        DEFAULT_VALUES.put("mushroom-growth", "false");
        DEFAULT_VALUES.put("vine-growth", "false");
        DEFAULT_VALUES.put("sculk-spread", "false");
        DEFAULT_VALUES.put("portals", "true");
        DEFAULT_VALUES.put("water-flow", "false");
        DEFAULT_VALUES.put("lava-flow", "true");
        DEFAULT_VALUES.put("liquid-tracking", "true");
        DEFAULT_VALUES.put("item-transactions", "true");
        DEFAULT_VALUES.put("item-drops", "true");
        DEFAULT_VALUES.put("item-pickups", "true");
        DEFAULT_VALUES.put("hopper-transactions", "false");
        DEFAULT_VALUES.put("player-interactions", "true");
        DEFAULT_VALUES.put("player-messages", "false");
        DEFAULT_VALUES.put("player-commands", "false");
        DEFAULT_VALUES.put("player-sessions", "false");
        DEFAULT_VALUES.put("username-changes", "true");
        DEFAULT_VALUES.put("worldedit", "true");

        HEADERS.put("database-type", new String[] { "# 数据库引擎：timescaledb | postgresql | mysql" });
        HEADERS.put("timescaledb-hot-window", new String[] { "# TimescaleDB 转冷压缩（不删历史）：auto 或固定期限，如 12h、3d" });
        HEADERS.put("table-prefix", new String[] { "# 数据表前缀" });
        HEADERS.put("mysql-host", new String[] { "# MySQL / MariaDB 连接（密码留空时读取环境变量 HYPERPROTECT_MYSQL_PASSWORD）" });
        HEADERS.put("postgresql-host", new String[] { "# PostgreSQL / TimescaleDB 连接（密码留空时读取环境变量 HYPERPROTECT_PG_PASSWORD）" });
        HEADERS.put("language", new String[] { "# 语言：zh-cn | zh-tw | en" });
        HEADERS.put("auto-purge", new String[] { "# 自动清理过期数据（如 30d、90d、12w、6mo；false 关闭）" });
        HEADERS.put("check-updates", new String[] { "# 启动检查更新" });
        HEADERS.put("error-reporting", new String[] { "# 本地记录详细异常堆栈" });
        HEADERS.put("api-enabled", new String[] { "# 启用 CoreProtectAPI" });
        HEADERS.put("verbose", new String[] { "# 回滚与还原时默认显示详细进度" });
        HEADERS.put("default-radius", new String[] { "# 回滚与还原默认半径（0 表示不补默认半径）" });
        HEADERS.put("max-radius", new String[] { "# 单次命令最大半径（0 表示不限）" });
        HEADERS.put("lookup-rows", new String[] { "# 查询每页条数（1 ~ 20）" });
        HEADERS.put("rollback-items", new String[] { "# 回滚容器内物品变更" });
        HEADERS.put("rollback-entities", new String[] { "# 回滚实体击杀与玩家生成实体" });
        HEADERS.put("skip-generic-data", new String[] { "# 跳过无意义自然数据（如僵尸白天自燃）" });
        HEADERS.put("block-place", new String[] { "# 玩家放置方块" });
        HEADERS.put("block-break", new String[] { "# 玩家破坏方块" });
        HEADERS.put("natural-break", new String[] { "# 支撑方块破坏引发的自然脱落（门/床/牌子/火把回滚需开启）" });
        HEADERS.put("block-movement", new String[] { "# 重力方块下落移动（沙子/沙砾/混凝土粉末）" });
        HEADERS.put("pistons", new String[] { "# 活塞推动方块" });
        HEADERS.put("dispensers", new String[] { "# 发射器放置与移除方块/液体" });
        HEADERS.put("block-burn", new String[] { "# 火焰烧毁方块" });
        HEADERS.put("block-ignite", new String[] { "# 火焰蔓延引燃方块" });
        HEADERS.put("fire-extinguish", new String[] { "# 火焰自然熄灭" });
        HEADERS.put("explosions", new String[] { "# 爆炸破坏方块" });
        HEADERS.put("entity-change", new String[] { "# 实体更改方块（细分见下方 logging.entity-change）" });
        HEADERS.put("entity-kills", new String[] { "# 实体死亡与击杀（细分见下方 logging.mob-farms）" });
        HEADERS.put("entity-spawns", new String[] { "# 玩家放置或生成实体" });
        HEADERS.put("sign-text", new String[] { "# 告示牌文字、颜色与涂蜡" });
        HEADERS.put("buckets", new String[] { "# 桶放置与回收水/岩浆/细雪" });
        HEADERS.put("leaf-decay", new String[] { "# 树叶自然腐烂" });
        HEADERS.put("tree-growth", new String[] { "# 树木生长" });
        HEADERS.put("mushroom-growth", new String[] { "# 蘑菇生长" });
        HEADERS.put("vine-growth", new String[] { "# 藤蔓、竹子、海带、紫颂花蔓延生长" });
        HEADERS.put("sculk-spread", new String[] { "# 幽匿蔓延" });
        HEADERS.put("portals", new String[] { "# 传送门生成" });
        HEADERS.put("water-flow", new String[] { "# 水流扩散" });
        HEADERS.put("lava-flow", new String[] { "# 岩浆流动" });
        HEADERS.put("liquid-tracking", new String[] { "# 液体源头归因到倒液玩家" });
        HEADERS.put("item-transactions", new String[] { "# 玩家存取容器物品" });
        HEADERS.put("item-drops", new String[] { "# 玩家丢弃物品" });
        HEADERS.put("item-pickups", new String[] { "# 玩家拾取物品" });
        HEADERS.put("hopper-transactions", new String[] { "# 漏斗/投掷器容器间传物（细分见下方 logging.hopper-*）" });
        HEADERS.put("player-interactions", new String[] { "# 玩家方块与实体交互" });
        HEADERS.put("player-messages", new String[] { "# 玩家聊天消息" });
        HEADERS.put("player-commands", new String[] { "# 玩家指令（自动脱敏密码类指令）" });
        HEADERS.put("player-sessions", new String[] { "# 玩家登录与登出" });
        HEADERS.put("username-changes", new String[] { "# 玩家改名历史" });
        HEADERS.put("worldedit", new String[] { "# WorldEdit / FAWE 选区修改" });
    }

    private void readValues() {
        this.ENABLE_SSL = this.getBoolean("enable-ssl", false);
        this.MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL = this.getBoolean("mysql-allow-public-key-retrieval", false);
        this.HOVER_EVENTS = this.getBoolean("hover-events", true);
        this.DATABASE_LOCK = this.getBoolean("database-lock", true);
        this.LOG_CANCELLED_CHAT = this.getBoolean("log-cancelled-chat", true);
        this.HOPPER_FILTER_META = this.getBoolean("hopper-filter-meta", false);
        this.DUPLICATE_SUPPRESSION = this.getBoolean("duplicate-suppression", true);
        this.EXCLUDE_TNT = this.getBoolean("exclude-tnt", false);
        this.NETWORK_DEBUG = this.getBoolean("network-debug", false);
        this.UNKNOWN_LOGGING = this.getBoolean("unknown-logging", false);
        this.MAXIMUM_POOL_SIZE = this.getInt("maximum-pool-size", 10);
        this.DATABASE_TYPE = this.getString("database-type");
        this.MYSQL = this.getBoolean("use-mysql");
        this.PREFIX = this.getString("table-prefix");
        this.MYSQL_HOST = this.getString("mysql-host");
        int mysqlPort = this.getInt("mysql-port", 3306);
        this.MYSQL_PORT = (mysqlPort < 1 || mysqlPort > 65535) ? 3306 : mysqlPort;
        this.MYSQL_DATABASE = this.getString("mysql-database");
        this.MYSQL_USERNAME = this.getCredentialString("mysql-username");
        this.MYSQL_PASSWORD = this.getCredentialString("mysql-password");
        this.TIMESCALE_HOT_WINDOW_SECONDS = WindowSetting.parse("timescaledb-hot-window", this.getString("timescaledb-hot-window", "auto"), 3600, 365 * 86400);
        this.POSTGRES_HOST = this.getString("postgresql-host");
        int postgresPort = this.getInt("postgresql-port", 5432);
        this.POSTGRES_PORT = (postgresPort < 1 || postgresPort > 65535) ? 5432 : postgresPort;
        this.POSTGRES_DATABASE = this.getString("postgresql-database");
        this.POSTGRES_SCHEMA = this.getString("postgresql-schema", "public");
        this.POSTGRES_USERNAME = this.getCredentialString("postgresql-username");
        String envPgPassword = System.getenv("HYPERPROTECT_PG_PASSWORD");
        if (envPgPassword == null || envPgPassword.isEmpty()) {
            envPgPassword = System.getenv("COREPROTECT_PG_PASSWORD");
        }
        this.POSTGRES_PASSWORD = (envPgPassword != null && !envPgPassword.isEmpty())
                ? envPgPassword
                : this.getCredentialString("postgresql-password");
        this.POSTGRES_SSL_MODE = this.getString("postgresql-sslmode", "prefer");
        this.LANGUAGE = this.getString("language");
        this.AUTO_PURGE = this.getString("auto-purge");
        this.AUTO_PURGE_TIME = this.getString("auto-purge-time");
        this.CHECK_UPDATES = this.getBoolean("check-updates");
        this.ERROR_REPORTING = this.getBoolean("error-reporting");
        this.API_ENABLED = this.getBoolean("api-enabled");
        this.VERBOSE = this.getBoolean("verbose");
        this.DEFAULT_RADIUS = this.getInt("default-radius");
        this.MAX_RADIUS = this.getInt("max-radius");
        this.LOOKUP_ROWS = clampLookupRows(this.getInt("lookup-rows", DEFAULT_LOOKUP_ROWS));
        this.ROLLBACK_ITEMS = this.getBoolean("rollback-items");
        this.ROLLBACK_ENTITIES = this.getBoolean("rollback-entities");
        this.SKIP_GENERIC_DATA = this.getBoolean("skip-generic-data");
        this.BLOCK_PLACE = this.getBoolean("block-place");
        this.BLOCK_BREAK = this.getBoolean("block-break");
        this.NATURAL_BREAK = this.getBoolean("natural-break");
        this.BLOCK_MOVEMENT = this.getBoolean("block-movement");
        this.PISTONS = this.getBoolean("pistons");
        this.DISPENSERS = this.getBoolean("dispensers");
        this.BLOCK_BURN = this.getBoolean("block-burn");
        this.BLOCK_IGNITE = this.getBoolean("block-ignite");
        this.FIRE_EXTINGUISH = this.getBoolean("fire-extinguish");
        this.EXPLOSIONS = this.getBoolean("explosions");
        this.ENTITY_CHANGE = this.getBoolean("entity-change");
        this.ENTITY_KILLS = this.getBoolean("entity-kills");
        this.ENTITY_SPAWNS = this.getBoolean("entity-spawns");
        this.SIGN_TEXT = this.getBoolean("sign-text");
        this.BUCKETS = this.getBoolean("buckets");
        this.LEAF_DECAY = this.getBoolean("leaf-decay");
        this.TREE_GROWTH = this.getBoolean("tree-growth");
        this.MUSHROOM_GROWTH = this.getBoolean("mushroom-growth");
        this.VINE_GROWTH = this.getBoolean("vine-growth");
        this.SCULK_SPREAD = this.getBoolean("sculk-spread");
        this.PORTALS = this.getBoolean("portals");
        this.WATER_FLOW = this.getBoolean("water-flow");
        this.LAVA_FLOW = this.getBoolean("lava-flow");
        this.LIQUID_TRACKING = this.getBoolean("liquid-tracking");
        this.ITEM_TRANSACTIONS = this.getBoolean("item-transactions");
        this.CONTAINER_TRANSACTIONS = this.getBooleanAny(true, "container-transactions", "item-transactions");
        this.ITEM_DROPS = this.getBoolean("item-drops");
        this.ITEM_PICKUPS = this.getBoolean("item-pickups");
        this.HOPPER_TRANSACTIONS = this.getBoolean("hopper-transactions");
        this.PLAYER_INTERACTIONS = this.getBoolean("player-interactions");
        this.PLAYER_MESSAGES = this.getBoolean("player-messages");
        this.PLAYER_COMMANDS = this.getBoolean("player-commands");
        this.PLAYER_SESSIONS = this.getBoolean("player-sessions");
        this.PLAYER_USERNAMES = this.getBooleanAny(true, "player-usernames", "username-changes");
        this.USERNAME_CHANGES = this.PLAYER_USERNAMES;
        this.WORLDEDIT = this.getBoolean("worldedit");
    }

    public static void init() throws IOException {
        parseConfig(loadFiles(ConfigFile.CONFIG));
        // pass variables to ConfigFile.parseConfig(ConfigFile.loadFiles());
    }

    public static Config getGlobal() {
        return global;
    }

    public static Set<String> usedKeys() {
        final Set<String> keys = new LinkedHashSet<>(DEFAULT_VALUES.size() + HIDDEN_KEYS.size());
        for (final String key : DEFAULT_VALUES.keySet()) {
            keys.add(normalizeKey(key));
        }
        for (final String key : HIDDEN_KEYS) {
            keys.add(normalizeKey(key));
        }
        return Collections.unmodifiableSet(keys);
    }

    private static String normalizeKey(final String key) {
        return key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    }

    private static String normalizeWorldKey(final String key) {
        return normalizeKey(key);
    }

    private static boolean isBlank(final String value) {
        return value == null || value.isBlank();
    }

    static boolean parseBoolean(final String raw, final boolean defaultValue) {
        if (isBlank(raw)) {
            return defaultValue;
        }
        final String normalized = raw.strip().toLowerCase(Locale.ROOT);
        return normalized.equals("true")
                || normalized.equals("t")
                || normalized.equals("1")
                || normalized.equals("yes")
                || normalized.equals("y");
    }

    TablePrefix validatedTablePrefix() {
        // A missing option takes the default; an explicitly blank option is a configuration error.
        String configured = getRawOption("table-prefix");
        return TablePrefix.of(configured != null && configured.isBlank() ? configured : PREFIX);
    }

    String getRawOption(final String key) {
        return this.config.get(normalizeKey(key));
    }

    // returns a world specific config if it exists, otherwise the global config
    public static Config getConfig(final World world) {
        if (world == null || (CONFIG_BY_WORLD_NAME.isEmpty() && EXACT_CONFIG_BY_WORLD_NAME.isEmpty())) {
            return getGlobal();
        }

        final Config byName = findConfig(world.getName());
        if (byName != null) {
            return byName;
        }

        if (world instanceof Keyed) {
            try {
                final NamespacedKey worldKey = ((Keyed) world).getKey();
                if (worldKey != null) {
                    final Config byKey = findConfig(worldKey.toString());
                    if (byKey != null) {
                        return byKey;
                    }
                }
            }
            catch (RuntimeException | LinkageError ignored) {
            }
        }

        return getGlobal();
    }

    public static int clampLookupRows(final int rows) {
        return Math.max(MIN_LOOKUP_ROWS, Math.min(MAX_LOOKUP_ROWS, rows));
    }

    public int lookupRowsPerPage() {
        if (this.LOOKUP_ROWS <= 0) {
            return DEFAULT_LOOKUP_ROWS;
        }
        return Math.max(MIN_LOOKUP_ROWS, Math.min(MAX_LOOKUP_ROWS, this.LOOKUP_ROWS));
    }

    public static int lookupRows(final Config config) {
        if (config == null || config.LOOKUP_ROWS <= 0) {
            return DEFAULT_LOOKUP_ROWS;
        }
        return clampLookupRows(config.LOOKUP_ROWS);
    }

    public static int lookupRows(final World world) {
        Config config = world != null ? getConfig(world) : null;
        if (config == null) {
            config = getGlobal();
        }
        return lookupRows(config);
    }

    public static Config getConfig(final String worldName) {
        final Config match = findConfig(worldName);
        return match != null ? match : getGlobal();
    }

    private static Config findConfig(final String worldName) {
        if (CONFIG_BY_WORLD_NAME.isEmpty() && EXACT_CONFIG_BY_WORLD_NAME.isEmpty()) {
            return null;
        }

        final String key = normalizeWorldKey(worldName);
        if (key.isEmpty()) {
            return null;
        }

        final Config exactMatch = findConfigInMap(EXACT_CONFIG_BY_WORLD_NAME, worldName);
        if (exactMatch != null) {
            return exactMatch;
        }

        return findConfigInMap(CONFIG_BY_WORLD_NAME, key);
    }

    private static Config findConfigInMap(final Map<String, Config> configMap, final String key) {
        if (configMap.isEmpty() || key == null || key.isEmpty()) {
            return null;
        }

        final Config exactMatch = configMap.get(key);
        if (exactMatch != null) {
            return exactMatch;
        }

        final String sanitized = key.replace(':', '_');
        if (!sanitized.equals(key)) {
            final Config sanitizedMatch = configMap.get(sanitized);
            if (sanitizedMatch != null) {
                return sanitizedMatch;
            }
        }

        final String slashSanitized = sanitized.replace('/', '_');
        if (!slashSanitized.equals(sanitized)) {
            final Config slashSanitizedMatch = configMap.get(slashSanitized);
            if (slashSanitizedMatch != null) {
                return slashSanitizedMatch;
            }
        }

        final int namespaceSplit = key.indexOf(':');
        if (namespaceSplit >= 0 && namespaceSplit + 1 < key.length()) {
            final String stripped = key.substring(namespaceSplit + 1);
            final Config strippedMatch = configMap.get(stripped);
            if (strippedMatch != null) {
                return strippedMatch;
            }

            final String strippedSlashSanitized = stripped.replace('/', '_');
            if (!strippedSlashSanitized.equals(stripped)) {
                final Config strippedSlashMatch = configMap.get(strippedSlashSanitized);
                if (strippedSlashMatch != null) {
                    return strippedSlashMatch;
                }
            }
        }

        return null;
    }

    public Config() {
        this.config = new LinkedHashMap<>();
    }

    public void setDefaults(final Config defaults) {
        this.defaults = defaults;
    }

    private String getOwnExactConfigured(final String normalizedKey) {
        final String configured = this.config.get(normalizedKey);
        return (configured == null || configured.isEmpty()) ? null : configured;
    }

    private String getExactConfigured(final String normalizedKey) {
        final String configured = this.getOwnExactConfigured(normalizedKey);
        if (configured != null) {
            return configured;
        }
        return this.defaults != null ? this.defaults.getExactConfigured(normalizedKey) : null;
    }

    private String getCredentialString(final String key) {
        final String normalizedKey = normalizeKey(key);
        final String configured = this.getExactConfigured(normalizedKey);
        if (configured != null) {
            return configured;
        }
        final String defaultValue = DEFAULT_VALUES.get(normalizedKey);
        return defaultValue != null ? defaultValue : "";
    }

    private String getOwnConfigured(final String normalizedKey) {
        final String configured = this.config.get(normalizedKey);
        return isBlank(configured) ? null : configured;
    }

    private String getConfigured(final String normalizedKey) {
        final String configured = this.getOwnConfigured(normalizedKey);
        if (configured != null) {
            return configured;
        }
        return this.defaults != null ? this.defaults.getConfigured(normalizedKey) : null;
    }

    private String getAnyConfigured(final String primary, final String... aliases) {
        final String primaryConfigured = this.getOwnConfigured(primary);
        if (primaryConfigured != null) {
            return primaryConfigured;
        }
        if (aliases != null) {
            for (final String alias : aliases) {
                final String aliasConfigured = this.getOwnConfigured(normalizeKey(alias));
                if (aliasConfigured != null) {
                    return aliasConfigured;
                }
            }
        }
        return this.defaults != null ? this.defaults.getAnyConfigured(primary, aliases) : null;
    }

    private String get(final String key) {
        final String normalizedKey = normalizeKey(key);
        final String configured = this.getConfigured(normalizedKey);
        return configured != null ? configured : DEFAULT_VALUES.get(normalizedKey);
    }

    private boolean getBoolean(final String key) {
        return parseBoolean(this.get(key), false);
    }

    private boolean getBoolean(final String key, final boolean dfl) {
        return parseBoolean(this.get(key), dfl);
    }

    private boolean getBooleanAny(final boolean dfl, final String primaryKey, final String... aliases) {
        final String primary = normalizeKey(primaryKey);
        final String configured = this.getAnyConfigured(primary, aliases);
        if (configured != null) {
            return parseBoolean(configured, dfl);
        }
        final String primaryDefault = DEFAULT_VALUES.get(primary);
        if (!isBlank(primaryDefault)) {
            return parseBoolean(primaryDefault, dfl);
        }
        if (aliases != null) {
            for (final String alias : aliases) {
                final String aliasDefault = DEFAULT_VALUES.get(normalizeKey(alias));
                if (!isBlank(aliasDefault)) {
                    return parseBoolean(aliasDefault, dfl);
                }
            }
        }
        return dfl;
    }

    private int getInt(final String key) {
        return this.getInt(key, 0);
    }

    private int getInt(final String key, final int dfl) {
        String configured = this.get(key);

        if (configured == null) {
            return dfl;
        }

        String trimmed = configured.strip();
        if (trimmed.isEmpty()) {
            return dfl;
        }

        try {
            return Integer.parseInt(trimmed);
        }
        catch (NumberFormatException e) {
            return dfl;
        }
    }

    private String getString(final String key) {
        return this.getString(key, "");
    }

    private String getString(final String key, final String dfl) {
        final String configured = this.get(key);
        if (isBlank(configured)) {
            return dfl;
        }
        return configured.strip();
    }

    private String getStringAny(final String dfl, final String primaryKey, final String... aliases) {
        final String primary = normalizeKey(primaryKey);
        final String configured = this.getAnyConfigured(primary, aliases);
        if (configured != null) {
            return configured.strip();
        }
        final String primaryDefault = DEFAULT_VALUES.get(primary);
        if (!isBlank(primaryDefault)) {
            return primaryDefault.strip();
        }
        if (aliases != null) {
            for (final String alias : aliases) {
                final String aliasDefault = DEFAULT_VALUES.get(normalizeKey(alias));
                if (!isBlank(aliasDefault)) {
                    return aliasDefault.strip();
                }
            }
        }
        return dfl;
    }

    public void clearConfig() {
        this.config.clear();
    }

    public boolean hasOption(String key) {
        return this.config.containsKey(normalizeKey(key));
    }

    public void loadDefaults() {
        this.clearConfig();
        this.readValues();
    }

    public void load(final InputStream in) throws IOException {
        // if we fail reading, we will not corrupt our current config.
        final Map<String, String> newConfig = new LinkedHashMap<>(this.config.size());
        ConfigFile.load(in, newConfig, false);

        this.clearConfig();
        this.config.putAll(newConfig);

        this.readValues();
    }

    private static Map<String, byte[]> loadFiles(String fileName) throws IOException {
        final CoreProtect plugin = CoreProtect.getInstance();
        return loadFiles(plugin.getDataFolder(), fileName);
    }

    static Map<String, byte[]> loadFiles(final File configFolder, final String fileName) throws IOException {
        if (!configFolder.exists()) {
            configFolder.mkdirs();
        }

        final Map<String, byte[]> map = new LinkedHashMap<>();
        final File globalFile = new File(configFolder, fileName);

        if (globalFile.exists()) {
            // we always add options to the global config
            final byte[] data = Files.readAllBytes(globalFile.toPath());
            map.put("config", data);

            // can't modify GLOBAL, we're likely off-main here
            final Config temp = new Config();
            temp.load(new ByteArrayInputStream(data));
            temp.addMissingOptions(globalFile);
        }
        else {
            final Config temp = new Config();
            temp.loadDefaults();
            temp.addMissingOptions(globalFile);
            map.put("config", Files.readAllBytes(globalFile.toPath()));
        }

        final File[] worldConfigFiles = configFolder.listFiles(
                (File file) -> file.isFile() && !file.getName().startsWith(".") && file.getName().toLowerCase(Locale.ROOT).endsWith(".yml"));
        if (worldConfigFiles != null) {
            Arrays.sort(worldConfigFiles, Comparator.comparing(File::getName));
            for (final File worldConfigFile : worldConfigFiles) {
                final String name = worldConfigFile.getName();
                if (name.equalsIgnoreCase(fileName) || name.equalsIgnoreCase(ConfigFile.CONFIG) || name.equalsIgnoreCase(ConfigFile.LANGUAGE)) {
                    continue;
                }

                final String rawWorldName = name.substring(0, name.length() - ".yml".length());
                final String worldKey = normalizeWorldKey(rawWorldName);
                if (worldKey.isEmpty() || worldKey.equals("config") || worldKey.equals("language")) {
                    continue;
                }

                map.put(rawWorldName, Files.readAllBytes(worldConfigFile.toPath()));
            }
        }

        return map;
    }

    static void loadFromDirectory(final File configFolder) throws IOException {
        applyParsedConfig(loadFiles(configFolder, ConfigFile.CONFIG));
    }

    // this should only be called on the main thread
    private static void parseConfig(final Map<String, byte[]> data) {
        if (!Bukkit.isPrimaryThread()) {
            // we call reloads asynchronously
            // for now this solution is good enough to ensure we only modify on the main thread
            final CompletableFuture<Void> complete = new CompletableFuture<>();
            final CompletableFuture<Void> shutdown = Consumer.databaseReloadShutdownSignal();

            Scheduler.runTask(CoreProtect.getInstance(), () -> {
                if (shutdown.isDone()) {
                    return;
                }
                try {
                    applyParsedConfig(data);
                }
                catch (final Throwable thr) {
                    if (thr instanceof ThreadDeath) {
                        throw (ThreadDeath) thr;
                    }
                    complete.completeExceptionally(thr);
                    return;
                }
                complete.complete(null);
            });

            CompletableFuture.anyOf(complete, shutdown).join();
            if (!complete.isDone()) {
                complete.cancel(false);
                throw new CancellationException("Configuration reload cancelled for shutdown");
            }
            complete.join();
            return;
        }

        applyParsedConfig(data);
    }

    static void applyParsedConfig(final Map<String, byte[]> data) {
        final Config newGlobal = new Config();
        // we need to load global first since it is used for config defaults
        final byte[] defaultData = data.get("config");
        if (defaultData != null) {
            try {
                newGlobal.load(new ByteArrayInputStream(defaultData));
                if (newGlobal.hasOption("scheduled-cleanup")) {
                    // The legacy scalar loader deliberately ignores nested YAML. Read the same global
                    // snapshot separately, never a world override or a potentially newer disk copy.
                    newGlobal.SCHEDULED_CLEANUP = CleanupSettings.parse(new String(defaultData, StandardCharsets.UTF_8),
                            Logger.getLogger("HyperProtect")::warning);
                }
            }
            catch (final IOException ex) {
                throw new RuntimeException(ex); // shouldn't happen
            }
        }
        else {
            newGlobal.loadDefaults();
        }

        final Map<String, Config> exactWorldConfigs = new HashMap<>();
        final Map<String, Config> worldConfigs = new HashMap<>();
        final List<Map.Entry<String, byte[]>> sortedEntries = new ArrayList<>(data.entrySet());
        sortedEntries.sort(Map.Entry.comparingByKey());
        for (final Map.Entry<String, byte[]> entry : sortedEntries) {
            final String rawWorldName = entry.getKey();
            final String worldName = normalizeWorldKey(rawWorldName);
            if (worldName.isEmpty() || worldName.equals("config")) {
                continue;
            }

            final byte[] fileData = entry.getValue();
            final Config config = new Config();
            config.setDefaults(newGlobal);

            try {
                config.load(new ByteArrayInputStream(fileData));
            }
            catch (final IOException ex) {
                throw new RuntimeException(ex); // shouldn't happen
            }

            exactWorldConfigs.put(rawWorldName, config);
            worldConfigs.putIfAbsent(worldName, config);
        }

        global = newGlobal;
        // Replace entries instead of clearing first, so a configured world never reads the global config mid reload
        EXACT_CONFIG_BY_WORLD_NAME.putAll(exactWorldConfigs);
        EXACT_CONFIG_BY_WORLD_NAME.keySet().retainAll(exactWorldConfigs.keySet());
        CONFIG_BY_WORLD_NAME.putAll(worldConfigs);
        CONFIG_BY_WORLD_NAME.keySet().retainAll(worldConfigs.keySet());
    }

    public void addMissingOptions(final File file) throws IOException {
        final boolean writeHeader = !file.exists() || file.length() == 0;
        if (writeHeader) {
            try (InputStream bundled = Config.class.getResourceAsStream("/config.yml")) {
                if (bundled != null) {
                    String template = new String(bundled.readAllBytes(), StandardCharsets.UTF_8);
                    if (!template.isBlank()) {
                        if (file.getParentFile() != null) {
                            file.getParentFile().mkdirs();
                        }
                        Files.writeString(file.toPath(), template, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                        return;
                    }
                }
            }
        }

        StringBuilder additions = new StringBuilder();
        if (writeHeader) {
            additions.append(DEFAULT_FILE_HEADER).append(LINE_SEPARATOR);
        }

        for (Map.Entry<String, String> entry : DEFAULT_VALUES.entrySet()) {
            String key = entry.getKey();
            if (this.config.get(key) != null || key.equals("auto-purge") && VersionUtils.isCommunityEdition()) {
                continue;
            }

            String defaultValue = entry.getValue();
            if (key.equals("database-type") && !writeHeader && this.getBoolean("use-mysql")) {
                defaultValue = "mysql";
            }

            String[] header = HEADERS.get(key);
            if (header != null) {
                additions.append(LINE_SEPARATOR);
                for (String headerLine : header) {
                    additions.append(headerLine).append(LINE_SEPARATOR);
                }
            }

            additions.append(key).append(": ").append(defaultValue).append(LINE_SEPARATOR);
        }

        if (writeHeader) {
            additions.append(LINE_SEPARATOR)
                    .append("# 内存").append(LINE_SEPARATOR)
                    .append("memory:").append(LINE_SEPARATOR)
                    .append("  profile: auto").append(LINE_SEPARATOR)
                    .append("  queue: auto").append(LINE_SEPARATOR)
                    .append("  disk-spill: auto").append(LINE_SEPARATOR)
                    .append("  cache: auto").append(LINE_SEPARATOR)
                    .append("  dedup-cache: auto").append(LINE_SEPARATOR)
                    .append(LINE_SEPARATOR)
                    .append("# 机器与生物细粒度开关").append(LINE_SEPARATOR)
                    .append("logging:").append(LINE_SEPARATOR)
                    .append("  hopper-container-transfer: false").append(LINE_SEPARATOR)
                    .append("  hopper-pickup: false").append(LINE_SEPARATOR)
                    .append("  hopper-pickup-keep-player-drops: true").append(LINE_SEPARATOR)
                    .append("  hopper-pickup-keep-valuable-meta: true").append(LINE_SEPARATOR)
                    .append("  dispenser-bonemeal: false").append(LINE_SEPARATOR)
                    .append("  dispenser-shear: false").append(LINE_SEPARATOR)
                    .append("  copper-golem-transactions: false").append(LINE_SEPARATOR)
                    .append("  crafter-transactions: false").append(LINE_SEPARATOR)
                    .append("  furnace-transactions: false").append(LINE_SEPARATOR)
                    .append("  cobble-generator: false").append(LINE_SEPARATOR)
                    .append("  frost-walker: false").append(LINE_SEPARATOR)
                    .append("  sponge-absorb: true").append(LINE_SEPARATOR)
                    .append("  cauldron-change: true").append(LINE_SEPARATOR)
                    .append("  cauldron-natural-change: false").append(LINE_SEPARATOR)
                    .append("  player-block-modify: true").append(LINE_SEPARATOR)
                    .append("  bucket-entity: true").append(LINE_SEPARATOR)
                    .append("  indirect-player-attribution: true").append(LINE_SEPARATOR)
                    .append("  explosion-player-attribution: false").append(LINE_SEPARATOR)
                    .append("  liquid-tracking-max-age-seconds: 120").append(LINE_SEPARATOR)
                    .append("  fire-tracking-max-age-seconds: 120").append(LINE_SEPARATOR)
                    .append("  entity-change:").append(LINE_SEPARATOR)
                    .append("    wither-block-change: true").append(LINE_SEPARATOR)
                    .append("    enderdragon: true").append(LINE_SEPARATOR)
                    .append("    enderman: false").append(LINE_SEPARATOR)
                    .append("    villager-farming: false").append(LINE_SEPARATOR)
                    .append("    sheep-grazing: false").append(LINE_SEPARATOR)
                    .append("    fox-berries: false").append(LINE_SEPARATOR)
                    .append("    snowman-snow: false").append(LINE_SEPARATOR)
                    .append("    ravager-zombie-silverfish: true").append(LINE_SEPARATOR)
                    .append("    boat-lily-pad: false").append(LINE_SEPARATOR)
                    .append("  mob-farms:").append(LINE_SEPARATOR)
                    .append("    entity-kills-environmental: false").append(LINE_SEPARATOR)
                    .append("    mob-farm-kills: true").append(LINE_SEPARATOR)
                    .append("    mob-farm-spawns: false").append(LINE_SEPARATOR)
                    .append("    mob-farm-drops-pickup: false").append(LINE_SEPARATOR)
                    .append("    protect-equipped-mobs: true").append(LINE_SEPARATOR)
                    .append(LINE_SEPARATOR)
                    .append("# 机器容器合并（x9999）与连点去重").append(LINE_SEPARATOR)
                    .append("farm-control:").append(LINE_SEPARATOR)
                    .append("  enabled: true").append(LINE_SEPARATOR)
                    .append("  container-coalescing:").append(LINE_SEPARATOR)
                    .append("    enabled: true").append(LINE_SEPARATOR)
                    .append("    window-seconds: auto").append(LINE_SEPARATOR)
                    .append("    hot-summary-max-amount: 9999").append(LINE_SEPARATOR)
                    .append("  player-interaction-dedup:").append(LINE_SEPARATOR)
                    .append("    enabled: true").append(LINE_SEPARATOR)
                    .append("  rules:").append(LINE_SEPARATOR)
                    .append("    machine-container:").append(LINE_SEPARATOR)
                    .append("      mode: enforce").append(LINE_SEPARATOR)
                    .append("      action: COALESCE").append(LINE_SEPARATOR);
        }

        if (additions.length() > 0) {
            Files.writeString(file.toPath(), additions, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
