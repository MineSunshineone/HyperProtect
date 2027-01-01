package net.coreprotect.config;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import net.coreprotect.database.PurgePolicy;

/** A named world is only valid with independent event tables, never with partition drops. */
public record AutoPurgePolicy(LocalTime dailyAt, List<String> tables, String world) {
    public static final AutoPurgePolicy DEFAULT = new AutoPurgePolicy(null, PurgePolicy.getPurgeableTables(), "*");

    public AutoPurgePolicy {
        tables = List.copyOf(tables);
        if (tables.equals(PurgePolicy.getPurgeableTables())) {
            if (!world.equals("*")) throw new IllegalArgumentException("auto-purge-world requires explicit auto-purge-tables");
        }
        else if (tables.isEmpty() || tables.stream().anyMatch(t -> !PurgePolicy.isWorldScoped(t) || t.equals("block"))) {
            throw new IllegalArgumentException("invalid auto-purge-tables; use all or a list of independent event tables");
        }
        if (world.isBlank()) throw new IllegalArgumentException("empty auto-purge-world");
    }

    public boolean allTables() {
        return tables.equals(PurgePolicy.getPurgeableTables());
    }

    static AutoPurgePolicy parse(String time, String selection, String world) {
        LocalTime daily = null;
        if (time != null && !time.equalsIgnoreCase("interval")) {
            if (!time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
                throw new IllegalArgumentException("auto-purge-time must be interval or HH:mm");
            }
            daily = LocalTime.parse(time);
        }
        boolean all = selection == null || selection.equalsIgnoreCase("all");
        List<String> tables = all ? PurgePolicy.getPurgeableTables()
                : Arrays.stream(selection.toLowerCase(Locale.ROOT).split(",", -1)).map(String::strip).distinct().toList();
        if (!all && tables.contains("block")) throw new IllegalArgumentException("block requires auto-purge-tables: all");
        return new AutoPurgePolicy(daily, tables, world == null ? "*" : world);
    }
}
