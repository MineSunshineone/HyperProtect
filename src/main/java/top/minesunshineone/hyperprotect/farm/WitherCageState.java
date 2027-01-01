package top.minesunshineone.hyperprotect.farm;

import java.util.Objects;

/**
 * Lightweight per-Wither cage detector (~160B per tracked Wither, bounded at 4,096 Withers).
 * Detects when a Wither stays within a <=5x5x5 bounding box with >80% coordinate revisits;
 * instantaneously clears caged flag the moment the Wither breaks out of the 5-block span.
 */
final class WitherCageState {
    private static final int WINDOW_SECONDS = 60;
    private static final int MAX_CAGE_SPAN = 5;
    private static final int MIN_SAMPLES = 8;
    private static final int RING_SIZE = 16;

    private final long[] recentCoords = new long[RING_SIZE];
    private int ringCount;
    private int ringCursor;
    private int windowStartSec;
    private int minX, maxX, minY, maxY, minZ, maxZ;
    private int totalBreaks;
    private int revisitBreaks;
    private volatile boolean caged;
    private volatile String world;

    boolean inWorld(String name) {
        return Objects.equals(world, name);
    }

    synchronized boolean recordBreak(String worldName, long packedCoord, int x, int y, int z, int nowSec) {
        if (!inWorld(worldName) || totalBreaks == 0 || nowSec - windowStartSec > WINDOW_SECONDS || nowSec < windowStartSec) {
            world = worldName;
            resetWindow(packedCoord, x, y, z, nowSec);
            return false;
        }

        int nextMinX = Math.min(minX, x);
        int nextMaxX = Math.max(maxX, x);
        int nextMinY = Math.min(minY, y);
        int nextMaxY = Math.max(maxY, y);
        int nextMinZ = Math.min(minZ, z);
        int nextMaxZ = Math.max(maxZ, z);

        boolean escaped = (nextMaxX - nextMinX) > MAX_CAGE_SPAN
                || (nextMaxY - nextMinY) > MAX_CAGE_SPAN
                || (nextMaxZ - nextMinZ) > MAX_CAGE_SPAN;

        if (escaped) {
            // Wither broke out of cage -> immediately disarm cage suppression!
            resetWindow(packedCoord, x, y, z, nowSec);
            return false;
        }

        minX = nextMinX;
        maxX = nextMaxX;
        minY = nextMinY;
        maxY = nextMaxY;
        minZ = nextMinZ;
        maxZ = nextMaxZ;

        boolean revisit = false;
        int limit = Math.min(ringCount, RING_SIZE);
        for (int i = 0; i < limit; i++) {
            if (recentCoords[i] == packedCoord) {
                revisit = true;
                break;
            }
        }
        if (!revisit) {
            recentCoords[ringCursor] = packedCoord;
            ringCursor = (ringCursor + 1) & (RING_SIZE - 1);
            if (ringCount < RING_SIZE) {
                ringCount++;
            }
        }
        else {
            revisitBreaks++;
        }
        totalBreaks++;

        // Revisit ratio > 80% over at least MIN_SAMPLES breaks inside <= 5x5x5 box
        caged = totalBreaks >= MIN_SAMPLES && (revisitBreaks * 100 > totalBreaks * 80);
        return caged;
    }

    private void resetWindow(long packedCoord, int x, int y, int z, int nowSec) {
        this.windowStartSec = nowSec;
        this.minX = x;
        this.maxX = x;
        this.minY = y;
        this.maxY = y;
        this.minZ = z;
        this.maxZ = z;
        this.totalBreaks = 1;
        this.revisitBreaks = 0;
        this.ringCount = 1;
        this.ringCursor = 1;
        this.recentCoords[0] = packedCoord;
        this.caged = false;
    }

    boolean isCaged() {
        return caged;
    }
}
