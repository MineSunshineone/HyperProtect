package net.coreprotect.database;

import java.util.Objects;

import top.minesunshineone.hyperprotect.database.capability.MysqlDialectProfile;

/**
 * Unified SQL dialect adapter for HyperProtect's supported relational backends:
 * {@link DatabaseType#MYSQL} (MySQL 8.0+/8.4+/9.x / MariaDB 11+),
 * {@link DatabaseType#POSTGRESQL} (native PostgreSQL 17/18+), and
 * {@link DatabaseType#POSTGRESQL_TIMESCALEDB} (PostgreSQL 17/18+ + TimescaleDB 2.18+).
 */
public final class DatabaseSqlDialect {

    private DatabaseSqlDialect() {
    }

    public static String rewrite(String sql, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (!type.isPostgreSQL()) {
            return sql;
        }
        return quoteUnquotedIdentifierTokens(sql, "user", "\"user\"");
    }

    /**
     * Quotes a single SQL identifier (table or column name) for the target dialect:
     * double quotes for PostgreSQL/TimescaleDB, backticks for MySQL/MariaDB.
     */
    public static String quoteIdentifier(String identifier, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(identifier, "identifier");
        if (type.isPostgreSQL()) {
            return "\"" + identifier.replace("\"", "\"\"") + "\"";
        }
        return "`" + identifier.replace("`", "``") + "`";
    }

    public static String quoteColumn(String column, DatabaseType type) {
        return quoteIdentifier(column, type);
    }

    public static String userColumn(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.getUserColumn();
    }

    public static String beginTransactionSql(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.isMySQL() ? "START TRANSACTION" : "BEGIN";
    }

    public static boolean supportsReturningRowId(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    public static String returningRowIdSuffix(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return supportsReturningRowId(type) ? " RETURNING rowid" : "";
    }

    /**
     * Builds a case-insensitive equality predicate for a parameterized value ({@code ?}).
     *
     * <p>PostgreSQL uses {@code LOWER(columnExpr) = LOWER(?)}; MySQL / MariaDB rely on the
     * case-insensitive {@code utf8mb4_unicode_ci} collation via {@code columnExpr = ?}.
     */
    public static String caseInsensitiveEquals(DatabaseType type, String columnExpr) {
        Objects.requireNonNull(columnExpr, "columnExpr");
        if (type != null && type.isPostgreSQL()) {
            return "LOWER(" + columnExpr + ") = LOWER(?)";
        }
        return columnExpr + " = ?";
    }

    /**
     * Builds a case- and byte-sensitive equality predicate.
     *
     * <p>PostgreSQL text equality ({@code =}) is already case- and byte-sensitive. MySQL
     * (8.0 / 8.4 / 9.x+) and MariaDB use portable {@code CAST(expr AS BINARY) = CAST(expr AS BINARY)}
     * rather than the {@code BINARY expr} operator deprecated by MySQL.
     */
    public static String binaryEquals(DatabaseType type, String leftExpr, String rightExpr) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(leftExpr, "leftExpr");
        Objects.requireNonNull(rightExpr, "rightExpr");
        if (type.isPostgreSQL()) {
            return leftExpr + " = " + rightExpr;
        }
        return MysqlDialectProfile.binaryEqualsSql(leftExpr, rightExpr);
    }

