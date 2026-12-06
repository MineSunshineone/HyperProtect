package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.cleanup.CleanupSettings;
import top.minesunshineone.hyperprotect.cleanup.CleanupService;

class CleanupCommandRoutingTest {
    private final CommandRouter router = CommandRouter.createDefault();

    @Test
    void routesRequestsWithoutConvertingRuleNamesOrDryRuns() {
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("coreprotect.cleanup")).thenReturn(true);
        try (MockedStatic<CleanupService> service = mockStatic(CleanupService.class)) {
            service.when(CleanupService::status).thenReturn(List.of("first", "second"));
            service.when(CleanupService::stop).thenReturn("stopping");
            router.execute(sender, null, "hp", new String[] { "cleanup", "status" });
            verify(sender).sendMessage(contains("first"));
            verify(sender).sendMessage(contains("second"));
            router.execute(sender, null, "co", new String[] { "cleanup", "stop" });
            verify(sender).sendMessage(contains("stopping"));
            router.execute(sender, null, "hp", new String[] { "cleanup", "dryrun", "OldChat" });
            service.verify(() -> CleanupService.submit(eq("OldChat"), eq(true), any()));
            router.execute(sender, null, "hp", new String[] { "cleanup", "run" });
            service.verify(() -> CleanupService.submit(isNull(), eq(false), any()));
        }
    }

    @Test
    void rejectsMissingPermissionAndMalformedRequestsBeforeTouchingService() {
        CommandSender sender = mock(CommandSender.class);
        try (MockedStatic<CleanupService> service = mockStatic(CleanupService.class)) {
            router.execute(sender, null, "co", new String[] { "cleanup", "run" });
            when(sender.hasPermission("coreprotect.cleanup")).thenReturn(true);
            for (String[] args : List.of(new String[] { "cleanup", "status", "extra" },
                    new String[] { "cleanup", "stop", "extra" }, new String[] { "cleanup", "run", "a", "b" },
                    new String[] { "cleanup", "run", "" }, new String[] { "cleanup", "typo" })) {
                router.execute(sender, null, "hp", args);
            }
            service.verifyNoInteractions();
        }
    }

    @Test
    void acceptsLegacyPurgePermissionForRoutingAndCompletion() {
        Player player = mock(Player.class);
        when(player.hasPermission("coreprotect.purge")).thenReturn(true);
        try (MockedStatic<CleanupService> service = mockStatic(CleanupService.class)) {
            router.execute(player, null, "co", new String[] { "cleanup", "stop" });
            service.verify(CleanupService::stop);
        }
        assertEquals(List.of("cleanup"), new TabHandler(router).onTabComplete(player, null, "hp", new String[] { "cle" }));
    }

    @Test
    void completesOnlyMatchingConfiguredRulesForRunAndDryrun() {
        Config config = new Config();
        config.SCHEDULED_CLEANUP = CleanupSettings.parse("""
                scheduled-cleanup:
                  rules:
                    - {name: OldChat, tables: [chat], retain: 7d, actor-mode: all}
                    - {name: OldItems, tables: [item], retain: 7d, actor-mode: all}
                """, warning -> { throw new AssertionError(warning); });
        Player admin = mock(Player.class);
        when(admin.hasPermission("coreprotect.cleanup")).thenReturn(true);
        TabHandler tab = new TabHandler(router);
        try (MockedStatic<Config> configs = mockStatic(Config.class)) {
            configs.when(Config::getGlobal).thenReturn(config);
            for (String action : List.of("run", "dryrun")) {
                assertEquals(List.of("OldChat"), tab.onTabComplete(admin, null, "co", new String[] { "cleanup", action, "oldc" }));
            }
        }
    }

    @Test
    void filtersCompletionsBeforeLookingUpRulesOrGenericLookupArguments() {
        Player player = mock(Player.class);
        when(player.hasPermission("coreprotect.lookup")).thenReturn(true);
        TabHandler tab = new TabHandler(router);
        assertEquals(List.of(), tab.onTabComplete(player, null, "hp", new String[] { "cle" }));
        assertEquals(List.of(), tab.onTabComplete(player, null, "hp", new String[] { "cleanup", "run", "a:" }));
        when(player.hasPermission("coreprotect.cleanup")).thenReturn(true);
        assertEquals(List.of("cleanup"), tab.onTabComplete(player, null, "co", new String[] { "cle" }));
        assertEquals(List.of("dryrun"), tab.onTabComplete(player, null, "hp", new String[] { "cleanup", "dr" }));
        assertEquals(List.of(), tab.onTabComplete(player, null, "hp", new String[] { "cleanup", "status", "" }));
    }
}
