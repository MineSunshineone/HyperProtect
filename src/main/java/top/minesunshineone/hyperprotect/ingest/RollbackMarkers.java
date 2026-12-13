package top.minesunshineone.hyperprotect.ingest;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/** A publication must not pin decoded NBT, sign text or the source rollback pages in the writer queue. */
public final class RollbackMarkers extends AbstractList<Object[]> implements RandomAccess {
    private final long[] ids;
    private final long[] times;
    private final int[] states;

    public RollbackMarkers(List<Object[]> rows, int from, int to) {
        Objects.checkFromToIndex(from, to, rows.size());
        ids = new long[to - from];
        times = new long[ids.length];
        states = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            Object[] row = rows.get(from + i);
            ids[i] = ((Number) row[0]).longValue();
            times[i] = row[1] instanceof Number n ? n.longValue() : Long.MIN_VALUE;
            states[i] = (int) row[9];
        }
    }

    @Override public int size() { return ids.length; }

    @Override public Object[] get(int index) {
        Objects.checkIndex(index, ids.length);
        Object[] row = new Object[10];
        row[0] = ids[index];
        if (times[index] != Long.MIN_VALUE) row[1] = times[index];
        row[9] = states[index];
        return row;
    }
}
