package net.coreprotect.config;

import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

import net.coreprotect.config.ConfigHandler.ActiveMappingTransaction;

/** ConfigHandler.class guards the registry. A foreign close can unlink the creator's stack. */
public final class MappingTransactions {
    private final ThreadLocal<Deque<ActiveMappingTransaction>> stack = new ThreadLocal<>();
    private final Map<ActiveMappingTransaction, Deque<ActiveMappingTransaction>> open = new IdentityHashMap<>();

    ActiveMappingTransaction current() {
        var local = stack.get();
        return local == null ? null : local.peek();
    }

    Iterable<ActiveMappingTransaction> open() { return open.keySet(); }

    void push(ActiveMappingTransaction tx) {
        var local = stack.get();
        if (local == null) {
            local = new ConcurrentLinkedDeque<>();
            stack.set(local);
        }
        local.push(tx);
        open.put(tx, local);
    }

    ActiveMappingTransaction pop(ActiveMappingTransaction expected) {
        var tx = expected != null ? expected : current();
        var owner = open.remove(tx);
        if (owner == null) return null;
        owner.remove(tx);
        if (owner == stack.get() && owner.isEmpty()) stack.remove();
        return tx;
    }
}
