package top.minesunshineone.hyperprotect.rollback;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RollbackWorkspaceTest {
    private static Object[] row(int i) {
        return new Object[]{10_000_000_000L + i, i % 11, i, -i, 64, i + 5, 2, i + 7, i % 14,
                i % 3, i % 2, 1, null, null, i % 4, 99};
    }

    @Test void cursorReadsSortedReversedAndOrdinaryRowsWithoutChangingThem() {
        var rows = new RollbackRows();
        for (int i = 0; i < 2051; i++) rows.add(row(i));
        rows.sortSnapshot(true);
        rows.reverse();
        for (List<Object[]> data : List.of(rows, new ArrayList<>(rows))) {
            var cursor = new RollbackRows.Cursor(data);
            int count = 0;
            while (cursor.next()) {
                Object[] expected = data.get(count);
                assertEquals(count++, cursor.index());
                assertEquals(expected[2], cursor.userId());
                assertEquals(expected[3], cursor.x());
                assertEquals(expected[5], cursor.z());
                assertEquals(expected[7], cursor.data());
                assertEquals(expected[8], cursor.action());
                assertEquals(expected[9], cursor.rolledBack());
                assertEquals(expected[10], cursor.worldId());
                assertEquals(expected[14].equals(3), cursor.entityContainer());
                assertArrayEquals(expected, cursor.materialize());
            }
            assertEquals(2051, count);
        }
    }

    @Test void lowHeadroomRejectsSortAndUndoBeforeDispatchWithoutTruncation() {
        var free = new AtomicLong(1L << 20);
        try (var budget = RollbackReadBudget.open(1L << 20, free::get)) {
            var rows = new RollbackRows();
            for (int i = 0; i < 1000; i++) rows.add(row(i));
            free.set(7000);
            assertThrows(RollbackReadBudget.Exceeded.class, () -> rows.sortSnapshot(true));
            assertEquals(1000, rows.size());
            assertArrayEquals(row(0), rows.getFirst());
            free.set(10_000);
            budget.verifyHeadroom(false);
            assertTrue(assertThrows(RollbackReadBudget.Exceeded.class, () -> budget.verifyHeadroom(true)).heapLimited());
            free.set(100_000);
            budget.verifyHeadroom(true);
            rows.sortSnapshot(true);
            assertEquals(1000, rows.size());
        }
    }
}
