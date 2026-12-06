package top.minesunshineone.hyperprotect.cleanup;

/** Cross-thread admission shared with the standalone MySQL importer. The consumer's own
 * background-purge claim separately excludes rollback, manual purge and database reload. */
public final class MaintenanceGate {
    private static String owner;

    private MaintenanceGate() {}

    public static synchronized boolean tryAcquire(String name) {
        if (owner != null) return false;
        owner = java.util.Objects.requireNonNull(name);
        return true;
    }

    public static synchronized void release(String name) {
        if (!name.equals(owner)) throw new IllegalStateException("Not the maintenance owner: " + name);
        owner = null;
    }
}
