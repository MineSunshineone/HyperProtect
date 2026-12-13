package top.minesunshineone.hyperprotect.ingest;

import org.bukkit.Material;

/** Typed header used by producers and the dispatcher. The legacy array is only the
 * compatibility representation shared with queue inspection and retry bookkeeping. */
public record AuditEvent(int action, Material type, int data, Material replacedType, int replacedData,
        int value, String blockData, String extra) {
    public AuditEvent(int action, Material type, int data, Material replacedType, int replacedData, int value, String blockData) {
        this(action, type, data, replacedType, replacedData, value, blockData, null);
    }

    public static AuditEvent simple(int action, int value) {
        return new AuditEvent(action, null, 0, null, 0, value, null);
    }

    public static AuditEvent fromRow(Object[] row) {
        return new AuditEvent((int) row[1], (Material) row[2], (int) row[3], (Material) row[4],
                (int) row[5], (int) row[6], (String) row[7], row.length > 8 ? (String) row[8] : null);
    }

    public Object[] row(int id) {
        if (extra == null) return new Object[] { id, action, type, data, replacedType, replacedData, value, blockData };
        return new Object[] { id, action, type, data, replacedType, replacedData, value, blockData, extra };
    }
}
