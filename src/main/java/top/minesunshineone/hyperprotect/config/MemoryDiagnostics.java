package top.minesunshineone.hyperprotect.config;

import java.text.NumberFormat;
import java.util.Locale;

import net.coreprotect.config.MemoryConfig;
import net.coreprotect.consumer.BoundedDiskSpillQueue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.language.Phrase;
import top.minesunshineone.hyperprotect.database.postgres.DeduplicationStore;
import top.minesunshineone.hyperprotect.ingest.AuditIngestQueue;
import top.minesunshineone.hyperprotect.rollback.RollbackReadBudget;

/** Read-only diagnostics. Never resize or drain the live queue from status/reload output. */
public final class MemoryDiagnostics {
    private MemoryDiagnostics() {}

    /** Estimated tracked payloads, not the process heap, a configured budget, or a full retained-size census. */
    public static long estimatedCoreBytes(BoundedDiskSpillQueue queue) {
        return (queue == null ? 0L : queue.estimatedResidentBytes())
                + FarmControlEngine.active().estimatedTableBytes()
                + Database.deduplicationStore().estimatedResidentBytes()
                + RollbackReadBudget.activeSampledBytes();
    }

    public static String restartNote(int activeCapacity, MemoryConfig configured) {
        if (activeCapacity <= 0 || activeCapacity == configured.queueCapacity()) return "";
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.US);
        return Phrase.build(Phrase.RELOAD_NOTE_QUEUE_CAPACITY,
                nf.format(activeCapacity), nf.format(configured.queueCapacity()));
    }

    public static String queue(AuditIngestQueue.Load load, NumberFormat nf) {
        return Phrase.build(Phrase.STATUS_QUEUE_BUFFERED, nf.format(load.buffered()), nf.format(load.retrying()),
                nf.format(load.reserve()), nf.format(load.capacity()));
    }

    public static String dedup(DeduplicationStore.Metrics stats, NumberFormat nf) {
        long requests = stats.hits() + stats.misses();
        String rate = requests == 0 ? "—" : String.format(Locale.ROOT, "%.1f%%", 100.0 * stats.hits() / requests);
        return Phrase.build(Phrase.STATUS_MEMORY_DEDUP, MemoryConfig.formatCompactSize(stats.budgetBytes()),
                rate, nf.format(requests), nf.format(stats.evictions()));
    }

    public static String rollback(MemoryConfig config, long maxHeap, long usedHeap) {
        long configured = config.rollbackBytes();
        long allowed = RollbackReadBudget.effectiveLimit(configured, maxHeap, usedHeap);
        String value = Phrase.build(config.elasticRollback() ? Phrase.STATUS_ROLLBACK_ELASTIC : Phrase.STATUS_ROLLBACK_FIXED,
                MemoryConfig.formatCompactSize(configured));
        if (allowed >= configured) return value;
        return value + " (" + Phrase.build(Phrase.STATUS_MEMORY_AVAILABLE, MemoryConfig.formatCompactSize(allowed)) + ")";
    }
}
