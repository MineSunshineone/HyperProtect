package net.coreprotect.command;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseMaintenance;
import net.coreprotect.database.DatabaseResources;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import top.minesunshineone.hyperprotect.database.DatabasePlan;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Kind;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Mode;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Options;
import top.minesunshineone.hyperprotect.database.DatabasePlan.Step;

/** Only a preview from this sender, pool and target may be confirmed. No SQL on the server thread. */
public final class DatabaseCommand {
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile String progress;
    private volatile Preview pending;

    private static DatabaseCommand active() {
        return CoreProtectRuntime.active().commandState().databaseCommand();
    }

    static void reset() {
        DatabaseCommand command = active();
        command.pending = null;
        command.progress = null;
    }

    private record Preview(Object owner, Object pool, Options options, DatabasePlan plan, String code, long created) {
        boolean valid(Object identity, String supplied) {
            return owner.equals(identity) && code.equalsIgnoreCase(supplied) && current(pool, options)
                    && System.nanoTime() - created < TimeUnit.MINUTES.toNanos(2);
        }
    }

    private record ParsedCommand(boolean check, boolean confirm, Mode mode, String confirmCode) {}

    private static Options options(Mode mode) {
        var config = Config.getGlobal();
        return new Options(ConfigHandler.databaseType, ConfigHandler.prefix, mode,
                config.TIMESCALE_INDEX_MAINTENANCE, config.POSTGRES_REPACK_MAX_MIB);
    }

    private static boolean current(Object pool, Options snapshot) {
        return pool == ConfigHandler.databaseSnapshot().write() && Database.isActiveDatabaseOpen() && snapshot.equals(options(snapshot.mode()));
    }

    static void run(CommandSender sender, String label, String[] args) {
        active().execute(sender, label, args);
    }

    private void execute(CommandSender sender, String label, String[] args) {
        String root = "/" + label + " database";
        if (args.length == 2 && args[1].equalsIgnoreCase("progress")) {
            say(sender, progress == null ? Phrase.build(Phrase.DB_IDLE) : progress);
            return;
        }
        ParsedCommand parsed = parseCommand(args);
        if (parsed == null) {
            say(sender, Phrase.build(Phrase.DB_USAGE, root));
            return;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(sender, false)) {
            return;
        }
        Object owner = ownerIdentity(sender);
        Preview preview = null;
        if (parsed.confirm()) {
            preview = pending;
            if (preview == null || !preview.valid(owner, parsed.confirmCode())) {
                say(sender, Phrase.build(Phrase.DB_EXPIRED));
                return;
            }
        }
        if (!isEnvironmentReady(sender, parsed.check())) {
            return;
        }
        Object pool = ConfigHandler.databaseSnapshot().write();
        Options request = preview != null ? preview.options : options(parsed.mode());
        submitMaintenanceTask(sender, root, owner, pool, request, parsed.check(), preview);
    }

    private static ParsedCommand parseCommand(String[] args) {
        if (args.length == 2 && args[1].equalsIgnoreCase("check")) {
            return new ParsedCommand(true, false, Mode.REPAIR, null);
        }
        if (args.length < 2 || !args[1].equalsIgnoreCase("optimize")) {
            return null;
        }
        if (args.length == 2) {
            return new ParsedCommand(false, false, Mode.REPAIR, null);
        }
        if (args.length == 3) {
            return parseOptimizeMode(args[2]);
        }
        if (args.length == 4 && args[2].equalsIgnoreCase("confirm")) {
            return new ParsedCommand(false, true, Mode.REPAIR, args[3]);
        }
        return null;
    }

    private static ParsedCommand parseOptimizeMode(String rawMode) {
        if (rawMode.equalsIgnoreCase("trim")) {
            return new ParsedCommand(false, false, Mode.TRIM, null);
        }
        if (rawMode.equalsIgnoreCase("repack")) {
            return new ParsedCommand(false, false, Mode.REPACK, null);
        }
        return null;
    }

    private static Object ownerIdentity(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : CommandThrottle.key(sender);
    }

