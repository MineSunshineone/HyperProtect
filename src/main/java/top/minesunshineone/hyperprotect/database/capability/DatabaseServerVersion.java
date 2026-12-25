package top.minesunshineone.hyperprotect.database.capability;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable parsed server version ({@code major.minor.patch[.update]}) for PostgreSQL, MySQL, and MariaDB.
 *
 * <p>Supports forward-compatible version comparisons without hardcoded upper version ceilings
 * (e.g. PostgreSQL 17/18/19/20+, MySQL 8.0/8.4/9.x+, MariaDB 10.x/11.x+).
 */
public record DatabaseServerVersion(int major, int minor, int patch, int update, String raw)
        implements Comparable<DatabaseServerVersion> {

    public static final DatabaseServerVersion UNKNOWN = new DatabaseServerVersion(0, 0, 0, "");

    private static final Pattern VERSION_TOKEN = Pattern.compile("(?<![0-9.])(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:\\.(\\d+))?");

    public DatabaseServerVersion(int major, int minor, int patch, String raw) {
        this(major, minor, patch, 0, raw);
    }

    public DatabaseServerVersion {
        if (major < 0 || minor < 0 || patch < 0 || update < 0) {
            throw new IllegalArgumentException("Version components must be non-negative");
        }
        raw = raw == null ? "" : raw.trim();
    }

    public static DatabaseServerVersion of(int major, int minor) {
        return of(major, minor, 0);
    }

    public static DatabaseServerVersion of(int major, int minor, int patch) {
        if (major <= 0) {
            return UNKNOWN;
        }
        String formatted = patch > 0
                ? major + "." + minor + "." + patch
                : major + "." + minor;
        return new DatabaseServerVersion(major, minor, patch, formatted);
    }

    public boolean isKnown() {
        return major > 0;
    }

    @Override
    public int compareTo(DatabaseServerVersion other) {
        Objects.requireNonNull(other, "other");
        int cmp = Integer.compare(this.major, other.major);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(this.minor, other.minor);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(this.patch, other.patch);
        return cmp != 0 ? cmp : Integer.compare(update, other.update);
    }

    public boolean isAtLeast(int minMajor) {
        return isAtLeast(minMajor, 0, 0);
    }

    public boolean isAtLeast(int minMajor, int minMinor) {
        return isAtLeast(minMajor, minMinor, 0);
    }

    public boolean isAtLeast(int minMajor, int minMinor, int minPatch) {
        if (!isKnown()) {
            return false;
        }
        if (this.major != minMajor) {
            return this.major > minMajor;
        }
        if (this.minor != minMinor) {
            return this.minor > minMinor;
        }
        return this.patch >= minPatch;
    }

    public boolean isAtLeast(DatabaseServerVersion minimum) {
        return isKnown() && minimum != null && minimum.isKnown() && compareTo(minimum) >= 0;
    }

    /**
     * Parses a raw database version string such as {@code "18.7"},
     * {@code "18.0 (Debian 18.0-1.pgdg120+1)"}, {@code "19.0"}, {@code "20.1"},
     * {@code "8.4.4"}, {@code "9.2.0"}, {@code "11.8.2-MariaDB-ubu2404"},
     * {@code "5.5.5-11.4.2-MariaDB-ubu2404"} (MariaDB replication-compatibility greeting prefix),
     * or {@code "18beta2"}.
     *
     * <p>Returns {@link #UNKNOWN} when null, blank, or unparseable.
     */
    public static DatabaseServerVersion parse(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return UNKNOWN;
        }
        // MariaDB 10+/11+ servers prefix wire greetings with "5.5.5-" (RPL_VERSION_HACK),
        // which MySQL Connector/J exposes via DatabaseMetaData.getDatabaseProductVersion().
        String parseTarget = trimmed;
        if (parseTarget.startsWith("5.5.5-")
                && parseTarget.length() > 6
                && Character.isDigit(parseTarget.charAt(6))
                && parseTarget.toLowerCase(Locale.ROOT).contains("mariadb")) {
            parseTarget = parseTarget.substring(6);
        }
        Matcher matcher = VERSION_TOKEN.matcher(parseTarget);
        if (!matcher.find()) {
            return UNKNOWN;
        }
        try {
            int major = Integer.parseInt(matcher.group(1));
            if (major <= 0) {
                return UNKNOWN;
            }
            int minor = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 0;
            int patch = matcher.group(3) != null ? Integer.parseInt(matcher.group(3)) : 0;
            // MySQL calendar releases can report YY.M.P.U via update-aware interfaces.
            int update = matcher.group(4) != null ? Integer.parseInt(matcher.group(4)) : 0;
            return new DatabaseServerVersion(major, minor, patch, update, trimmed);
        }
        catch (NumberFormatException ignored) {
            return UNKNOWN;
        }
    }

    /**
     * Parses PostgreSQL's integer {@code server_version_num} GUC:
     * <ul>
     *   <li>PostgreSQL 10+: {@code major = num / 10000}, {@code minor = num % 10000}, {@code patch = 0}
     *       (e.g. {@code 170004} &rarr; {@code 17.4}, {@code 180001} &rarr; {@code 18.1}, {@code 190000} &rarr; {@code 19.0}).</li>
     *   <li>PostgreSQL &lt; 10: {@code major = num / 10000}, {@code minor = (num / 100) % 100}, {@code patch = num % 100}
     *       (e.g. {@code 90624} &rarr; {@code 9.6.24}).</li>
     * </ul>
     */
    public static DatabaseServerVersion fromPostgresServerVersionNum(int serverVersionNum) {
        if (serverVersionNum <= 0) {
            return UNKNOWN;
        }
        if (serverVersionNum >= 100_000) {
            int major = serverVersionNum / 10_000;
            int minor = serverVersionNum % 10_000;
            return new DatabaseServerVersion(major, minor, 0, major + "." + minor);
        }
        int major = serverVersionNum / 10_000;
        int minor = (serverVersionNum / 100) % 100;
        int patch = serverVersionNum % 100;
        if (major <= 0) {
            return UNKNOWN;
        }
        return new DatabaseServerVersion(major, minor, patch, major + "." + minor + "." + patch);
    }

    /**
     * Returns {@code "major.minor"} when known, or {@code ""} when unknown.
     */
    public String majorMinorString() {
        if (!isKnown()) {
            return "";
        }
        return major + "." + minor;
    }

    /**
     * Includes nonzero patch/update components, otherwise returns {@code "major.minor"},
     * or {@code ""} when unknown.
     */
    public String displayVersion() {
        if (!isKnown()) {
            return "";
        }
        if (update > 0) return major + "." + minor + "." + patch + "." + update;
        return patch > 0 ? (major + "." + minor + "." + patch) : (major + "." + minor);
    }

    @Override
    public String toString() {
        return isKnown() ? displayVersion() : "unknown";
    }
}
