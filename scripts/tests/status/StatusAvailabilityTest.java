package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import com.zaxxer.hikari.HikariDataSource;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.services.CoreProtectRuntime;
import top.minesunshineone.hyperprotect.status.StorageStatus;

class StatusAvailabilityTest {
    private final HikariDataSource write = ConfigHandler.hikariDataSource, read = ConfigHandler.readOnlyHikariDataSource;
    private final DatabaseType type = ConfigHandler.databaseType;
    private final String prefix = ConfigHandler.prefix;
    private final boolean reachable = ConfigHandler.databaseReachable;
    private final CountDownLatch blocked = new CountDownLatch(1);

    @AfterEach void restore() {
        blocked.countDown();
        CommandExecutorPool.resetForTesting();
        StorageStatus.invalidateCache();
        ConfigHandler.hikariDataSource = write;
        ConfigHandler.readOnlyHikariDataSource = read;
        ConfigHandler.databaseType = type;
        ConfigHandler.prefix = prefix;
        ConfigHandler.databaseReachable = reachable;
    }

    @Test void pendingLookupDoesNotThrottleStatusForTheSamePlayer() {
        Player sender = mock(Player.class);
        try (var lookup = CommandThrottle.tryAcquire(sender, 100);
                var overview = CommandThrottle.tryAcquireStatus(sender, false, 3000);
                var detail = CommandThrottle.tryAcquireStatus(sender, true, 3000)) {
            assertNotNull(lookup);
            assertNotNull(overview);
            assertNotNull(detail);
            assertNull(CommandThrottle.tryAcquireStatus(sender, false, 3000));
            assertNull(CommandThrottle.tryAcquireStatus(sender, true, 3000));
            CommandThrottle.clearConnection(sender);
            assertFalse(overview.isCurrent());
            assertFalse(detail.isCurrent());
        }
    }

    @Test void saturatedLookupsDoNotBlockStatus() throws Exception {
        CommandExecutorPool.configureLookupPoolForTesting(1,1,1);
        CountDownLatch started = new CountDownLatch(1), replied = new CountDownLatch(1);
        assertTrue(CommandExecutorPool.submitLookup(() -> {
            started.countDown();
            try { blocked.await(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertTrue(CommandExecutorPool.submitLookup(() -> {}));
        assertFalse(CommandExecutorPool.submitLookup(() -> {}));
        assertTrue(CommandExecutorPool.submitStatus(null, replied::countDown));
        assertTrue(replied.await(1, TimeUnit.SECONDS));
    }

    @Test void blockedJdbcDoesNotHoldEitherPageOrStartMoreProbes() throws Exception {
        HikariDataSource pool = mock(HikariDataSource.class);
        ConfigHandler.hikariDataSource = ConfigHandler.readOnlyHikariDataSource = pool;
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        ConfigHandler.databaseReachable = true;
        AtomicInteger borrows = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1), replied = new CountDownLatch(1);
        when(pool.getConnection()).thenAnswer(invocation -> {
            borrows.incrementAndGet();
            started.countDown();
            blocked.await(5, TimeUnit.SECONDS);
            return null;
        });
        var cache = CoreProtectRuntime.active().commandState().storageStatus();
        assertTrue(CommandExecutorPool.submitStatus(null, () -> {
            for (int i = 0; i < 10; i++) {
                assertSame(StorageStatus.UNKNOWN, cache.forCommand(ConfigHandler.databaseType, "hp_", i % 2 == 0));
            }
            replied.countDown();
        }));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertTrue(replied.await(1, TimeUnit.SECONDS));
        assertEquals(1, borrows.get());
        assertTrue(ConfigHandler.databaseReachable);
    }
}
