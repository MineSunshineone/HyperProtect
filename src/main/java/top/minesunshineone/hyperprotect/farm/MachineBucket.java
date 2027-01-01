package top.minesunshineone.hyperprotect.farm;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.EntityType;

import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer.ItemDelta;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer.ItemKey;
import top.minesunshineone.hyperprotect.farm.MachineDeltas.NetItemEntry;

/** A normal or hot window. Owned by its map lock until removed for emission. */
final class MachineBucket {
    final String actor;
    final Material containerType;
    final UUID entityUuid;
    final EntityType entityType;
    final long createdAtMillis;
    final long sequence;
    final LinkedHashMap<ItemKey, NetItemEntry> netDeltas = new LinkedHashMap<>();
    long lastUpdatedMillis;
    long totalAbsDelta;
    UUID worldUid;
    String worldName;
    private WeakReference<World> worldRef;
    private double x, y, z;
    private float yaw, pitch;

    private MachineBucket(String actor, Material containerType, UUID entityUuid, EntityType entityType, long now, long sequence) {
        this.actor = actor;
        this.containerType = containerType;
        this.entityUuid = entityUuid;
        this.entityType = entityType;
        this.createdAtMillis = now;
        this.lastUpdatedMillis = now;
        this.sequence = sequence;
    }

    static MachineBucket block(String actor, Material type, World world, int x, int y, int z, long now, long sequence) {
        MachineBucket bucket = new MachineBucket(actor, type == null ? Material.CHEST : type, null, null, now, sequence);
        bucket.setWorld(world);
        bucket.x = x;
        bucket.y = y;
        bucket.z = z;
        return bucket;
    }

    static MachineBucket entity(String actor, UUID id, EntityType type, World world, Location location, long now, long sequence) {
        MachineBucket bucket = new MachineBucket(actor, null, id, type, now, sequence);
        bucket.move(world, location);
        return bucket;
    }

    MachineBucket nextWindow(long now, long sequence) {
        MachineBucket next = new MachineBucket(actor, containerType, entityUuid, entityType, now, sequence);
        next.copyPosition(this);
        return next;
    }

    private void setWorld(World world) {
        worldUid = world.getUID();
        worldName = world.getName();
        worldRef = new WeakReference<>(world);
    }

    void move(World world, Location location) {
        if (worldRef == null || worldRef.get() != world) setWorld(world);
        x = location.getX();
        y = location.getY();
        z = location.getZ();
        yaw = location.getYaw();
        pitch = location.getPitch();
    }

    void copyPosition(MachineBucket source) {
        worldUid = source.worldUid;
        worldName = source.worldName;
        worldRef = source.worldRef;
        x = source.x;
        y = source.y;
        z = source.z;
        yaw = source.yaw;
        pitch = source.pitch;
    }

    int blockX() { return Location.locToBlock(x); }
    int blockY() { return Location.locToBlock(y); }
    int blockZ() { return Location.locToBlock(z); }

    Location resolveLocation() {
        World world = worldRef.get();
        if (world == null && worldUid != null && Bukkit.getServer() != null) world = Bukkit.getWorld(worldUid);
        return world == null ? null : new Location(world, x, y, z, yaw, pitch);
    }

    void merge(List<ItemDelta> deltas, long now) {
        lastUpdatedMillis = now;
        for (ItemDelta delta : deltas) {
            NetItemEntry entry = netDeltas.get(delta.key());
            if (entry == null) {
                netDeltas.put(delta.key(), new NetItemEntry(delta.prototype(), delta.delta()));
            }
            else {
                entry.netAmount += delta.delta();
                if (entry.netAmount == 0L) netDeltas.remove(delta.key());
            }
            totalAbsDelta += Math.abs(delta.delta());
        }
    }

    boolean reachedSummaryLimit(int threshold) {
        for (NetItemEntry entry : netDeltas.values()) {
            if (Math.abs(entry.netAmount) >= threshold) return true;
        }
        return false;
    }
}
