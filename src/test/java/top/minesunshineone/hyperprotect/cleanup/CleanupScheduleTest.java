package top.minesunshineone.hyperprotect.cleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;

class CleanupScheduleTest {
    private static Instant next(String now, String zone, String at, long delay, String last, boolean startup) {
        var config = new CleanupSettings(true, LocalTime.parse(at), ZoneId.of(zone), delay, 2, 0, 1, true, List.of());
        return CleanupService.nextRun(Instant.parse(now), config, last == null ? null : LocalDate.parse(last), startup).toInstant();
    }

    @Test void localDateRatherThanUtcControlsCatchupAndRestart() {
        String now = "2026-10-01T21:00:00Z"; // 05:00 the next day in Shanghai
        assertEquals(Instant.parse("2026-10-01T21:01:00Z"), next(now, "Asia/Shanghai", "04:00", 60, null, true));
        for (boolean startup : List.of(true, false)) {
            assertEquals(Instant.parse("2026-10-02T20:00:00Z"), next(now, "Asia/Shanghai", "04:00", 60, "2026-10-02", startup));
        }
        assertEquals(Instant.parse("2026-10-02T20:00:00Z"), next(now, "Asia/Shanghai", "04:00", 0, null, true));
        assertEquals(Instant.parse("2026-10-02T20:00:00Z"), next(now, "Asia/Shanghai", "04:00", 60, null, false));
    }

    @Test void usesUpcomingTimeAndNeverSchedulesYesterdayAfterMidnight() {
        Instant today = Instant.parse("2026-10-01T04:00:00Z");
        assertEquals(today, next("2026-10-01T03:59:59Z", "UTC", "04:00", 60, null, true));
        assertEquals(today, next(today.toString(), "UTC", "04:00", 60, null, true));
        assertEquals(today.plusSeconds(86400), next("2026-10-01T23:59:50Z", "UTC", "04:00", 60, null, true));
    }

    @Test void dstGapMovesForwardAndOverlapDoesNotRunTwice() {
        assertEquals(Instant.parse("2026-03-08T07:30:00Z"), next("2026-03-08T06:50:00Z", "America/New_York", "02:30", 0, null, false));
        assertEquals(Instant.parse("2026-11-02T06:30:00Z"), next("2026-11-01T06:00:00Z", "America/New_York", "01:30", 60, "2026-11-01", true));
    }
}
