package top.minesunshineone.hyperprotect.rollback;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

import net.coreprotect.model.item.InventorySources;

/** Paged, unboxed replay data. Expand a row only for the current handler; mutable sign
 * changes retain their identity when the sign history pass fills in the before-state. */
public final class RollbackRows extends AbstractList<Object[]> implements RandomAccess {
    private static final int SHIFT = 10;
    private static final int PAGE = 1 << SHIFT;
    private static final int MASK = PAGE - 1;
    private static final int WIDTH = 12;
    private final RollbackReadBudget budget = RollbackReadBudget.current();
    private final List<Page> pages = new ArrayList<>();
    private int size;
    private int[] order;
    private boolean reversed;

    private static final class Page {
        final long[] ids = new long[PAGE];
        final int[] fields = new int[WIDTH * PAGE];
        final Object[] payload = new Object[3 * PAGE];

        void write(int i, Object[] row) {
            ids[i] = (Long) row[0];
            for (int field = 1; field <= 11; field++) fields[i * WIDTH + field - 1] = (Integer) row[field];
            fields[i * WIDTH + 11] = (Integer) row[15];
            System.arraycopy(row, 12, payload, 3 * i, 3);
        }

        Object[] read(int i) {
            Object[] row = new Object[16];
            row[0] = ids[i];
            for (int field = 1; field <= 11; field++) row[field] = fields[i * WIDTH + field - 1];
            row[15] = fields[i * WIDTH + 11];
            System.arraycopy(payload, 3 * i, row, 12, 3);
            return row;
        }
    }

    /** One cursor per planning pass. Only handlers retaining a row need its boxed representation. */
    public static final class Cursor {
        private final List<Object[]> rows;
        private final RollbackRows compact;
        private int index = -1;
        private Page page;
        private int slot;
        private Object[] row;

        public Cursor(List<Object[]> rows) {
            this.rows = rows;
            compact = rows instanceof RollbackRows paged ? paged : null;
        }

        public boolean next() {
            if (++index >= rows.size()) return false;
            if (compact == null) {
                row = rows.get(index);
            }
            else {
                int physical = compact.physical(index);
                page = compact.pages.get(physical >> SHIFT);
                slot = physical & MASK;
            }
            return true;
        }

        private int field(int column) {
            return page == null ? (Integer) row[column] : page.fields[slot * WIDTH + column - 1];
        }

        public int index() { return index; }
        public int userId() { return field(2); }
        public int x() { return field(3); }
        public int z() { return field(5); }
        public int data() { return field(7); }
        public int action() { return field(8); }
        public int rolledBack() { return field(9); }
        public int worldId() { return field(10); }

        public boolean entityContainer() {
            if (page == null && row.length < 16) return false;
            Object source = page == null ? row[14] : page.payload[slot * 3 + 2];
            return source instanceof Integer id && id == InventorySources.ENTITY_CONTAINER;
        }

        public Object[] materialize() { return page == null ? row : page.read(slot); }
    }

    @Override public boolean add(Object[] row) {
        if (reversed) throw new IllegalStateException("Cannot append after reversing a replay");
        budget.charge(row);
        if (order != null) {
            if (size == order.length) order = java.util.Arrays.copyOf(order, size + Math.max(PAGE, size / 2));
            order[size] = size;
        }
        if ((size & MASK) == 0) pages.add(new Page());
        pages.get(size >> SHIFT).write(size & MASK, row);
        size++;
        modCount++;
        return true;
    }

    @Override public int size() { return size; }

    @Override public Object[] get(int index) {
        Objects.checkIndex(index, size);
        int physical = physical(index);
        return pages.get(physical >> SHIFT).read(physical & MASK);
    }

    @Override public Object[] set(int index, Object[] row) {
        Object[] previous = get(index);
        int physical = physical(index);
        pages.get(physical >> SHIFT).write(physical & MASK, row);
        return previous;
    }

    private int physical(int index) {
        int logical = reversed ? size - index - 1 : index;
        return order == null ? logical : order[logical];
    }

    public void reverse() { reversed = !reversed; }

    /** Stable sort of primitive offsets, preserving the legacy (time, table, id) or id-only order. */
    public void sortSnapshot(boolean multiTable) {
        sortSnapshot(multiTable, multiTable);
    }

    public void sortSnapshot(boolean multiTable, boolean orderByTime) {
        if (size < 2) return;
        budget.verifyWorkspace(2L * Integer.BYTES * size);
        int[] sorted = new int[size];
        int[] scratch = new int[size];
        for (int i = 0; i < size; i++) sorted[i] = physical(i);
        for (int width = 1; width < size; width *= 2) {
            for (int start = 0; start < size; start += width * 2) {
                int mid = Math.min(size, start + width), end = Math.min(size, mid + width);
                int left = start, right = mid;
                for (int dest = start; dest < end; dest++) {
                    boolean takeLeft = right == end || (left < mid && ahead(sorted[left], sorted[right], multiTable, orderByTime));
                    scratch[dest] = takeLeft ? sorted[left++] : sorted[right++];
                }
            }
            int[] previous = sorted;
            sorted = scratch;
            scratch = previous;
        }
        order = sorted;
        reversed = false;
        modCount++;
    }

    private boolean ahead(int left, int right, boolean multiTable, boolean orderByTime) {
        Page a = pages.get(left >> SHIFT), b = pages.get(right >> SHIFT);
        int i = left & MASK, j = right & MASK;
        if (multiTable || orderByTime) {
            int timeA = a.fields[i * WIDTH], timeB = b.fields[j * WIDTH];
            if (timeA != timeB) return timeA > timeB;
            if (multiTable) {
                int sourceA = (Integer) a.payload[i * 3 + 2], sourceB = (Integer) b.payload[j * 3 + 2];
                if (sourceA != sourceB) return sourceA > sourceB;
            }
        }
        return a.ids[i] >= b.ids[j];
    }

    @Override public void clear() {
        pages.clear();
        order = null;
        reversed = false;
        size = 0;
        modCount++;
    }
}
