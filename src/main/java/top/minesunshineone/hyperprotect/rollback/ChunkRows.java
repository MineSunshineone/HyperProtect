package top.minesunshineone.hyperprotect.rollback;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/** Per-chunk replay window: shared read-only source, primitive row offsets, no array shifts
 * on tick yield. Each window belongs to exactly one world/region chain. */
public final class ChunkRows extends AbstractList<Object[]> implements RandomAccess {
    private final List<Object[]> source;
    private final boolean reverse;
    private int[] indices = new int[4];
    private int from, to;

    public ChunkRows(List<Object[]> source, boolean reverse) {
        this.source = source;
        this.reverse = reverse;
    }

    public void appendIndex(int index) {
        if (to == indices.length) indices = Arrays.copyOf(indices, to * 2);
        indices[to++] = index;
        modCount++;
    }

    @Override public int size() { return to - from; }
    @Override public Object[] get(int index) {
        Objects.checkIndex(index, size());
        return source.get(indices[reverse ? to - index - 1 : from + index]);
    }

    @Override protected void removeRange(int start, int end) {
        Objects.checkFromToIndex(start, end, size());
        if (start != 0) throw new UnsupportedOperationException("Only a consumed prefix can be released");
        if (reverse) to -= end;
        else from += end;
        modCount++;
    }
}
