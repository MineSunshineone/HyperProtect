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
final class DatabaseCommand {
    private static final AtomicBoolean running = new AtomicBoolean();
    private static volatile String progress;
    private static volatile Preview pending;

    static void reset() {
        pending = null;
        progress = null;
    }

    private record Preview(Object owner, Object pool, Options options, DatabasePlan plan, String code, long created) {
        boolean valid(Object identity, String supplied) {
            return owner.equals(identity) && code.equalsIgnoreCase(supplied) && current(pool, options)
                    && System.nanoTime() - created < TimeUnit.MINUTES.toNanos(2);
        }
    }

    private DatabaseCommand() {}

    private static Options options(Mode mode) {
        var config = Config.getGlobal();
        return new Options(ConfigHandler.databaseType, ConfigHandler.prefix, mode,
                config.TIMESCALE_INDEX_MAINTENANCE, config.POSTGRES_REPACK_MAX_MIB);
    }

    private static boolean current(Object pool, Options snapshot) {
        return pool == ConfigHandler.hikariDataSource && Database.isActiveDatabaseOpen() && snapshot.equals(options(snapshot.mode()));
    }

    static void run(CommandSender sender, String label, String[] args) {
        String root = "/" + label + " database";
        if (args.length == 2 && args[1].equalsIgnoreCase("progress")) {
            say(sender, progress == null ? Phrase.build(Phrase.DB_IDLE) : progress);
            return;
        }
        boolean check = args.length == 2 && args[1].equalsIgnoreCase("check");
        boolean optimize = args.length >= 2 && args[1].equalsIgnoreCase("optimize");
        boolean confirm = optimize && args.length == 4 && args[2].equalsIgnoreCase("confirm");
        Mode mode = Mode.REPAIR;
        if (optimize && args.length == 3 && args[2].equalsIgnoreCase("trim")) mode = Mode.TRIM;
        else if (optimize && args.length == 3 && args[2].equalsIgnoreCase("repack")) mode = Mode.REPACK;
        else if (!check && !confirm && !(optimize && args.length == 2)) {
            say(sender, Phrase.build(Phrase.DB_USAGE, root));
            return;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(sender, false)) return;
        Object owner = sender instanceof Player player ? player.getUniqueId() : CommandThrottle.key(sender);
        Preview preview = confirm ? pending : null;
        if (confirm && (preview == null || !preview.valid(owner, args[3]))) {
            say(sender, Phrase.build(Phrase.DB_EXPIRED));
            return;
        }
        if (!Database.isActiveDatabaseOpen()) {
            say(sender, Phrase.build(Phrase.DATABASE_BUSY));
            return;
        }
        if (!check && Database.isIndexMaintenanceRunning()) {
            say(sender, Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return;
        }
        Object pool = ConfigHandler.hikariDataSource;
        Options request = confirm ? preview.options : options(mode);
        if (!running.compareAndSet(false, true)) {
            say(sender, Phrase.build(Phrase.DATABASE_BUSY));
            return;
        }
        progress = Phrase.build(Phrase.DB_SCANNING);
        if (!CommandExecutorPool.submitStatus(sender, () -> {
            try {
                perform(sender, root, owner, pool, request, check, preview);
            }
            catch (Exception e) {
                Logger.getLogger("HyperProtect").warning("Database maintenance: " + e.getMessage());
                finish(sender, Phrase.build(Phrase.DB_FAILED, progress));
            }
            finally {
                running.set(false);
            }
        })) {
            progress = Phrase.build(Phrase.POOL_BUSY);
            running.set(false);
        }
    }

    private static void perform(CommandSender sender, String root, Object owner, Object pool, Options o,
            boolean check, Preview preview) throws SQLException, InterruptedException {
        boolean write = preview != null;
        if (write && (preview != pending || !preview.valid(owner, preview.code))) {
            finish(sender, Phrase.build(Phrase.DB_EXPIRED));
            return;
        }
        if (write && !Database.beginManualMaintenance()) {
            finish(sender, Phrase.build(Database.isIndexMaintenanceRunning() ? Phrase.UPGRADE_IN_PROGRESS : Phrase.DATABASE_BUSY));
            return;
        }
        try (Connection c = Database.openInspectionConnection()) {
            if (c == null || !current(pool, o)) {
                finish(sender, Phrase.build(Phrase.DATABASE_BUSY));
                return;
            }
            if (o.type().isPostgreSQL()) {
                try (var s = c.createStatement()) {
                    s.execute("SET lock_timeout='1s'");
                    s.execute("SET statement_timeout='8s'");
                }
            }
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
            pending = null;
            if (!preview.plan.sameWork(plan) || !preview.valid(owner, preview.code)) {
                finish(sender, Phrase.build(Phrase.DB_EXPIRED));
                return;
            }
            c.setReadOnly(false);
            if (o.mode() == Mode.REPACK && o.type().isPostgreSQL()) {
                try (var s = c.createStatement()) { s.execute("SET statement_timeout=0"); }
            }
            int done = 0, total = plan.steps().size();
            for (Step step : plan.steps()) {
                progress = Phrase.build(Phrase.DB_PROGRESS, done + "/" + total, step.name());
                if (!current(pool, o) || !Database.maintenanceReady() || Thread.currentThread().isInterrupted()) {
                    finish(sender, Phrase.build(Phrase.DB_PAUSED, done + "/" + total));
                    return;
                }
                try {
                    DatabasePlan.apply(c, o, step);
                }
                catch (SQLException e) {
                    if (!"55P03".equals(e.getSQLState())) throw e;
                    finish(sender, Phrase.build(Phrase.DB_PAUSED, done + "/" + total));
                    return;
                }
                done++;
            }
            finish(sender, Phrase.build(Phrase.DB_DONE, done + "/" + total));
        }
        finally {
            if (write) Database.endManualMaintenance();
        }
    }

    private static void showPlan(CommandSender sender, String root, Object owner, Object pool, Options o,
            boolean check, DatabasePlan plan) {
        if (!check) pending = null;
        say(sender, plan.target());
        var init = ConfigHandler.postgresInitResult;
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

    private static void finish(CommandSender sender, String message) {
        progress = message;
        say(sender, message);
    }

    private static void say(CommandSender sender, String text) {
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + text);
    }
}
