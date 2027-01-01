package top.minesunshineone.hyperprotect.farm;

import java.util.Objects;

import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.services.CoreProtectRuntime;

/** Reload replaces only the rule engine. Pending container deltas stay with this runtime. */
public final class RuntimeFarmControl {
    private volatile FarmControlEngine engine;
    private volatile MachineContainerCoalescer coalescer;

    static RuntimeFarmControl active() {
        return CoreProtectRuntime.active().farmControl();
    }

    FarmControlEngine engine() {
        FarmControlEngine current = engine;
        return current != null ? current : defaultEngine();
    }

    private synchronized FarmControlEngine defaultEngine() {
        if (engine == null) engine = new FarmControlEngine(FarmControlConfig.defaults());
        return engine;
    }

    synchronized void setEngine(FarmControlEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    MachineContainerCoalescer coalescer() {
        MachineContainerCoalescer current = coalescer;
        return current != null ? current : defaultCoalescer();
    }

    private synchronized MachineContainerCoalescer defaultCoalescer() {
        if (coalescer == null) {
            var created = new MachineContainerCoalescer(this::engine, System::currentTimeMillis);
            InventoryChangeListener.wireCoalescerSinks(created);
            coalescer = created;
        }
        return coalescer;
    }

    synchronized void setCoalescer(MachineContainerCoalescer coalescer) {
        this.coalescer = Objects.requireNonNull(coalescer, "coalescer");
    }
}
