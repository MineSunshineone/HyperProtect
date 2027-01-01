package net.coreprotect.services;

import net.coreprotect.command.CommandThrottle;
import net.coreprotect.command.DatabaseCommand;
import net.coreprotect.command.InspectorIndicators;
import net.coreprotect.command.lookup.LookupPageCache;
import net.coreprotect.config.CommandSessions;
import net.coreprotect.database.lookup.InspectorCountCache;

import top.minesunshineone.hyperprotect.status.StorageStatusCache;

/** One set of transient caches and admission tokens per runtime, never shared by successive plugin instances. */
public final class RuntimeCommandState {
    private final DatabaseCommand databaseCommand = new DatabaseCommand();
    private final InspectorIndicators indicators = new InspectorIndicators();
    private final CommandSessions sessions = new CommandSessions();
    private final LookupPageCache lookupPages = new LookupPageCache();
    private volatile InspectorCountCache inspectorCounts = new InspectorCountCache();
    private final CommandThrottle.State throttles = new CommandThrottle.State();
    private final StorageStatusCache storageStatus = new StorageStatusCache();

    RuntimeCommandState() {}

    public DatabaseCommand databaseCommand() { return databaseCommand; }
    public InspectorIndicators indicators() { return indicators; }
    public CommandSessions sessions() { return sessions; }
    public LookupPageCache lookupPages() { return lookupPages; }
    public InspectorCountCache inspectorCounts() { return inspectorCounts; }
    public CommandThrottle.State throttles() { return throttles; }
    public StorageStatusCache storageStatus() { return storageStatus; }

    public void forgetLookup(String name) {
        lookupPages.forget(name);
        inspectorCounts.forget(name);
    }

    public void clearLookups() {
        lookupPages.clear();
        // A count still in flight may populate the retired cache, never the new generation.
        inspectorCounts = new InspectorCountCache();
    }
}
