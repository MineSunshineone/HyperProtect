package net.coreprotect.config;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import top.minesunshineone.hyperprotect.cleanup.CleanupSettings;

class CleanupConfigFileTest {
    @Test void bundledExampleIsDisabledAndParsesItsNonPlayerRule() throws Exception {
        try (var template = Config.class.getResourceAsStream("/config.yml")) {
            assertNotNull(template);
            List<String> warnings = new ArrayList<>();
            var settings = CleanupSettings.parse(new String(template.readAllBytes(), StandardCharsets.UTF_8), warnings::add);
            assertEquals(List.of(), warnings);
            assertFalse(settings.enabled());
            assertEquals(1, settings.rules().size());
            assertEquals("non-player", settings.rules().getFirst().actorMode());
            assertEquals(Duration.ofDays(7), settings.rules().getFirst().retain());
        }
    }

    @Test void configMaintenancePreservesNestedFiltersAndRemovesUnknownTopLevelKeys(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config.yml");
        String section = """
                scheduled-cleanup:
                  enabled: true
                  rules:
                    - name: example
                      enabled: true
                      tables: [block]
                      retain: 7d
                      actor-mode: only
                      actors:
                        - '#water'
                      exclude-actors: ['#tnt']
                      worlds: [world]
                """;
        Files.writeString(file, section + "obsolete: true\n");
        ConfigCleanup.cleanup(file, Config.usedKeys());
        assertEquals(section, Files.readString(file));
    }
}
