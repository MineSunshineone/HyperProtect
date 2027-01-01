package top.minesunshineone.hyperprotect.farm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.inventory.ItemStack;

import net.coreprotect.utility.BlockUtils;

import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer.ItemDelta;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer.ItemKey;

/** Converts inventory snapshots to net changes and splits a completed window for publication. */
final class MachineDeltas {
    static final class NetItemEntry {
        final ItemStack prototype;
        long netAmount;

        NetItemEntry(ItemStack prototype, long netAmount) {
            this.prototype = prototype;
            this.netAmount = netAmount;
        }
    }

    private final List<ItemStack> removed = new ArrayList<>();
    private final List<ItemStack> added = new ArrayList<>();
    private List<ItemDelta> bulk;
    private long bulkCount;
    private long suppressed;

    static MachineDeltas partition(MachineBucket bucket, Decision decision, FarmControlConfig config) {
        MachineDeltas result = new MachineDeltas();
        boolean suppress = decision == Decision.SUPPRESS_VALUABLE_ONLY;
        boolean coalesce = decision == Decision.COALESCE_BULK;
        for (var change : bucket.netDeltas.entrySet()) {
            NetItemEntry entry = change.getValue();
            if ((suppress || coalesce) && !config.isValuableItem(entry.prototype)) {
                if (suppress) {
                    result.suppressed += Math.abs(entry.netAmount);
                }
                else {
                    if (result.bulk == null) result.bulk = new ArrayList<>(4);
                    result.bulk.add(new ItemDelta(change.getKey(), entry.prototype, entry.netAmount));
                    result.bulkCount += Math.abs(entry.netAmount);
                }
            }
            else {
                result.append(entry, Math.max(1, entry.prototype.getMaxStackSize()));
            }
        }
        return result;
    }

    static MachineDeltas summary(MachineBucket bucket, int maxSummary) {
        MachineDeltas result = new MachineDeltas();
        for (NetItemEntry entry : bucket.netDeltas.values()) result.append(entry, Math.max(64, maxSummary));
        return result;
    }

    private void append(NetItemEntry entry, int limit) {
        List<ItemStack> target = entry.netAmount > 0 ? added : removed;
        long remaining = Math.abs(entry.netAmount);
        while (remaining > 0) {
            int chunk = (int) Math.min(remaining, limit);
            ItemStack stack = entry.prototype.clone();
            stack.setAmount(chunk);
            target.add(stack);
            remaining -= chunk;
        }
    }

    List<ItemDelta> bulk() { return bulk; }
    long bulkCount() { return bulkCount; }
    long suppressed() { return suppressed; }
    boolean isEmpty() { return removed.isEmpty() && added.isEmpty(); }

    ItemStack[] before() {
        return removed.toArray(new ItemStack[Math.max(removed.size(), added.size())]);
    }

    ItemStack[] after() {
        return added.toArray(new ItemStack[Math.max(removed.size(), added.size())]);
    }

    static List<ItemDelta> compute(ItemStack[] before, ItemStack[] after) {
        LinkedHashMap<ItemKey, NetItemEntry> map = new LinkedHashMap<>();
        accumulate(map, before, -1L);
        accumulate(map, after, 1L);
        List<ItemDelta> deltas = new ArrayList<>(map.size());
        for (Map.Entry<ItemKey, NetItemEntry> e : map.entrySet()) {
            if (e.getValue().netAmount != 0L) {
                deltas.add(new ItemDelta(e.getKey(), unitCopy(e.getValue().prototype), e.getValue().netAmount));
            }
        }
        return deltas;
    }

    private static ItemStack unitCopy(ItemStack item) {
        ItemStack copy = item.clone();
        copy.setAmount(1);
        return copy;
    }

    private static void accumulate(Map<ItemKey, NetItemEntry> map, ItemStack[] contents, long sign) {
        if (contents == null) {
            return;
        }
        for (ItemStack item : contents) {
            if (item == null || item.getType() == null || BlockUtils.isAir(item.getType()) || item.getAmount() <= 0) {
                continue;
            }
            ItemKey key = ItemKey.of(item);
            NetItemEntry entry = map.get(key);
            if (entry == null) {
                entry = new NetItemEntry(item, 0L);
                map.put(key, entry);
            }
            entry.netAmount += sign * item.getAmount();
        }
    }
}