    private static boolean isEnvironmentReady(CommandSender sender, boolean check) {
        if (!Database.isActiveDatabaseOpen()) {
            say(sender, Phrase.build(Phrase.DATABASE_BUSY));
            return false;
        }
        if (!check && Database.isIndexMaintenanceRunning()) {
            say(sender, Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        return true;
    }

    private void submitMaintenanceTask(CommandSender sender, String root, Object owner, Object pool,
            Options request, boolean check, Preview preview) {
        if (!running.compareAndSet(false, true)) {
            say(sender, Phrase.build(Phrase.DATABASE_BUSY));
            return;
        }
        progress = Phrase.build(Phrase.DB_SCANNING);
        if (!CommandExecutorPool.submitStatus(sender, () -> executeMaintenance(sender, root, owner, pool, request, check, preview))) {
            progress = Phrase.build(Phrase.POOL_BUSY);
            running.set(false);
        }
    }

    private void executeMaintenance(CommandSender sender, String root, Object owner, Object pool,
            Options request, boolean check, Preview preview) {
        try {
            if (this != active()) return;
            perform(sender, root, owner, pool, request, check, preview);
        }
        catch (Exception e) {
            Logger.getLogger("HyperProtect").warning("Database maintenance: " + e.getMessage());
            finish(sender, Phrase.build(Phrase.DB_FAILED, progress));
        }
        finally {
            running.set(false);
        }
    }

    private void perform(CommandSender sender, String root, Object owner, Object pool, Options o,
            boolean check, Preview preview) throws SQLException, InterruptedException {
        boolean write = preview != null;
        DatabaseMaintenance maintenance = DatabaseResources.active().maintenance();
        if (write && !beginWriteSession(sender, owner, preview, maintenance)) {
            return;
        }
        try (Connection c = Database.openInspectionConnection()) {
            if (this != active() || c == null || !current(pool, o)) {
                finish(sender, Phrase.build(Phrase.DATABASE_BUSY));
                return;
            }
            configureInspectionTimeouts(c, o);
            c.setReadOnly(true);
            DatabasePlan plan = DatabasePlan.inspect(c, o);
            if (!write) {
                if (!check && Database.isIndexMaintenanceRunning()) {
                    finish(sender, Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
                    return;
                }
                showPlan(sender, root, owner, pool, o, check, plan);
                return;
            }
            applyPlan(sender, c, owner, pool, o, preview, plan);
        }
        finally {
            if (write) {
                maintenance.endManualMaintenance();
            }
        }
    }

    private boolean beginWriteSession(CommandSender sender, Object owner, Preview preview, DatabaseMaintenance maintenance) {
        if (preview != pending || !preview.valid(owner, preview.code)) {
            finish(sender, Phrase.build(Phrase.DB_EXPIRED));
            return false;
        }
        if (!maintenance.beginManualMaintenance()) {
            finish(sender, Phrase.build(Database.isIndexMaintenanceRunning() ? Phrase.UPGRADE_IN_PROGRESS : Phrase.DATABASE_BUSY));
            return false;
        }
        return true;
    }

    private static void configureInspectionTimeouts(Connection c, Options o) throws SQLException {
        if (o.type().isPostgreSQL()) {
            try (var s = c.createStatement()) {
                s.execute("SET lock_timeout='1s'");
                s.execute("SET statement_timeout='8s'");
            }
        }
    }

    private void applyPlan(CommandSender sender, Connection c, Object owner, Object pool,
            Options o, Preview preview, DatabasePlan plan) throws SQLException, InterruptedException {
        pending = null;
        if (!preview.plan.sameWork(plan) || !preview.valid(owner, preview.code)) {
            finish(sender, Phrase.build(Phrase.DB_EXPIRED));
            return;
        }
        c.setReadOnly(false);
        if (o.mode() == Mode.REPACK && o.type().isPostgreSQL()) {
            try (var s = c.createStatement()) {
                s.execute("SET statement_timeout=0");
            }
        }
        executePlanSteps(sender, c, pool, o, plan);
    }

    private void executePlanSteps(CommandSender sender, Connection c, Object pool,
            Options o, DatabasePlan plan) throws SQLException, InterruptedException {
        int done = 0;
        int total = plan.steps().size();
        for (Step step : plan.steps()) {
            progress = Phrase.build(Phrase.DB_PROGRESS, done + "/" + total, step.name());
            if (this != active() || !current(pool, o) || !Database.maintenanceReady() || Thread.currentThread().isInterrupted()) {
                finish(sender, Phrase.build(Phrase.DB_PAUSED, done + "/" + total));
                return;
            }
            if (!applySingleStep(sender, c, o, step, done, total)) {
                return;
            }
            done++;
        }
        finish(sender, Phrase.build(Phrase.DB_DONE, done + "/" + total));
    }

    private boolean applySingleStep(CommandSender sender, Connection c, Options o,
            Step step, int done, int total) throws SQLException, InterruptedException {
        try {
            DatabasePlan.apply(c, o, step);
            return true;
        }
        catch (SQLException e) {
            if (!"55P03".equals(e.getSQLState())) {
                throw e;
            }
            finish(sender, Phrase.build(Phrase.DB_PAUSED, done + "/" + total));
            return false;
        }
    }

    private void showPlan(CommandSender sender, String root, Object owner, Object pool, Options o,
            boolean check, DatabasePlan plan) {
        if (!check) pending = null;
        say(sender, plan.target());
        var init = ConfigHandler.databaseSnapshot().initialization();
        if (o.type().isPostgreSQL() && init != null && init.fellBackFromTimescale()) {
            say(sender, Phrase.build(Phrase.DB_FALLBACK));
        }
        for (String note : plan.observations()) say(sender, note);
        for (Kind kind : Kind.values()) {
            String names = plan.steps().stream().filter(step -> step.kind() == kind).map(Step::name).collect(Collectors.joining(", "));
            if (!names.isEmpty()) say(sender, Phrase.build(Phrase.DB_ACTION, kind.name(), names));
        }
        if (plan.steps().isEmpty()) {
            finish(sender, Phrase.build(Phrase.DB_NO_WORK));
            return;
        }
        if (check) {
            progress = Phrase.build(Phrase.DB_NEXT, root);
            Chat.sendComponent(sender, HelpCommand.suggestLine(root + " optimize", root + " optimize", progress));
            return;
        }
        progress = Phrase.build(Phrase.DB_PLANNED, String.valueOf(plan.steps().size()));
        String code = UUID.randomUUID().toString().substring(0, 8);
        pending = new Preview(owner, pool, o, plan, code, System.nanoTime());
        if (o.mode() == Mode.TRIM) say(sender, Phrase.build(Phrase.DB_TRIM_WARNING));
        if (o.mode() == Mode.REPACK) say(sender, Phrase.build(Phrase.DB_REPACK_WARNING));
        String confirm = root + " optimize confirm " + code;
        Chat.sendComponent(sender, HelpCommand.suggestLine(confirm, confirm, Phrase.build(Phrase.DB_CONFIRM)));
    }

    private void finish(CommandSender sender, String message) {
        progress = message;
        say(sender, message);
    }

    private static void say(CommandSender sender, String text) {
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + text);
    }
}
