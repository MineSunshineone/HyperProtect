package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import net.coreprotect.command.MigrateCommand.StartArgs;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.FilterMode;

class MigrateCommandArgsTest {

    private static StartArgs parse(String... extra) {
        String[] args = new String[extra.length + 2];
        args[0] = "migrate";
        args[1] = "start";
        System.arraycopy(extra, 0, args, 2, extra.length);
        return MigrateCommand.parseStartArgs(args);
    }

    @Test
    void defaultsUnchanged() {
        StartArgs parsed = parse();
        assertNull(parsed.error());
        assertEquals("co_", parsed.sourcePrefix());
        assertEquals(0L, parsed.minEpochSeconds());
        assertEquals(FilterMode.CLEAN, parsed.filterMode());
        assertEquals(0L, parsed.nonPlayerRetainSeconds());
    }

    @Test
    void legacyParametersKeepTheirMeaning() {
        long earliest = java.time.Instant.now().minus(Duration.ofDays(90)).getEpochSecond();
        StartArgs parsed = parse("prefix:old_", "t:90d", "filter:none");
        assertNull(parsed.error());
        assertEquals("old_", parsed.sourcePrefix());
        assertTrue(parsed.minEpochSeconds() >= earliest);
        assertTrue(parsed.minEpochSeconds() <= java.time.Instant.now().minus(Duration.ofDays(90)).getEpochSecond());
        assertEquals(FilterMode.NONE, parsed.filterMode());
        assertEquals(0L, parsed.nonPlayerRetainSeconds(), "legacy params never enable non-player retention");

        StartArgs aliases = parse("p:old_", "f:all");
        assertNull(aliases.error());
        assertEquals("old_", aliases.sourcePrefix());
        assertEquals(FilterMode.NONE, aliases.filterMode());
    }

    @Test
    void nonPlayerRetainParsedViaCleanupSettings() {
        StartArgs parsed = parse("non-player-retain:30d");
        assertNull(parsed.error());
        assertEquals(Duration.ofDays(30).getSeconds(), parsed.nonPlayerRetainSeconds());
        assertEquals("30d", parsed.nonPlayerRetainText());
        assertEquals(FilterMode.CLEAN, parsed.filterMode(), "does not alter filter default");
        assertEquals(0L, parsed.minEpochSeconds(), "does not alter t: default");
    }

    @Test
    void nonPlayerRetainCombinesWithLegacyParameters() {
        StartArgs parsed = parse("Non-Player-Retain:7d", "t:90d", "filter:none");
        assertNull(parsed.error());
        assertEquals(Duration.ofDays(7).getSeconds(), parsed.nonPlayerRetainSeconds());
        assertTrue(parsed.minEpochSeconds() > 0L);
        assertEquals(FilterMode.NONE, parsed.filterMode());
    }

    @Test
    void invalidNonPlayerRetainReportedWithoutUsage() {
        for (String invalid : new String[] { "abc", "", "0d", "-1d" }) {
            StartArgs parsed = parse("non-player-retain:" + invalid);
            assertNotNull(parsed.error());
            assertTrue(parsed.error().contains("non-player-retain"));
            assertFalse(parsed.showUsage());
        }
    }

    @Test
    void unknownArgumentStillShowsUsage() {
        StartArgs parsed = parse("bogus:1");
        assertNotNull(parsed.error());
        assertTrue(parsed.showUsage());
    }

    @Test
    void invalidLegacyValuesStillRejected() {
        assertNotNull(parse("filter:weird").error());
        assertNotNull(parse("prefix:Bad-Prefix").error());
    }
}
