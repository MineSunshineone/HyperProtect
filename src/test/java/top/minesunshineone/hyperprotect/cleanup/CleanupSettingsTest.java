package top.minesunshineone.hyperprotect.cleanup;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class CleanupSettingsTest {
    private final List<String> warnings = new ArrayList<>();
    private static final String RULE = "{name: farm, enabled: true, tables: [block], retain: 7d, actor-mode: non-player, exclude-actors: ['#tnt'], worlds: [World]}";

    private CleanupSettings parse(String fields) {
        return CleanupSettings.parse("scheduled-cleanup:\n" + fields, warnings::add);
    }

    @Test void readsNestedRulesWithoutFlatteningAndSkipsBrokenSiblings() {
        CleanupSettings parsed = parse("""
                enabled: true
                time: '05:17'
                timezone: Europe/Paris
                batch-size: 80
                rules:
                  - {name: disabled, enabled: false}
                  - {name: bad, tables: [user], retain: 7d, actor-mode: all}
                  - %s
                """.formatted(RULE).indent(2));
        assertTrue(parsed.enabled());
        assertEquals(LocalTime.of(5, 17), parsed.time());
        assertEquals(ZoneId.of("Europe/Paris"), parsed.timezone());
        assertEquals(80, parsed.batchSize());
        assertEquals(1, parsed.rules().size());
        CleanupRule rule = parsed.rules().getFirst();
        assertEquals("non-player", rule.actorMode());
        assertEquals(List.of("#tnt"), rule.excludeActors());
        assertEquals(List.of("World"), rule.worlds());
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("bad"));
    }

    @Test void rejectsMalformedFiltersRatherThanWideningDeletion() {
        for (String bad : List.of(RULE.replace("exclude-actors", "exclude-actor"), RULE.replace("['#tnt']", "'#tnt'"),
                RULE.replace("['#tnt']", "[null]"), RULE.replace("[World]", "null"), RULE.replace("non-player", "only"),
                RULE.replace("non-player", "any"), RULE.replace("7d", "later"), RULE.replace("[block]", "[block, user]"))) {
            assertTrue(parse("  rules:\n    - " + bad).rules().isEmpty(), bad);
        }
    }

    @Test void failsClosedOnInvalidScheduleAndMissingSection() {
        assertFalse(CleanupSettings.parse("auto-purge: 30d", warnings::add).enabled());
        for (String invalid : List.of("time: '24:00'", "timezone: Mars/Olympus", "batch-size: 0", "skip-compressed-chunks: nope")) {
            assertFalse(parse("  enabled: true\n  " + invalid).enabled());
        }
        assertEquals(4, warnings.size());
    }

    @Test void durationsArePositiveWholeUnitsAndDoNotOverflow() {
        assertEquals(Duration.ofHours(12), CleanupSettings.parseRetention("12h"));
        assertEquals(Duration.ofDays(28), CleanupSettings.parseRetention("4w"));
        assertEquals(Duration.ofDays(180), CleanupSettings.parseRetention("6mo"));
        for (String invalid : List.of("0d", "-2h", "1d!", "", "false", "99999999999999999999w")) {
            assertThrows(IllegalArgumentException.class, () -> CleanupSettings.parseRetention(invalid));
        }
    }
}
