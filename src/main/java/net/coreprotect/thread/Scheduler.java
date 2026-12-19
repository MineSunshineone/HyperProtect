package net.coreprotect.thread;

import java.util.concurrent.RejectedExecutionException;

import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.scheduler.BukkitTask;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.paper.PaperAdapter;

public class Scheduler {

    private Scheduler() {
        throw new IllegalStateException("Scheduler class");
    }

    public static boolean executeEntityTask(CoreProtect plugin, Entity entity, Runnable task, Runnable retiredTask) {
        if (plugin == null || !plugin.isEnabled() || entity == null || task == null) {
            if (retiredTask != null) {
                retiredTask.run();
            }
            return false;
        }
        if (ConfigHandler.isFolia) {
            try {
                if (PaperAdapter.ADAPTER != null && PaperAdapter.ADAPTER.executeEntityTask(plugin, entity, task, retiredTask)) {
                    return true;
                }
            }
            catch (RuntimeException | Error failure) {
                if (retiredTask != null) {
                    retiredTask.run();
                }
                return false;
            }
            if (retiredTask != null) {
                retiredTask.run();
            }
            return false;
        }
        if (Bukkit.getServer() == null || Bukkit.isPrimaryThread()) {
            task.run();
            return true;
        }
        try {
            plugin.getServer().getScheduler().runTask(plugin, task);
            return true;
        }
        catch (RuntimeException | Error failure) {
            if (retiredTask != null) {
                retiredTask.run();
            }
            return false;
        }
    }

    private static boolean hasInvalidLocationWorld(Object regionData) {
        if (regionData instanceof org.bukkit.Location location) {
            try {
                return location.getWorld() == null;
            }
            catch (IllegalArgumentException ignored) {
                return true;
            }
        }
        return false;
    }

    public static void scheduleSyncDelayedTask(CoreProtect plugin, Runnable task, Object regionData, int delay) {
        scheduleSyncDelayedTask(plugin, task, null, regionData, delay);
    }

    public static void scheduleSyncDelayedTask(CoreProtect plugin, Runnable task, Runnable retiredTask, Object regionData, int delay) {
        if (plugin == null || task == null || !plugin.isEnabled() || hasInvalidLocationWorld(regionData)
                || (ConfigHandler.isFolia ? PaperAdapter.ADAPTER == null : plugin.getServer() == null)) {
            if (retiredTask == null) throw new RejectedExecutionException("Cannot schedule sync task");
            retiredTask.run();
            return;
        }
        try {
            if (ConfigHandler.isFolia) {
                PaperAdapter.ADAPTER.scheduleSyncDelayedTask(plugin, task, retiredTask, regionData, delay);
            }
            else if (delay <= 0) {
                plugin.getServer().getScheduler().runTask(plugin, task);
            }
            else {
                plugin.getServer().getScheduler().runTaskLater(plugin, task, delay);
            }
        }
        catch (RuntimeException failure) {
            // Callers without a retirement callback use their catch block to finish pending futures.
            if (retiredTask == null) throw failure;
            retiredTask.run();
        }
    }

    public static Object scheduleSyncRepeatingTask(CoreProtect plugin, Runnable task, Object regionData, int delay, int period) {
        if (plugin == null || task == null || hasInvalidLocationWorld(regionData)) {
            return null;
        }
        try {
            if (ConfigHandler.isFolia) {
                return PaperAdapter.ADAPTER != null ? PaperAdapter.ADAPTER.scheduleSyncRepeatingTask(plugin, task, regionData, delay, period) : null;
            }
            else {
                if (plugin.getServer() == null || !plugin.isEnabled()) {
                    return null;
                }
                return plugin.getServer().getScheduler().runTaskTimer(plugin, task, Math.max(0L, delay), Math.max(1L, period));
            }
        }
        catch (RuntimeException failure) {
            return null;
        }
    }

    public static void scheduleAsyncDelayedTask(CoreProtect plugin, Runnable task, int delay) {
        if (plugin == null || task == null || !plugin.isEnabled()
                || (ConfigHandler.isFolia ? PaperAdapter.ADAPTER == null : plugin.getServer() == null)) {
            throw new RejectedExecutionException("Cannot schedule async task");
        }
        if (ConfigHandler.isFolia) {
            PaperAdapter.ADAPTER.scheduleAsyncDelayedTask(plugin, task, delay);
        }
        else if (delay <= 0) {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, task);
        }
        else {
            plugin.getServer().getScheduler().runTaskLaterAsynchronously(plugin, task, delay);
        }
    }

    public static void scheduleSyncDelayedTask(CoreProtect plugin, Runnable task, int delay) {
        scheduleSyncDelayedTask(plugin, task, null, delay);
    }

    public static void runTask(CoreProtect plugin, Runnable task) {
        scheduleSyncDelayedTask(plugin, task, null, 0);
    }

    public static void runTask(CoreProtect plugin, Runnable task, Object regionData) {
        scheduleSyncDelayedTask(plugin, task, regionData, 0);
    }

    public static void runTaskAsynchronously(CoreProtect plugin, Runnable task) {
        scheduleAsyncDelayedTask(plugin, task, 0);
    }

    public static void runTaskLaterAsynchronously(CoreProtect plugin, Runnable task, int delay) {
        scheduleAsyncDelayedTask(plugin, task, delay);
    }

    public static void cancelTask(Object task) {
        if (task == null) {
            return;
        }
        if (ConfigHandler.isFolia && PaperAdapter.ADAPTER != null && PaperAdapter.ADAPTER.cancelScheduledTask(task)) {
            return;
        }
        if (task instanceof BukkitTask) {
            BukkitTask bukkitTask = (BukkitTask) task;
            bukkitTask.cancel();
        }
        else if (task instanceof Integer) {
            Bukkit.getScheduler().cancelTask((Integer) task);
        }
    }
}
