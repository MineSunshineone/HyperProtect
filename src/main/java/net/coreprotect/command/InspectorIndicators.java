package net.coreprotect.command;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.bukkit.entity.Player;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.services.CoreProtectRuntime;

/** Owns the per-connection action-bar tasks. Retired callbacks can only remove their own slot. */
public final class InspectorIndicators {
    private static final class Slot {
        final Player player;
        volatile Object task;

        Slot(Player player) { this.player = player; }

        void cancel() {
            Object scheduled = task;
            if (scheduled != null) PaperAdapter.ADAPTER.cancelScheduledTask(scheduled);
        }
    }

    private final ConcurrentMap<UUID, Slot> indicators = new ConcurrentHashMap<>();

    public void update(Player player, boolean enabled) {
        var id = player.getUniqueId();
        if (id == null) {
            return;
        }
        if (!enabled) {
            Slot current = indicators.get(id);
            if (current != null && current.player == player && indicators.remove(id, current)) current.cancel();
            return;
        }
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }
        Slot slot = new Slot(player);
        Slot previous;
        synchronized (indicators) {
            previous = indicators.get(id);
            if (previous != null && previous.player == player) return;
            indicators.put(id, slot);
        }
        if (previous != null) previous.cancel();
        try {
            Object scheduled = PaperAdapter.ADAPTER.scheduleSyncRepeatingTask(
                    plugin,
                    () -> tickIndicator(player, id, slot),
                    () -> indicators.remove(id, slot),
                    player,
                    1L,
                    40L);
            slot.task = scheduled;
            // A concurrent toggle or entity retirement can win before the scheduler returns.
            if (scheduled != null && indicators.get(id) != slot) {
                PaperAdapter.ADAPTER.cancelScheduledTask(scheduled);
            }
        }
        finally {
            if (slot.task == null) {
                indicators.remove(id, slot);
            }
        }
    }

    private void tickIndicator(Player player, UUID id, Slot slot) {
        if (this != CoreProtectRuntime.active().commandState().indicators()
                || indicators.get(id) != slot
                || !player.isOnline()
                || !Boolean.TRUE.equals(ConfigHandler.inspecting.get(player.getName()))
                || !player.hasPermission("coreprotect.inspect")) {
            if (indicators.remove(id, slot)) slot.cancel();
        }
        else if (Config.getGlobal().INSPECTOR_ACTION_BAR) {
            PaperAdapter.ADAPTER.sendInspectorActionBar(
                    player,
                    "HyperProtect",
                    " - " + Phrase.build(Phrase.INSPECTOR_TOGGLED, Selector.FIRST));
        }
    }
}
