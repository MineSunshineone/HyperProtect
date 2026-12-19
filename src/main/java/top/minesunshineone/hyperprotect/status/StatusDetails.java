package top.minesunshineone.hyperprotect.status;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

/** Additional status fields without changing the public StatusSnapshot constructor. */
public final class StatusDetails {
    private StatusDetails() {}

    private static final String MINT = "§x§7§8§e§5§c§4";
    private static final String GOLD = "§x§f§f§c§f§8§3";
    private static final String BAR = Color.DARK_GREY + "┃ " + Color.GREY;
    private static final String ACCENT_BAR = MINT + "┃ " + Color.GREY;

    public static String heading(String name, String suffix) {
        return MINT + "§l" + name + "§r  " + Color.GREY + suffix;
    }

    public static String versions(ReleaseStatus release, String initialDbVersion) {
        String latest = switch (release.state()) {
            case DISABLED -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_DISABLED);
            case PENDING -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_PENDING);
            case UNAVAILABLE -> Color.YELLOW + Phrase.build(Phrase.STATUS_UPDATE_UNAVAILABLE);
            case CACHED -> Color.GREY + Phrase.build(Phrase.STATUS_UPDATE_CACHED, tag(release.version()));
            case CHECKED -> release.updateAvailable()
                    ? Color.YELLOW + Phrase.build(Phrase.STATUS_UPDATE_AVAILABLE, tag(release.version()))
                    : Color.WHITE + tag(release.version());
        };
        String line = Color.GREY + Phrase.build(Phrase.LATEST_VERSION, latest);
        if (initialDbVersion != null && !initialDbVersion.isBlank()) {
            line += "    " + Color.GREY + Phrase.build(Phrase.FIRST_VERSION, Color.WHITE + tag(initialDbVersion));
        }
        return line;
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT).withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter FIRST = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());
    private static final String UNKNOWN = "—";

    public static String storageSummary(StorageStatus stats) {
        long now = Instant.now().getEpochSecond();
        Long first = validFirst(stats.firstVersionTime(), now);
        return line(Phrase.STATUS_BRIEF_SUMMARY, age(first, now), timestamp(first, DATE), size(stats.databaseBytes()));
    }

    private static Long validFirst(Long first, long now) {
        return first != null && first > 0 && first <= now ? first : null;
    }

    private static String age(Long first, long now) {
        return first == null ? UNKNOWN : duration(now - first);
    }

    public static String navigation(String label, boolean toDetail) {
        String command = "/" + label + " status" + (toDetail ? " detail" : "");
        String caption = toDetail ? Phrase.build(Phrase.STATUS_STORAGE_LINK) + " ›" : "‹ " + Phrase.build(Phrase.STATUS_STORAGE_BACK);
        return Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_CLICK + "|" + Chat.escapeComponent(command) + "|"
                + Chat.escapeComponent(MINT + caption) + Chat.COMPONENT_TAG_CLOSE;
    }

    public static List<String> storagePage(String label, DatabaseType type, StorageStatus stats, long trackedBytes) {
        List<String> lines = new ArrayList<>(7);
        lines.add(heading("HyperProtect", Phrase.build(Phrase.STATUS_STORAGE_HEADER)));
        long now = Instant.now().getEpochSecond();
        Long first = validFirst(stats.firstVersionTime(), now);
        lines.add(BAR + line(Phrase.STATUS_STORAGE_AGE, age(first, now), timestamp(first, FIRST)));
        lines.add(BAR + line(Phrase.STATUS_STORAGE_DATABASE, size(stats.databaseBytes()))
                + "    " + line(Phrase.STATUS_HP_MEMORY_ESTIMATE, size(trackedBytes)));
        if (type != null && type.isTimescaleDB()) {
            appendCompression(lines, stats, now);
        }
        else if (type != null) {
            lines.add(Color.GREY + Phrase.build(Phrase.STATUS_STORAGE_NOT_TS));
        }
        if (stats.databaseBytes() == null || (type != null && type.isTimescaleDB() && stats.schedule() == null)) {
            lines.add(Color.YELLOW + Phrase.build(Phrase.STATUS_STORAGE_NO_STATS));
        }
        lines.add(navigation(label, false));
        return lines;
    }

    private static void appendCompression(List<String> lines, StorageStatus stats, long now) {
        var last = stats.last();
        if (last != null) {
            lines.add(ACCENT_BAR + line(Phrase.STATUS_STORAGE_PREVIOUS, scheduleTime(last.createdAt(), now),
                    size(last.beforeBytes()), MINT + size(last.afterBytes())));
        }
        var schedule = stats.schedule();
        if (schedule == null) return;
        if (schedule.policies() == 0) {
            lines.add(BAR + Phrase.build(Phrase.STATUS_STORAGE_NO_POLICY));
            return;
        }
        if (schedule.paused() < schedule.policies()) {
            String check = scheduleTime(schedule.nextCheck(), now);
            if (schedule.firstCold() == null && schedule.shortestWindow() != null) {
                String window = interval(schedule.shortestWindow());
                if (!schedule.shortestWindow().equals(schedule.longestWindow())) {
                    window += "–" + interval(schedule.longestWindow());
                }
                lines.add(BAR + line(Phrase.STATUS_STORAGE_IDLE_WINDOW, window, check));
            }
            else {
                lines.add(BAR + line(Phrase.STATUS_STORAGE_WINDOW, scheduleTime(schedule.firstCold(), now), check));
            }
            if (schedule.estimatedStart() != null) {
                String next = GOLD + scheduleTime(schedule.estimatedStart(), now);
                String input = size(schedule.inputBytes());
                lines.add(BAR + (schedule.estimatedBytes() == null
                        ? line(Phrase.STATUS_STORAGE_INPUT, next, input)
                        : line(Phrase.STATUS_STORAGE_FORECAST, next, input, size(schedule.estimatedBytes()))));
            }
        }
        if (schedule.paused() > 0) {
            lines.add(Color.YELLOW + Phrase.build(Phrase.STATUS_STORAGE_PAUSED, Integer.toString(schedule.paused())));
        }
        if (schedule.failed() > 0) {
            lines.add(Color.RED + Phrase.build(Phrase.STATUS_STORAGE_FAILED, Integer.toString(schedule.failed())));
        }
    }

    private static String line(Phrase phrase, String... values) {
        for (int i = 0; i < values.length; i++) values[i] = Color.WHITE + values[i] + Color.GREY;
        return Color.GREY + Phrase.build(phrase, values);
    }

    private static String scheduleTime(Long seconds, long now) {
        if (seconds == null || seconds <= 0 || seconds > 253402300799L) return UNKNOWN;
        var time = Instant.ofEpochSecond(seconds).atZone(SHORT.getZone());
        return (time.getYear() == Instant.ofEpochSecond(now).atZone(SHORT.getZone()).getYear() ? SHORT : FIRST).format(time);
    }

    private static String timestamp(Long seconds, DateTimeFormatter format) {
        if (seconds == null || seconds <= 0 || seconds > 253402300799L) return UNKNOWN;
        return format.format(Instant.ofEpochSecond(seconds));
    }

    private static String interval(long seconds) {
        if (seconds % 86400 == 0) return seconds / 86400 + "d";
        if (seconds % 3600 == 0) return seconds / 3600 + "h";
        return duration(seconds);
    }

    private static String duration(long seconds) {
        if (seconds >= 86400) return seconds / 86400 + "d " + seconds / 3600 % 24 + "h " + seconds / 60 % 60 + "m";
        if (seconds >= 3600) return seconds / 3600 + "h " + seconds / 60 % 60 + "m";
        if (seconds >= 60) return seconds / 60 + "m " + seconds % 60 + "s";
        return seconds + "s";
    }

    private static String size(Long bytes) {
        if (bytes == null) return UNKNOWN;
        String[] units = {"B", "KiB", "MiB", "GiB", "TiB", "PiB"};
        double amount = bytes;
        int unit = 0;
        while (Math.abs(amount) >= 1024 && unit < units.length - 1) {
            amount /= 1024;
            unit++;
        }
        return unit == 0 ? bytes + " B" : String.format(Locale.ROOT, "%.2f %s", amount, units[unit]);
    }

    private static String tag(String version) {
        return version.startsWith("v") || version.startsWith("V") ? version : "v" + version;
    }
}
