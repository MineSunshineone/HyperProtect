package top.minesunshineone.hyperprotect.database.postgres;

import java.util.stream.Collectors;

import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.capability.TimescaleVersionProfile;

/** Optional status queries. Keep catalog-layout compatibility out of the status renderer. */
public final class TimescaleStorageSql {
    private TimescaleStorageSql() {}

    private static String events(TablePrefix prefix) {
        return PostgresSchema.ALL_EVENT_TABLES.stream().map(prefix::table)
                .map(name -> "'" + name + "'").collect(Collectors.joining(","));
    }

    // Old layouts have an output chunk with an actual compression timestamp. New layouts
    // use compressed_chunk_id=0. Rank those by the stats write transaction, not the event
    // time; omit the timestamp rather than claiming the source chunk's creation time.
    public static String latestCompression(TablePrefix prefix) {
        return """
                SELECT extract(epoch FROM output.creation_time),
                       sizes.uncompressed_heap_size + sizes.uncompressed_index_size + sizes.uncompressed_toast_size,
                       sizes.compressed_heap_size + sizes.compressed_index_size + sizes.compressed_toast_size
                FROM _timescaledb_catalog.hypertable h
                JOIN _timescaledb_catalog.chunk src
                  ON src.hypertable_id=h.id AND COALESCE((to_jsonb(src)->>'dropped')::boolean, false) = false
                JOIN _timescaledb_catalog.compression_chunk_size sizes ON sizes.chunk_id=src.id
                LEFT JOIN _timescaledb_catalog.chunk output
                  ON output.id=sizes.compressed_chunk_id AND COALESCE((to_jsonb(output)->>'dropped')::boolean, false) = false
                WHERE h.schema_name=current_schema() AND h.table_name IN (%s)
                  AND (sizes.compressed_chunk_id=0 OR isfinite(output.creation_time))
                ORDER BY age(sizes.xmin), output.creation_time DESC NULLS LAST, src.id DESC LIMIT 1
                """.formatted(events(prefix));
    }

    // Schedule each chunk against its own policy before picking the earliest batch. Only
    // measure at most 64 relations. On larger backlogs keep the ETA but omit the size,
    // rather than locking hundreds of chunks or presenting a partial sum as the total.
    public static String nextCompression(TablePrefix prefix, TimescaleVersionProfile profile) {
        return """
                WITH policies AS (
                    SELECT j.job_id, j.hypertable_name, j.scheduled, js.last_run_status,
                           CASE WHEN j.scheduled AND isfinite(js.next_start) THEN extract(epoch FROM js.next_start) END AS check_at,
                           extract(epoch FROM j.schedule_interval) AS period_seconds,
                           CASE WHEN COALESCE(j.config->>'compress_after', j.config->>'after') ~ '^[0-9]+$'
                                THEN COALESCE(j.config->>'compress_after', j.config->>'after')::numeric END AS age_seconds
                    FROM timescaledb_information.jobs j
                    LEFT JOIN timescaledb_information.job_stats js USING (job_id)
                    WHERE j.hypertable_schema=current_schema() AND j.hypertable_name IN (%s)
                      AND j.proc_name IN %s
                ), candidates AS (
                    SELECT p.*, c.chunk_schema, c.chunk_name, c.range_end_integer + p.age_seconds AS cold_at
                    FROM policies p JOIN timescaledb_information.chunks c USING (hypertable_name)
                    WHERE c.hypertable_schema=current_schema() AND NOT c.is_compressed AND p.scheduled
                      AND c.range_end_integer IS NOT NULL AND p.age_seconds IS NOT NULL
                ), projected AS (
                    SELECT *, check_at + greatest(0, ceil((cold_at - check_at) / period_seconds)) * period_seconds AS due
                    FROM candidates WHERE period_seconds > 0 AND check_at >= extract(epoch FROM now())
                ), upcoming AS (
                    SELECT job_id, hypertable_name, due FROM projected ORDER BY due, job_id LIMIT 1
                ), limited AS (
                    SELECT p.hypertable_name, p.due, p.chunk_schema, p.chunk_name
                    FROM upcoming u JOIN projected p USING (job_id, due) LIMIT 65
                ), batch AS (
                    SELECT hypertable_name, due,
                           CASE WHEN count(*) <= 64 THEN array_agg(format('%%I.%%I', chunk_schema, chunk_name)) END AS names
                    FROM limited GROUP BY hypertable_name, due
                ), measured AS MATERIALIZED (
                    SELECT hypertable_name, due, current_setting('block_size')::numeric AS page_bytes,
                           (SELECT sum(pg_total_relation_size(name::regclass)) FROM unnest(names) AS name) AS bytes
                    FROM batch
                ), summary AS (
                    SELECT count(*) AS policies, count(*) FILTER (WHERE NOT scheduled) AS paused,
                           count(*) FILTER (WHERE last_run_status='Failed') AS failed, min(check_at) AS next_check,
                           (SELECT min(cold_at) FROM candidates) AS first_cold,
                           min(age_seconds) FILTER (WHERE scheduled) AS shortest_window,
                           max(age_seconds) FILTER (WHERE scheduled) AS longest_window FROM policies
                )
                SELECT s.policies, s.paused, s.failed, s.next_check, s.first_cold, b.due, b.bytes,
                       ceil(b.bytes * nullif(history.after_compression_total_bytes, 0)
                             / nullif(history.before_compression_total_bytes, 0) / b.page_bytes) * b.page_bytes,
                       s.shortest_window, s.longest_window
                FROM summary s LEFT JOIN measured b ON true
                LEFT JOIN LATERAL %s(
                    CASE WHEN b.bytes IS NOT NULL THEN
                        (quote_ident(current_schema()) || '.' || quote_ident(b.hypertable_name))::regclass END) history ON true
                """.formatted(events(prefix), TimescaleVersionProfile.COMPRESSION_POLICY_JOB_PROCS_SQL, profile.hypertableStatsFunction());
    }
}
