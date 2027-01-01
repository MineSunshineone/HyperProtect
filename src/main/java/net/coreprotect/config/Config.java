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
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.VersionUtils;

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
            "container-transactions",
            "player-usernames");
    private static final Map<String, Config> EXACT_CONFIG_BY_WORLD_NAME = new ConcurrentHashMap<>();
    private static final Map<String, Config> CONFIG_BY_WORLD_NAME = new ConcurrentHashMap<>();
    private static final String DEFAULT_FILE_HEADER = "# HyperProtect Configuration";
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
    public int TIMESCALE_BLOCK_TARGET_MIB;
    public int POSTGRES_REPACK_MAX_MIB;
    public boolean MYSQL_INDEX_MAINTENANCE;
    public boolean TIMESCALE_INDEX_MAINTENANCE;
    public ColdChunkMergePolicy TIMESCALE_COLD_MERGE; // null when disabled
    public String POSTGRES_HOST;
    public String POSTGRES_DATABASE;
    public String POSTGRES_SCHEMA;
    public String POSTGRES_USERNAME;
    public String POSTGRES_PASSWORD;
    public String POSTGRES_SSL_MODE;
    public boolean POSTGRES_ASYNC_COMMIT = true;
    public String LANGUAGE;
    public String AUTO_PURGE;
    public String AUTO_PURGE_TIME;
    public long AUTO_PURGE_RETENTION_SECONDS;
    public AutoPurgePolicy AUTO_PURGE_POLICY = AutoPurgePolicy.DEFAULT;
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
    public boolean INSPECTOR_ACTION_BAR;
    public boolean ERROR_REPORTING;
    public boolean DEBUG_TIMING;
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
        DEFAULT_VALUES.put("database-type", "timescaledb");
        DEFAULT_VALUES.put("table-prefix", "hp_");
        DEFAULT_VALUES.put("mysql-host", "127.0.0.1");
        DEFAULT_VALUES.put("mysql-port", "3306");
        DEFAULT_VALUES.put("mysql-database", "database");
        DEFAULT_VALUES.put("mysql-username", "root");
        DEFAULT_VALUES.put("mysql-password", "");
        DEFAULT_VALUES.put("timescaledb-hot-window", "auto");
        DEFAULT_VALUES.put("timescaledb-block-target-mib", "0");
        DEFAULT_VALUES.put("postgres-repack-max-mib", "0");
        DEFAULT_VALUES.put("mysql-index-maintenance", "false");
        DEFAULT_VALUES.put("timescaledb-index-maintenance", "false");
        DEFAULT_VALUES.put("timescaledb-cold-merge", "false");
        DEFAULT_VALUES.put("timescaledb-cold-merge-after-days", "30");
        DEFAULT_VALUES.put("timescaledb-cold-merge-span-days", "7");
        DEFAULT_VALUES.put("timescaledb-cold-merge-hour-utc", "20");
        DEFAULT_VALUES.put("timescaledb-cold-merge-max-mib", "4096");
        DEFAULT_VALUES.put("postgresql-host", "127.0.0.1");
        DEFAULT_VALUES.put("postgresql-port", "5432");
        DEFAULT_VALUES.put("postgresql-database", "hyperprotect");
        DEFAULT_VALUES.put("postgresql-schema", "public");
        DEFAULT_VALUES.put("postgresql-username", "hyperprotect");
        DEFAULT_VALUES.put("postgresql-password", "");
        DEFAULT_VALUES.put("postgresql-sslmode", "prefer");
        DEFAULT_VALUES.put("postgres-async-commit", "true");
        DEFAULT_VALUES.put("language", "en");
        DEFAULT_VALUES.put("auto-purge", "false");
        DEFAULT_VALUES.put("auto-purge-time", "interval");
        DEFAULT_VALUES.put("auto-purge-tables", "all");
        DEFAULT_VALUES.put("auto-purge-world", "\"*\"");
        DEFAULT_VALUES.put("inspector-action-bar", "true");
        DEFAULT_VALUES.put("check-updates", "true");
        DEFAULT_VALUES.put("error-reporting", "true");
        DEFAULT_VALUES.put("debug-timing", "false");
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
        DEFAULT_VALUES.put("pistons", "false");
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
        DEFAULT_VALUES.put("lava-flow", "false");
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

        HEADERS.put("database-type", new String[] { "# Database engine: timescaledb | postgresql | mysql" });
        HEADERS.put("mysql-index-maintenance", new String[] { "# Enable online index creation on existing MySQL tables during a maintenance window." });
        HEADERS.put("timescaledb-index-maintenance", new String[] { "# Enable heavy compressed-index upgrades only during a maintenance window; writes may wait." });
        HEADERS.put("timescaledb-cold-merge", new String[] { "# Opt in to merging one group of old compressed block chunks in the UTC window." });
        HEADERS.put("timescaledb-cold-merge-after-days", new String[] { "# Minimum age of the newest edge of a cold group (days)." });
        HEADERS.put("timescaledb-cold-merge-span-days", new String[] { "# Target width of one full UTC/epoch-aligned group (2..28 days)." });
        HEADERS.put("timescaledb-cold-merge-hour-utc", new String[] { "# Maintenance hour in UTC (0..23; 20 = 04:00 UTC+8)." });
        HEADERS.put("timescaledb-cold-merge-max-mib", new String[] { "# Skip groups exceeding this recorded compressed input size (MiB); not a disk-space limit." });
        HEADERS.put("timescaledb-block-target-mib", new String[] { "# Opt in to sizing future 12h/24h block chunks with auto hot windows. 0 = off, 64..65536 MiB." });
        HEADERS.put("postgres-repack-max-mib", new String[] { "# Native PG19+ #optimize: repack at most one bloated heap. Requires pgstattuple and spare disk. 0 = off, 32..4096 MiB." });
        HEADERS.put("timescaledb-hot-window", new String[] { "# TimescaleDB compression window (history is preserved): auto (24h-7d, minimum 24h) or a fixed duration such as 24h, 3d" });
        HEADERS.put("table-prefix", new String[] { "# Database table prefix" });
        HEADERS.put("mysql-host", new String[] { "# MySQL / MariaDB connection (reads HYPERPROTECT_MYSQL_PASSWORD env var when password is empty)" });
        HEADERS.put("postgresql-host", new String[] { "# PostgreSQL / TimescaleDB connection (reads HYPERPROTECT_PG_PASSWORD env var when password is empty)" });
        HEADERS.put("postgres-async-commit", new String[] { "# Enable asynchronous commit on PostgreSQL write connections; a DB/OS crash may lose recently acknowledged writes (up to ~3 x wal_writer_delay). Set false to use the database default." });
        HEADERS.put("language", new String[] { "# Language: en | zh-cn | zh-tw" });
        HEADERS.put("auto-purge", new String[] { "# Automatically purge expired data (e.g. 30d, 90d, 12w, 6mo; false to disable)" });
        HEADERS.put("auto-purge-time", new String[] { "# Every ~6 hours (interval), or daily at server-local HH:mm, e.g. \"03:30\"" });
        HEADERS.put("auto-purge-tables", new String[] { "# all, or a comma-separated list: chat, command, session, sign, item, container, entity_container, entity_interaction" });
        HEADERS.put("auto-purge-world", new String[] { "# \"*\" for every world, or an exact world name with an explicit table list" });
        HEADERS.put("inspector-action-bar", new String[] { "# Remind players while inspection mode is active" });
        HEADERS.put("check-updates", new String[] { "# Check for updates on startup" });
        HEADERS.put("error-reporting", new String[] { "# Log detailed exception stack traces locally" });
        HEADERS.put("debug-timing", new String[] { "# Show elapsed execution time (in ms) for every command and inspector operation" });
        HEADERS.put("api-enabled", new String[] { "# Enable plugin API (CoreProtectAPI compatible)" });
        HEADERS.put("verbose", new String[] { "# Show detailed progress during rollbacks and restores by default" });
        HEADERS.put("default-radius", new String[] { "# Default radius for rollbacks and restores (0 disables default radius)" });
        HEADERS.put("max-radius", new String[] { "# Maximum radius per command (0 for unlimited)" });
        HEADERS.put("lookup-rows", new String[] { "# Number of rows per lookup page (1 - 20)" });
        HEADERS.put("rollback-items", new String[] { "# Roll back item changes inside containers" });
        HEADERS.put("rollback-entities", new String[] { "# Roll back entity kills and player-spawned entities" });
        HEADERS.put("skip-generic-data", new String[] { "# Skip trivial natural data (e.g. zombies burning in daylight)" });
        HEADERS.put("block-place", new String[] { "# Log player block placements" });
        HEADERS.put("block-break", new String[] { "# Log player block breaks" });
        HEADERS.put("natural-break", new String[] { "# Log natural breaks when supporting blocks are removed (required for doors/beds/signs/torches rollback)" });
        HEADERS.put("block-movement", new String[] { "# Log gravity-affected falling blocks (sand/gravel/concrete powder)" });
        HEADERS.put("pistons", new String[] { "# Log piston block movement (disabled by default to avoid high-volume machine/flying-machine spam)" });
        HEADERS.put("dispensers", new String[] { "# Log dispenser block and liquid placement/removal" });
        HEADERS.put("block-burn", new String[] { "# Log blocks burned by fire" });
        HEADERS.put("block-ignite", new String[] { "# Log blocks ignited by fire spread" });
        HEADERS.put("fire-extinguish", new String[] { "# Log natural fire extinguishment" });
        HEADERS.put("explosions", new String[] { "# Log blocks destroyed by explosions" });
        HEADERS.put("entity-change", new String[] { "# Log blocks changed by entities (fine-grained options under logging.entity-change)" });
        HEADERS.put("entity-kills", new String[] { "# Log entity deaths and kills (fine-grained options under logging.mob-farms)" });
        HEADERS.put("entity-spawns", new String[] { "# Log player-placed or spawned entities" });
        HEADERS.put("sign-text", new String[] { "# Log sign text, colors, and waxing" });
        HEADERS.put("buckets", new String[] { "# Log water/lava/powder snow bucket usage" });
        HEADERS.put("leaf-decay", new String[] { "# Log natural leaf decay" });
        HEADERS.put("tree-growth", new String[] { "# Log tree growth" });
        HEADERS.put("mushroom-growth", new String[] { "# Log mushroom growth" });
        HEADERS.put("vine-growth", new String[] { "# Log vine, bamboo, kelp, and chorus flower growth" });
        HEADERS.put("sculk-spread", new String[] { "# Log sculk spread" });
        HEADERS.put("portals", new String[] { "# Log portal generation" });
        HEADERS.put("water-flow", new String[] { "# Log water flow" });
        HEADERS.put("lava-flow", new String[] { "# Log lava flow" });
        HEADERS.put("liquid-tracking", new String[] { "# Attribute flowing liquid to the player who placed the source" });
        HEADERS.put("item-transactions", new String[] { "# Log player container item transactions" });
        HEADERS.put("item-drops", new String[] { "# Log player item drops" });
        HEADERS.put("item-pickups", new String[] { "# Log player item pickups" });
        HEADERS.put("hopper-transactions", new String[] { "# Log hopper/dropper container transfers (fine-grained options under logging.hopper-*)" });
        HEADERS.put("player-interactions", new String[] { "# Log player block and entity interactions" });
        HEADERS.put("player-messages", new String[] { "# Log player chat messages" });
        HEADERS.put("player-commands", new String[] { "# Log player commands (sensitive password commands are redacted automatically)" });
        HEADERS.put("player-sessions", new String[] { "# Log player logins and logouts" });
        HEADERS.put("username-changes", new String[] { "# Log player username changes" });
        HEADERS.put("worldedit", new String[] { "# Log WorldEdit / FAWE selection edits" });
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
        this.MYSQL_INDEX_MAINTENANCE = this.getBoolean("mysql-index-maintenance", false);
        this.TIMESCALE_INDEX_MAINTENANCE = this.getBoolean("timescaledb-index-maintenance", false);
        this.TIMESCALE_COLD_MERGE = null;
        if (this.getBoolean("timescaledb-cold-merge", false)) {
            try {
                this.TIMESCALE_COLD_MERGE = new ColdChunkMergePolicy(
                        this.getInt("timescaledb-cold-merge-after-days", -1), this.getInt("timescaledb-cold-merge-span-days", -1),
                        this.getInt("timescaledb-cold-merge-hour-utc", -1), this.getInt("timescaledb-cold-merge-max-mib", -1));
            }
            catch (IllegalArgumentException invalid) {
                java.util.logging.Logger.getLogger("HyperProtect").warning("Invalid timescaledb-cold-merge settings; merge disabled: " + invalid.getMessage());
            }
        }
        this.TIMESCALE_BLOCK_TARGET_MIB = optionalMaintenanceSize("timescaledb-block-target-mib", 64, 65536);
        this.POSTGRES_REPACK_MAX_MIB = optionalMaintenanceSize("postgres-repack-max-mib", 32, 4096);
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
        this.POSTGRES_ASYNC_COMMIT = this.getBooleanAny(true, "postgres-async-commit", "postgresql-async-commit");
        this.LANGUAGE = this.getString("language");
        readAutoPurge();
        this.INSPECTOR_ACTION_BAR = this.getBoolean("inspector-action-bar");
        this.CHECK_UPDATES = this.getBoolean("check-updates");
        this.ERROR_REPORTING = this.getBoolean("error-reporting");
        this.DEBUG_TIMING = this.getBoolean("debug-timing", false);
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

    private void readAutoPurge() {
        this.AUTO_PURGE = this.getString("auto-purge");
        this.AUTO_PURGE_TIME = this.getString("auto-purge-time");
        this.AUTO_PURGE_RETENTION_SECONDS = parseAutoPurgeRetentionSeconds(this.AUTO_PURGE, this.AUTO_PURGE_TIME);
        this.AUTO_PURGE_POLICY = AutoPurgePolicy.DEFAULT;
        if (AUTO_PURGE_RETENTION_SECONDS <= 0) return;

        boolean legacy = AUTO_PURGE_LEGACY_ENABLE_VALUES.contains(AUTO_PURGE.toLowerCase(Locale.ROOT));
        try {
            for (String key : config.keySet()) {
                if (key.startsWith("auto-purge-") && !DEFAULT_VALUES.containsKey(key)) {
                    throw new IllegalArgumentException("Unknown option " + key);
                }
            }
            AUTO_PURGE_POLICY = AutoPurgePolicy.parse(legacy ? null : getRawOption("auto-purge-time"),
                    getRawOption("auto-purge-tables"), getRawOption("auto-purge-world"));
        }
        catch (IllegalArgumentException invalid) {
            AUTO_PURGE_RETENTION_SECONDS = 0;
            java.util.logging.Logger.getLogger("HyperProtect").warning(invalid.getMessage() + "; auto-purge disabled");
        }
    }

    public static final long MIN_AUTO_PURGE_RETENTION_SECONDS = 86_400L; // 24 hours safety floor
    private static final Set<String> AUTO_PURGE_DISABLED_VALUES = Set.of(
            "false", "off", "0", "no", "none", "disabled");
    private static final Set<String> AUTO_PURGE_LEGACY_ENABLE_VALUES = Set.of(
            "true", "on", "yes");

    /**
     * Parses {@code auto-purge} (e.g. {@code 30d}, {@code 90d}, {@code 12w}, {@code 6mo}, or {@code false})
     * and legacy {@code auto-purge: true} + {@code auto-purge-time: 30d} into whole retention seconds.
     * Returns {@code 0} when disabled or invalid (or below the 24-hour safety floor).
     */
    public static long parseAutoPurgeRetentionSeconds(final String autoPurgeRaw, final String legacyAutoPurgeTimeRaw) {
        if (isBlank(autoPurgeRaw)) {
            return 0L;
        }
        final String normalized = autoPurgeRaw.strip().toLowerCase(Locale.ROOT);
        if (AUTO_PURGE_DISABLED_VALUES.contains(normalized)) {
            return 0L;
        }
        String spec = normalized;
        if (AUTO_PURGE_LEGACY_ENABLE_VALUES.contains(normalized)) {
            if (isBlank(legacyAutoPurgeTimeRaw)) {
                return 0L;
            }
            spec = legacyAutoPurgeTimeRaw.strip().toLowerCase(Locale.ROOT);
        }
        long seconds = parseRetentionSpecSeconds(spec);
        if (seconds <= 0L) {
            java.util.logging.Logger.getLogger("HyperProtect")
                    .warning("auto-purge: invalid duration '" + autoPurgeRaw + "'; auto-purge disabled");
            return 0L;
        }
        if (seconds < MIN_AUTO_PURGE_RETENTION_SECONDS) {
            java.util.logging.Logger.getLogger("HyperProtect")
                    .warning("auto-purge: duration '" + autoPurgeRaw + "' is below the 24h safety minimum; auto-purge disabled");
            return 0L;
        }
        return seconds;
    }

    private static long parseRetentionSpecSeconds(final String spec) {
        if (!spec.matches("\\d+")) {
            return TimeParser.parseDurationSeconds(spec);
        }
        try {
            return Math.multiplyExact(Long.parseLong(spec), 86_400L);
        }
        catch (ArithmeticException | NumberFormatException ignored) {
            // Overflow or unparseable integer duration disables auto-purge.
            return 0L;
        }
    }

    public long autoPurgeRetentionSeconds() {
        return this.AUTO_PURGE_RETENTION_SECONDS;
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

    private int optionalMaintenanceSize(String key, int min, int max) {
        int value = getInt(key, -1);
        if (value == 0 || (value >= min && value <= max)) return value;
        java.util.logging.Logger.getLogger("HyperProtect").warning("Invalid " + key + "; use 0 (disabled) or " + min + ".." + max + " MiB. Disabled.");
        return 0;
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

    private static void parseConfig(final Map<String, byte[]> data) {
        ConfigHandler.supplyOnPrimaryThread(() -> prepareConfig(data), Runnable::run);
    }

    static void applyParsedConfig(final Map<String, byte[]> data) {
        prepareConfig(data).run();
    }

    private static Runnable prepareConfig(final Map<String, byte[]> data) {
        final Config newGlobal = new Config();
        // we need to load global first since it is used for config defaults
        final byte[] defaultData = data.get("config");
        if (defaultData != null) {
            try {
                newGlobal.load(new ByteArrayInputStream(defaultData));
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

        return () -> {
            global = newGlobal;
            // Replace entries instead of clearing first, so a configured world never reads the global config mid reload
            EXACT_CONFIG_BY_WORLD_NAME.putAll(exactWorldConfigs);
            EXACT_CONFIG_BY_WORLD_NAME.keySet().retainAll(exactWorldConfigs.keySet());
            CONFIG_BY_WORLD_NAME.putAll(worldConfigs);
            CONFIG_BY_WORLD_NAME.keySet().retainAll(worldConfigs.keySet());
        };
    }

    public void addMissingOptions(final File file) throws IOException {
        final boolean writeHeader = !file.exists() || file.length() == 0;
        if (writeHeader && writeBundledConfigTemplate(file)) {
            return;
        }

        StringBuilder additions = new StringBuilder();
        if (writeHeader) {
            additions.append(DEFAULT_FILE_HEADER).append(LINE_SEPARATOR);
        }

        appendMissingDefaultEntries(additions, writeHeader);

        if (writeHeader) {
            appendDefaultSections(additions);
        }

        if (additions.length() > 0) {
            Files.writeString(file.toPath(), additions, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private static boolean writeBundledConfigTemplate(final File file) throws IOException {
        try (InputStream bundled = Config.class.getResourceAsStream("/config.yml")) {
            if (bundled == null) {
                return false;
            }
            String template = new String(bundled.readAllBytes(), StandardCharsets.UTF_8);
            if (template.isBlank()) {
                return false;
            }
            if (file.getParentFile() != null) {
                file.getParentFile().mkdirs();
            }
            Files.writeString(file.toPath(), template, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return true;
        }
    }

    private void appendMissingDefaultEntries(final StringBuilder additions, final boolean writeHeader) {
        for (Map.Entry<String, String> entry : DEFAULT_VALUES.entrySet()) {
            String key = entry.getKey();
            if (shouldSkipMissingOption(key)) {
                continue;
            }

            String defaultValue = resolveMissingDefaultValue(key, entry.getValue(), writeHeader);
            appendOptionHeader(additions, key);
            additions.append(key).append(": ").append(defaultValue).append(LINE_SEPARATOR);
        }
    }

    private boolean shouldSkipMissingOption(final String key) {
        return this.config.get(key) != null || (key.equals("auto-purge") && VersionUtils.isCommunityEdition());
    }

    private String resolveMissingDefaultValue(final String key, final String fallbackValue, final boolean writeHeader) {
        if (key.equals("database-type") && !writeHeader) {
            return this.getBoolean("use-mysql") ? "mysql" : "postgresql";
        }
        return fallbackValue;
    }

    private static void appendOptionHeader(final StringBuilder additions, final String key) {
        String[] header = HEADERS.get(key);
        if (header == null) {
            return;
        }
        additions.append(LINE_SEPARATOR);
        for (String headerLine : header) {
            additions.append(headerLine).append(LINE_SEPARATOR);
        }
    }

    private static void appendDefaultSections(final StringBuilder additions) {
        additions.append(LINE_SEPARATOR)
                .append("# Memory").append(LINE_SEPARATOR)
                .append("memory:").append(LINE_SEPARATOR)
                .append("  profile: auto").append(LINE_SEPARATOR)
                .append("  queue: auto").append(LINE_SEPARATOR)
                .append("  disk-spill: auto").append(LINE_SEPARATOR)
                .append("  rollback: auto").append(LINE_SEPARATOR)
                .append("  cache: auto").append(LINE_SEPARATOR)
                .append("  dedup-cache: auto").append(LINE_SEPARATOR)
                .append(LINE_SEPARATOR)
                .append("# Fine-grained machine & mob logging toggles").append(LINE_SEPARATOR)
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
                .append("    vehicle-destroy-environmental: false").append(LINE_SEPARATOR)
                .append("    mob-farm-kills: true").append(LINE_SEPARATOR)
                .append("    mob-farm-spawns: false").append(LINE_SEPARATOR)
                .append("    mob-farm-drops-pickup: false").append(LINE_SEPARATOR)
                .append("    protect-equipped-mobs: true").append(LINE_SEPARATOR)
                .append(LINE_SEPARATOR)
                .append("# Machine container coalescing (x9999) & interaction deduplication").append(LINE_SEPARATOR)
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
}
