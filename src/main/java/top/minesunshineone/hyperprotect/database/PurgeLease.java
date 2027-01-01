package top.minesunshineone.hyperprotect.database;

import net.coreprotect.consumer.Consumer.OperationStartResult;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.ConsumerState;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;

import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;

/** One admission and matching release for manual and scheduled retention. Exclusive
 * maintenance pauses the writer; an online claim still excludes reload, purge and rollback. */
public final class PurgeLease implements AutoCloseable {
    private final ConsumerState owner = ConsumerState.active();
    private final boolean online;
    private final OperationStartResult result;
    private boolean closed;

    private PurgeLease(boolean online) {
        this.online = online;
        result = Consumer.claimPurge(owner, online, false);
    }

    public static PurgeLease acquire(DatabaseType dialect, PurgeFilter filter) {
        return new PurgeLease(dialect != null && dialect.isPostgreSQL() && PostgresPurgeExecutor.canRunOnline(filter));
    }

    public boolean online() { return online; }
    public OperationStartResult result() { return result; }
    public boolean acquired() { return result == OperationStartResult.STARTED; }

    @Override public void close() {
        if (closed || !acquired()) return;
        closed = true;
        Consumer.releasePurge(owner, online);
    }
}
