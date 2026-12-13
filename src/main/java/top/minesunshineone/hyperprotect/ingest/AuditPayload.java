package top.minesunshineone.hyperprotect.ingest;

import org.bukkit.Location;
import org.bukkit.block.BlockState;
import org.bukkit.entity.EntityType;

/** Immutable payload shapes at the producer/consumer boundary. Locations are captured by the producer. */
public sealed interface AuditPayload {
    record Message(long timestamp, Location location) implements AuditPayload {}
    record PlayerKill(Location location, String victim) implements AuditPayload {}
    record EntityKill(Location location, EntityType type) implements AuditPayload {}
    record Spawn(BlockState block, EntityType type, int storedType) implements AuditPayload {}
    record Sign(int secondaryColor, int flags, boolean waxed, boolean front, String[] lines) implements AuditPayload {
        public Sign {
            if (lines.length != 8) throw new IllegalArgumentException("Expected both sign faces");
            lines = lines.clone();
        }
        @Override public String[] lines() { return lines.clone(); }
    }
}
