package net.coreprotect.utility;

import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

final class TrackedLocation {
    static final long UNLOADED_CACHE_RETENTION_MILLIS = 3_600_000L;

    final UUID worldId;
    final int chunkX;
    final int chunkZ;
    private final double x;
    private final double y;
    private final double z;
    private final float yaw;
    private final float pitch;
    private final boolean loaded;
    private final long verifiedEpoch;
    private final long pendingVerificationEpoch;
    private final long retainedUntil;

    private TrackedLocation(UUID worldId, int chunkX, int chunkZ, double x, double y, double z, float yaw, float pitch, boolean loaded, long verifiedEpoch, long pendingVerificationEpoch, long retainedUntil) {
        this.worldId = worldId;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
        this.pitch = pitch;
        this.loaded = loaded;
        this.verifiedEpoch = verifiedEpoch;
        this.pendingVerificationEpoch = pendingVerificationEpoch;
        this.retainedUntil = retainedUntil;
    }

    private static long computeRetentionMillis(boolean loaded, long verifiedEpoch, long pendingVerificationEpoch) {
        if (loaded) {
            return 0L;
        }
        long ttl = (pendingVerificationEpoch < 0L && verifiedEpoch >= 0L)
                ? UNLOADED_CACHE_RETENTION_MILLIS
                : (UNLOADED_CACHE_RETENTION_MILLIS * 2L);
        return System.currentTimeMillis() + ttl;
    }

    static TrackedLocation from(Location location, boolean loaded, long verifiedEpoch) {
        long retention = computeRetentionMillis(loaded, verifiedEpoch, -1L);
        return new TrackedLocation(location.getWorld().getUID(), location.getBlockX() >> 4, location.getBlockZ() >> 4, location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch(), loaded, verifiedEpoch, -1L, retention);
    }

    boolean isLoaded() {
        return loaded;
    }

    boolean isVerified(long epoch) {
        return verifiedEpoch == epoch;
    }

    boolean isPendingVerification(long epoch) {
        return pendingVerificationEpoch == epoch;
    }

    TrackedLocation withVerifiedEpoch(long epoch) {
        long retention = computeRetentionMillis(loaded, epoch, -1L);
        return new TrackedLocation(worldId, chunkX, chunkZ, x, y, z, yaw, pitch, loaded, epoch, -1L, retention);
    }

    TrackedLocation withLoaded(boolean value) {
        if (loaded == value) {
            return this;
        }
        long retention = computeRetentionMillis(value, verifiedEpoch, pendingVerificationEpoch);
        return new TrackedLocation(worldId, chunkX, chunkZ, x, y, z, yaw, pitch, value, verifiedEpoch, pendingVerificationEpoch, retention);
    }

    TrackedLocation withPendingVerification(long epoch) {
        long retention = computeRetentionMillis(loaded, verifiedEpoch, epoch);
        return new TrackedLocation(worldId, chunkX, chunkZ, x, y, z, yaw, pitch, loaded, verifiedEpoch, epoch, retention);
    }

    boolean isExpired(long now) {
        return !loaded && retainedUntil > 0L && retainedUntil < now;
    }

    boolean matches(Location location) {
        return location != null && location.getWorld() != null && worldId.equals(location.getWorld().getUID())
                && Location.locToBlock(x) == location.getBlockX()
                && Location.locToBlock(y) == location.getBlockY()
                && Location.locToBlock(z) == location.getBlockZ();
    }

    boolean matchesSection(Location location) {
        return location != null && location.getWorld() != null && worldId.equals(location.getWorld().getUID())
                && (Location.locToBlock(x) >> 4) == (location.getBlockX() >> 4)
                && (Location.locToBlock(y) >> 4) == (location.getBlockY() >> 4)
                && (Location.locToBlock(z) >> 4) == (location.getBlockZ() >> 4);
    }

    boolean isWithinRadius(World world, Integer[] radius) {
        if (!worldId.equals(world.getUID())) {
            return false;
        }

        int blockX = Location.locToBlock(x);
        int blockY = Location.locToBlock(y);
        int blockZ = Location.locToBlock(z);
        if (blockX < radius[1] || blockX > radius[2] || blockZ < radius[5] || blockZ > radius[6]) {
            return false;
        }
        return radius[3] == null || radius[4] == null || (blockY >= radius[3] && blockY <= radius[4]);
    }

    Location getLocation() {
        World world = Bukkit.getWorld(worldId);
        return world == null ? null : new Location(world, x, y, z, yaw, pitch);
    }
}
