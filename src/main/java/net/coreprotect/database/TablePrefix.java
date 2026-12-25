package net.coreprotect.database;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import net.coreprotect.config.ConfigHandler;

/**
 * Immutable, validated SQL table prefix and identifier guard.
 * Enforces {@code ^[a-z_][a-z0-9_]{0,20}$} to prevent SQL injection and PostgreSQL
 * 63-byte identifier truncation collisions even if legacy static config fields are tampered with.
 */
public final class TablePrefix {

    public static final int MAX_PREFIX_LENGTH = 21;
    public static final int MAX_IDENTIFIER_LENGTH = 63;

    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[a-z_][a-z0-9_]{0,20}$");
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-z_][a-z0-9_]{0,62}$");

    private static final Set<String> KNOWN_TABLES = Set.of(
            "art_map",
            "block",
            "blockdata_map",
            "blockstate_map",
            "chat",
            "command",
            "container",
            "database_lock",
            "entity",
            "entity_container",
            "entity_interaction",
            "entity_map",
            "entity_spawn",
            "item",
            "item_meta_map",
            "material_map",
            "rollback_state",
            "session",
            "sign",
            "skull",
            "skull_profile_map",
            "user",
            "username_log",
            "version",
            "world");

    public static final TablePrefix DEFAULT = new TablePrefix("hp_");

    private static volatile TablePrefix cachedPrefix;

    private final String value;

    private TablePrefix(String value) {
        this.value = value;
    }

    public static TablePrefix of(String rawPrefix) {
        if (rawPrefix == null || !PREFIX_PATTERN.matcher(rawPrefix).matches()) {
            throw new IllegalArgumentException(
                    "Invalid SQL table prefix: must match ^[a-z_][a-z0-9_]{0,20}$ (got "
                            + (rawPrefix == null ? "null" : "length=" + rawPrefix.length()) + ")");
        }
        return new TablePrefix(rawPrefix);
    }

    public static boolean isValid(String rawPrefix) {
        return rawPrefix != null && PREFIX_PATTERN.matcher(rawPrefix).matches();
    }

    public static TablePrefix current() {
        String raw = ConfigHandler.prefix;
        if (raw == null) {
            return DEFAULT;
        }
        TablePrefix cached = cachedPrefix;
        if (cached != null && raw.equals(cached.value)) {
            return cached;
        }
        TablePrefix validated = of(raw);
        cachedPrefix = validated;
        return validated;
    }

    public String raw() {
        return value;
    }

    /**
     * Returns the validated full table name (prefix + baseTable) without quotes.
     */
    public String table(String baseTable) {
        String validatedBase = validateBaseTable(baseTable);
        String full = value + validatedBase;
        if (full.length() > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException("Table identifier exceeds " + MAX_IDENTIFIER_LENGTH + " bytes: " + full);
        }
        return full;
    }

    public String readTable(String base, DatabaseType type) {
        String name = table(base);
        return type != null && type.isPostgreSQL() && switch (base) {
            case "block", "container", "entity_container", "item", "sign", "skull" -> true;
            default -> false;
        } ? name + "_read" : name;
    }

    /**
     * Returns the validated and dialect-quoted full table name:
     * double quotes for PostgreSQL/TimescaleDB, backticks for MySQL.
     */
    public String quotedTable(String baseTable, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return quoteIdentifier(table(baseTable), type);
    }

    public String quotedTable(String baseTable) {
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        return quotedTable(baseTable, type);
    }

    public static String quoteIdentifier(String identifier, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (identifier == null || !IDENTIFIER_PATTERN.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier");
        }
        return DatabaseSqlDialect.quoteIdentifier(identifier, type);
    }

    public static String validateKnownTable(String baseTable) {
        if (baseTable == null || !KNOWN_TABLES.contains(baseTable)) {
            throw new IllegalArgumentException("Unknown HyperProtect table: " + baseTable);
        }
        return baseTable;
    }

    private static String validateBaseTable(String baseTable) {
        if (baseTable == null || !IDENTIFIER_PATTERN.matcher(baseTable).matches()) {
            throw new IllegalArgumentException("Invalid base table name: " + baseTable);
        }
        return baseTable;
    }

    @Override
    public String toString() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof TablePrefix)) {
            return false;
        }
        return value.equals(((TablePrefix) obj).value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }
}
