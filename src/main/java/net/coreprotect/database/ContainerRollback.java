package net.coreprotect.database;

import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;

import net.coreprotect.CoreProtect;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.rollback.Rollback;
import net.coreprotect.database.rollback.RollbackComplete;
import net.coreprotect.database.rollback.RollbackDiagnostics;
import net.coreprotect.database.rollback.RollbackProcessor;
import net.coreprotect.database.rollback.RollbackSectionLoader;
import net.coreprotect.database.rollback.WorldBatch;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.rollback.RollbackRowSnapshot;
import net.coreprotect.thread.Scheduler;

import top.minesunshineone.hyperprotect.rollback.RollbackReadBudget;
import top.minesunshineone.hyperprotect.rollback.RollbackRows;

public class ContainerRollback extends Rollback {

    public static boolean performContainerRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, final Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType) {
        return performContainerRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, null);
    }

    public static boolean performContainerRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, final Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, BooleanSupplier admission) {
        return performContainerRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, admission, null, null);
    }

    public static boolean performContainerRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, final Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, BooleanSupplier admission, RollbackRowSnapshot replaySnapshot, RollbackRowSnapshot.Builder captureBuilder) {
        return performContainerRollbackRestore(statement, user, checkUuids, checkUsers, timeString, restrictList, excludeList, excludeUserList, actionList, location, radius, startTime, endTime, restrictWorld, lookup, verbose, rollbackType, admission, replaySnapshot, captureBuilder, null);
    }

    private record ContainerRollbackRequest(
            Statement statement,
            CommandSender user,
            String userString,
            List<String> checkUuids,
            List<String> checkUsers,
            String timeString,
            List<Object> restrictList,
            Map<Object, Boolean> excludeList,
            List<String> excludeUserList,
            List<Integer> actionList,
            Location location,
            Integer[] radius,
            long startTime,
            long endTime,
            boolean restrictWorld,
            boolean lookup,
            boolean verbose,
            int rollbackType,
            BooleanSupplier admission,
            RollbackRowSnapshot replaySnapshot,
            RollbackRowSnapshot.Builder captureBuilder,
            Runnable beforeCompletionOutput) {}

    public static boolean performContainerRollbackRestore(Statement statement, CommandSender user, List<String> checkUuids, List<String> checkUsers, String timeString, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, final Location location, Integer[] radius, long startTime, long endTime, boolean restrictWorld, boolean lookup, boolean verbose, final int rollbackType, BooleanSupplier admission, RollbackRowSnapshot replaySnapshot, RollbackRowSnapshot.Builder captureBuilder, Runnable beforeCompletionOutput) {
        String userString = user == null ? "#server" : user.getName();
        RollbackDiagnostics diagnostics = new RollbackDiagnostics(userString, rollbackType, 0);
        ContainerRollbackRequest req = new ContainerRollbackRequest(
                statement, user, userString, checkUuids, checkUsers, timeString,
                restrictList, excludeList, excludeUserList, actionList, location, radius,
                startTime, endTime, restrictWorld, lookup, verbose, rollbackType,
                admission, replaySnapshot, captureBuilder, beforeCompletionOutput);
        try (RollbackReadBudget budget = RollbackReadBudget.open()) {
            return executeWithBudget(req, budget, diagnostics);
        }
        catch (RollbackReadBudget.Exceeded exceeded) {
            reportBudgetExceeded(user, exceeded);
            return false;
        }
        catch (Exception e) {
            diagnostics.report("Container rollback task failed", location, e);
            sendAborted(user);
            return false;
        }
    }

    private static boolean executeWithBudget(
            ContainerRollbackRequest req, RollbackReadBudget budget, RollbackDiagnostics diagnostics)
            throws Exception {
        long timeStart = System.currentTimeMillis();
        if (req.replaySnapshot() != null && req.replaySnapshot().isEmpty()) {
            return finishEmptyReplaySnapshot(req, timeStart);
        }
        List<Object[]> lookupList = loadContainerLookupRows(req);
        if (lookupList == null) {
            sendAborted(req.user(), "Unable to load container rollback records from the database.");
            return false;
        }
        orientRowsForRollbackType(lookupList, req.rollbackType());
        if (Consumer.isPersistenceHalted()) {
            sendAborted(req.user(), "Database persistence halted before container rollback updates could be queued.");
            return false;
        }
        budget.verifyHeadroom(req.captureBuilder() != null);
        if (!isLocationAndAdmissionValid(req.location(), req.admission())) {
            return false;
        }
        Integer itemCount = executeContainerReplayBatch(req, lookupList, diagnostics);
        if (itemCount == null) {
            return false;
        }
        emitCompletionOutput(req, timeStart, itemCount, -1);
        return true;
    }

    private static boolean finishEmptyReplaySnapshot(ContainerRollbackRequest req, long timeStart) {
        if (Consumer.isPersistenceHalted()) {
            sendAborted(req.user(), "Database persistence halted before container rollback updates could be queued.");
            return false;
        }
        if (!isLocationAndAdmissionValid(req.location(), req.admission())) {
            return false;
        }
        emitCompletionOutput(req, timeStart, 0, -1);
        return true;
    }

    private static boolean isLocationAndAdmissionValid(Location location, BooleanSupplier admission) {
        if (location == null || location.getWorld() == null) {
            return false;
        }
        return admission == null || admission.getAsBoolean();
    }

    private static List<Object[]> loadContainerLookupRows(ContainerRollbackRequest req) throws Exception {
        EntityLookupContext emptyEntityContext = EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet());
        LookupRollbackState rollbackState = resolveRestoreLookupState(
                req.rollbackType(), req.lookup(), req.actionList(), null, true);
        if (req.replaySnapshot() != null) {
            return Lookup.performLookupRaw(
                    req.statement(), req.user(), req.checkUuids(), req.checkUsers(),
                    req.restrictList(), req.excludeList(), req.excludeUserList(), req.actionList(),
                    EntityActionFilter.DEFAULT, emptyEntityContext, req.location(), req.radius(),
                    null, req.startTime(), req.endTime(), -1, -1, req.restrictWorld(),
                    req.lookup(), null, req.replaySnapshot());
        }
        if (rollbackState == LookupRollbackState.ANY) {
            return Lookup.performLookupRaw(
                    req.statement(), req.user(), req.checkUuids(), req.checkUsers(),
                    req.restrictList(), req.excludeList(), req.excludeUserList(), req.actionList(),
                    req.location(), req.radius(), null, req.startTime(), req.endTime(),
                    -1, -1, req.restrictWorld(), req.lookup());
        }
        return BlockLookup.performRollbackLookupRaw(
                req.statement(), req.user(), req.checkUuids(), req.checkUsers(),
                req.restrictList(), req.excludeList(), req.excludeUserList(), req.actionList(),
                EntityActionFilter.DEFAULT, emptyEntityContext, req.location(), req.radius(),
                null, req.startTime(), req.endTime(), -1, -1, req.restrictWorld(),
                req.lookup(), null, rollbackState);
    }

    private static void orientRowsForRollbackType(List<Object[]> lookupList, int rollbackType) {
        if (rollbackType != 1) {
            return;
        }
        if (lookupList instanceof RollbackRows paged) {
            paged.reverse();
        }
        else {
            Collections.reverse(lookupList);
        }
    }

    private static Integer executeContainerReplayBatch(
            ContainerRollbackRequest req, List<Object[]> lookupList, RollbackDiagnostics diagnostics)
            throws Exception {
        CompletableFuture<Integer> completion = new CompletableFuture<>();
        AtomicBoolean started = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        Location location = req.location();
        try (RollbackSectionLoader sectionLoader = new RollbackSectionLoader(CoreProtect.getInstance())) {
            WorldBatch<Integer> worldBatch = new WorldBatch<>(
                    completion, Collections.singletonList(location.getWorld()), diagnostics, cancelled::get);
            Scheduler.scheduleSyncDelayedTask(
                    CoreProtect.getInstance(),
                    () -> runSyncContainerReplay(req, lookupList, sectionLoader, worldBatch, completion, started, cancelled),
                    location, 0);
            return awaitContainerReplay(req.user(), worldBatch, completion, started, cancelled);
        }
    }

    private static void runSyncContainerReplay(
            ContainerRollbackRequest req, List<Object[]> lookupList,
            RollbackSectionLoader sectionLoader, WorldBatch<Integer> worldBatch,
            CompletableFuture<Integer> completion, AtomicBoolean started, AtomicBoolean cancelled) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (!worldBatch.canRun()) {
            completion.completeExceptionally(new CancellationException("Container rollback cancelled before execution"));
            return;
        }
        try {
            if (Consumer.isPersistenceHalted()) {
                throw new IllegalStateException("Database persistence halted before the container could be modified");
            }
            Location location = req.location();
            World world = location.getWorld();
            int chunkX = location.getBlockX() >> 4;
            int chunkZ = location.getBlockZ() >> 4;
            try (RollbackSectionLoader.Pin ignored = sectionLoader.pin(world, chunkX, chunkZ)) {
                if (!world.isChunkLoaded(chunkX, chunkZ)) {
                    world.getChunkAt(chunkX, chunkZ);
                }
                int count = RollbackProcessor.replayContainerRows(
                        world, location.getBlock(), lookupList, req.rollbackType(),
                        req.userString(), () -> cancelled.get() || !worldBatch.canRun(), req.captureBuilder());
                completion.complete(count);
            }
        }
        catch (Exception e) {
            completion.completeExceptionally(e);
        }
        catch (Error e) {
            completion.completeExceptionally(e);
            throw e;
        }
    }

    private static Integer awaitContainerReplay(
            CommandSender user, WorldBatch<Integer> worldBatch,
            CompletableFuture<Integer> completion, AtomicBoolean started, AtomicBoolean cancelled)
            throws Exception {
        try {
            return worldBatch.await(300_000L, null);
        }
        catch (TimeoutException | InterruptedException | CancellationException e) {
            cancelled.set(true);
            if (!started.compareAndSet(false, true)) {
                completion.handle((count, error) -> null).join();
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String reason = e instanceof TimeoutException
                    ? "Timed out waiting for the container task."
                    : "Interrupted while waiting for the container task.";
            sendAborted(user, reason);
            return null;
        }
    }

    private static void emitCompletionOutput(
            ContainerRollbackRequest req, long timeStart, int itemCount, int defaultFile) {
        long timeFinish = System.currentTimeMillis();
        double totalSeconds = (timeFinish - timeStart) / 1000.0;
        if (req.beforeCompletionOutput() != null) {
            req.beforeCompletionOutput.run();
        }
        if (req.user() != null) {
            int file = itemCount > 0 ? 1 : defaultFile;
            RollbackComplete.output(
                    req.user(), req.location(), req.checkUsers(), req.restrictList(),
                    req.excludeList(), req.excludeUserList(), req.actionList(), req.timeString(),
                    file, totalSeconds, itemCount, 0, 0, req.rollbackType(),
                    req.radius(), req.verbose(), req.restrictWorld(), 0);
        }
    }

}