    /**
     * Builds a parameterized list predicate for any PostgreSQL array cast type:
     * PostgreSQL uses {@code target = ANY(?::<pgArrayCast>[])} (single array bind),
     * MySQL / MariaDB uses {@code target IN (?,?,...)}.
     *
     * <p>Returns {@code "1=0"} when {@code count <= 0}.
     */
    public static String listPredicate(String target, int count, String pgArrayCast, DatabaseType type) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(type, "type");
        if (count <= 0) {
            return "1=0";
        }
        return appendListPredicate(target, count, pgArrayCast, type);
    }

    /**
     * Appends the dialect-specific list predicate operator to {@code prefix} (either a column
     * expression or a {@code SELECT ... WHERE col} query prefix):
     * PostgreSQL uses {@code = ANY(?::<pgArrayCast>[])}; MySQL / MariaDB uses {@code IN (?,?,...)}.
     */
    public static String appendListPredicate(String prefix, int count, String pgArrayCast, DatabaseType type) {
        Objects.requireNonNull(prefix, "prefix");
        if (type != null && type.isPostgreSQL()) {
            Objects.requireNonNull(pgArrayCast, "pgArrayCast");
            return prefix + " = ANY(?::" + pgArrayCast + "[])";
        }
        return buildInPlaceholders(prefix, count);
    }

    /**
     * Builds a parameterized list predicate: PG uses {@code col = ANY(?::int[])} (single array bind),
     * MySQL uses {@code col IN (?,?,...)}.
     */
    public static String intListPredicate(String column, int count, DatabaseType type) {
        return listPredicate(column, count, "int", type);
    }

    public static String longListPredicate(String column, int count, DatabaseType type) {
        return listPredicate(column, count, "bigint", type);
    }

    public static boolean supportsSpatialGridColumns(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    /**
     * Builds optional {@code grid_x} / {@code grid_z} bounding predicates (128-block grid cells,
     * {@code coord >> 7}) for PostgreSQL/TimescaleDB spatial pruning; returns {@code ""} on MySQL/MariaDB.
     */
    public static String spatialGridBoundsPredicate(
            String qualifier,
            int x1,
            int x2,
            int z1,
            int z2,
            DatabaseType type) {
        if (!supportsSpatialGridColumns(type)) {
            return "";
        }
        String safeQualifier = qualifier == null ? "" : qualifier;
        int minGridX = Math.min(x1, x2) >> 7;
        int maxGridX = Math.max(x1, x2) >> 7;
        int minGridZ = Math.min(z1, z2) >> 7;
        int maxGridZ = Math.max(z1, z2) >> 7;
        StringBuilder sb = new StringBuilder(96);
        if (minGridX == maxGridX) {
            sb.append(" AND ").append(safeQualifier).append("grid_x = ").append(minGridX);
        }
        else {
            sb.append(" AND ").append(safeQualifier).append("grid_x BETWEEN ").append(minGridX).append(" AND ").append(maxGridX);
        }
        if (minGridZ == maxGridZ) {
            sb.append(" AND ").append(safeQualifier).append("grid_z = ").append(minGridZ);
        }
        else {
            sb.append(" AND ").append(safeQualifier).append("grid_z BETWEEN ").append(minGridZ).append(" AND ").append(maxGridZ);
        }
        return sb.toString();
    }

    public static boolean supportsMultiTableJoinDelete(DatabaseType type) {
        return type != null && type.isMySQL();
    }

    public static String spatialIndexColumns(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.isPostgreSQL() ? "(wid, x, z, y, time DESC)" : "(wid, x, z, y, time)";
    }

    public static String insertIgnoreClause(String table, String columns, String placeholders, String conflictTarget, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (type.isPostgreSQL()) {
            String target = (conflictTarget == null || conflictTarget.isBlank()) ? "" : " (" + conflictTarget + ")";
            return "INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ") ON CONFLICT" + target + " DO NOTHING";
        }
        return "INSERT IGNORE INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")";
    }

    public static boolean usesAppendOnlyRollbackState(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    public static boolean supportsNativeBinaryCopy(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    public static boolean supportsTimescaleHypertables(DatabaseType type) {
        return type == DatabaseType.POSTGRESQL_TIMESCALEDB;
    }

    private static String buildInPlaceholders(String column, int count) {
        StringBuilder sb = new StringBuilder(column.length() + 6 + Math.max(0, count) * 2);
        sb.append(column).append(" IN (");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        sb.append(')');
        return sb.toString();
    }

    private static String quoteUnquotedIdentifierTokens(String sql, String identifier, String replacement) {
        if (sql == null || sql.isEmpty()) {
            return sql;
        }
        StringBuilder rewritten = new StringBuilder(sql.length() + 16);
        int index = 0;
        while (index < sql.length()) {
            char character = sql.charAt(index);
            if (isQuoteDelimiter(character)) {
                index = appendQuotedLiteral(sql, index, rewritten);
            }
            else if (matchesUnquotedIdentifier(sql, index, identifier)) {
                rewritten.append(replacement);
                index += identifier.length();
            }
            else {
                rewritten.append(character);
                index++;
            }
        }
        return rewritten.toString();
    }

    private static boolean isQuoteDelimiter(char character) {
        return character == '\'' || character == '"' || character == '`';
    }

    private static boolean isPostgresEscapeStringStart(String sql, int index, char quote) {
        if (quote != '\'' || index <= 0 || !isBoundary(sql, index - 2)) {
            return false;
        }
        char prefix = sql.charAt(index - 1);
        return prefix == 'e' || prefix == 'E';
    }

    private static boolean isEscapedInQuote(String sql, int nextIndex, char current, char quote, boolean backslashEscapes) {
        if (nextIndex >= sql.length()) {
            return false;
        }
        return (backslashEscapes && current == '\\') || (current == quote && sql.charAt(nextIndex) == quote);
    }

    private static int appendQuotedLiteral(String sql, int openQuoteIndex, StringBuilder rewritten) {
        char quote = sql.charAt(openQuoteIndex);
        boolean backslashEscapes = isPostgresEscapeStringStart(sql, openQuoteIndex, quote);
        rewritten.append(quote);
        int index = openQuoteIndex + 1;
        while (index < sql.length()) {
            char character = sql.charAt(index++);
            rewritten.append(character);
            if (isEscapedInQuote(sql, index, character, quote, backslashEscapes)) {
                rewritten.append(sql.charAt(index++));
            }
            else if (character == quote) {
                break;
            }
        }
        return index;
    }

    private static boolean matchesUnquotedIdentifier(String sql, int index, String identifier) {
        return sql.regionMatches(true, index, identifier, 0, identifier.length())
                && isBoundary(sql, index - 1)
                && isBoundary(sql, index + identifier.length())
                && previousNonWhitespace(sql, index) != ':';
    }

    private static boolean isBoundary(String value, int index) {
        return index < 0 || index >= value.length() || (!Character.isLetterOrDigit(value.charAt(index)) && value.charAt(index) != '_');
    }

    private static char previousNonWhitespace(String value, int index) {
        for (int cursor = index - 1; cursor >= 0; cursor--) {
            if (!Character.isWhitespace(value.charAt(cursor))) {
                return value.charAt(cursor);
            }
        }
        return '\0';
    }
}
