package top.minesunshineone.hyperprotect.config;

/** Shared by the live configuration, early bootstrap and the offline PG sizing helper.
 * Fractions are relative to the JVM maximum heap, never the physical host's RAM. */
public record MemoryPolicy(Target queue, int spillMultiplier, Target cache, Target dedup, Target rollback) {
    private static final long MIB = 1L << 20;
    public static final double AUTO_QUEUE_FRACTION = 0.0030;
    public static final int AUTO_QUEUE_MIN_MIB = 32;
    public static final int AUTO_QUEUE_MAX_MIB = 512;

    public static final MemoryPolicy AUTO = new MemoryPolicy(
            new Target(AUTO_QUEUE_FRACTION, AUTO_QUEUE_MIN_MIB, AUTO_QUEUE_MAX_MIB), 4,
            new Target(0.0012, 16, 256), new Target(0.0010, 8, 256), new Target(1.0 / 16, 16, 2048));
    public static final MemoryPolicy LOW = new MemoryPolicy(new Target(0.0008, 16, 128), 2,
            new Target(0.0004, 8, 64), new Target(0.0002, 2, 16), new Target(1.0 / 32, 8, 512));
    public static final MemoryPolicy BALANCED = new MemoryPolicy(new Target(0.0015, 32, 256), 4,
            new Target(0.0008, 16, 128), new Target(0.0004, 4, 32), new Target(1.0 / 20, 16, 1024));
    public static final MemoryPolicy HIGH = new MemoryPolicy(new Target(0.0050, 64, 512), 4,
            new Target(0.0020, 32, 512), new Target(0.0020, 16, 512), new Target(1.0 / 8, 32, 4096));

    public record Target(double fraction, int minMiB, int maxMiB) {
        public long bytes(long maxHeap) {
            return Math.clamp(Math.round(maxHeap * fraction), minMiB * MIB, maxMiB * MIB);
        }
    }
}
