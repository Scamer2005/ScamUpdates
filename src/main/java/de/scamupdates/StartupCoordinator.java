package de.scamupdates;

import de.scamupdates.compat.CompatInfo;
import de.scamupdates.config.ConfigManager;
import de.scamupdates.config.CraftyConfig;
import de.scamupdates.crafty.CraftyCoordinator;
import de.scamupdates.history.HistoryEntry;
import de.scamupdates.security.Perm;
import de.scamupdates.state.PluginState;
import de.scamupdates.update.PostRestartVerifier;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Startkoordinator: laedt config.yml, baut die Kernservices sofort auf und fuehrt Internet- sowie
 * optionale Crafty-Pruefungen getrennt durch. Nur eine kaputte config.yml deaktiviert das Plugin;
 * fehlendes Internet schaltet in ACTIVE_OFFLINE, und Crafty-Fehler deaktivieren nur Crafty.
 */
public final class StartupCoordinator {
    private final ScamUpdates plugin;
    private final AtomicInteger generation = new AtomicInteger();
    private volatile BukkitTask periodic;
    private volatile BukkitTask restartTicker;

    public StartupCoordinator(ScamUpdates plugin) { this.plugin = plugin; }

    /** Hauptthread. */
    public void start(boolean firstRun) {
        final int gen = generation.incrementAndGet();
        stopScheduled();
        plugin.confirmations().clear();
        plugin.dropServices();
        plugin.log().clearSecrets();
        plugin.state().set(PluginState.STARTING, List.of());
        plugin.log().info("Startpruefungen laufen ...");

        ConfigManager config = plugin.config();
        ConfigManager.LoadResult lr = config.load();
        if (!lr.ok()) { fail(PluginState.DISABLED_CONFIGURATION_ERROR, lr.problems(), gen); return; }

        if (plugin.gui() != null) plugin.gui().reload();
        CompatInfo ci = CompatInfo.detect(config.testedVersions());
        plugin.setCompat(ci);
        if (ci.isSupported()) plugin.log().info("Minecraft " + ci.minecraft() + " (Paper-Build " + (ci.paperBuild() > 0 ? ci.paperBuild() : "?") + "): " + ci.status() + " - " + ci.detail());
        else plugin.log().warn("Kompatibilitaet: " + ci.status() + " - " + ci.detail());

        CraftyConfig cc = config.crafty();
        plugin.log().registerSecret(cc.apiToken());
        plugin.log().registerSecret(config.githubToken());
        plugin.craftyCoordinator().reset(cc.enabled());

        // Kernservices und lokale Funktionen sofort aktivieren (unabhaengig von Internet und Crafty)
        plugin.buildServices();
        plugin.state().set(PluginState.ACTIVE_OFFLINE, List.of("Netzwerkpruefung laeuft ..."));
        plugin.updates().cleanTmp();
        if (firstRun) {
            verifyPostRestart();
            if (plugin.queue() != null) plugin.queue().resetAmbiguousNotifications();
            if (config.restartsEnabled()) plugin.restartCoordinator().reconcileOnStartup(System.currentTimeMillis());
        } else if (plugin.restartCoordinator() != null) {
            plugin.restartCoordinator().onConfigReloaded(System.currentTimeMillis());
        }
        if (config.historyEnabled()) plugin.history().prune(System.currentTimeMillis());
        if (!cc.enabled()) plugin.evaluateLocalRestart();
        plugin.log().info("Kernfunktionen aktiv. Pruefe Internetverbindung" + (cc.enabled() ? " und Crafty ..." : " (Crafty deaktiviert)."));

        try {
            plugin.io().submit(() -> asyncChecks(cc, gen, firstRun));
        } catch (RuntimeException e) {
            plugin.log().error("Asynchrone Startpruefung konnte nicht gestartet werden", e);
        }
    }

    private void verifyPostRestart() {
        List<PostRestartVerifier.Report> reports = PostRestartVerifier.verify(plugin.transactions(),
                plugin.pluginsDir(), plugin.updateDir(), plugin.log(), plugin.queue());
        if (!reports.isEmpty()) {
            long ok = reports.stream().filter(x -> x.status() == PostRestartVerifier.Status.APPLIED).count();
            plugin.setPostRestartSummary(ok + "/" + reports.size() + " uebernommen");
            if (plugin.config().historyEnabled()) {
                for (PostRestartVerifier.Report r : reports) {
                    plugin.history().append(HistoryEntry.of("post-restart",
                            r.status() == PostRestartVerifier.Status.APPLIED ? "OK" : "WARN", "system",
                            r.plugin() + " -> " + r.expectedVersion() + ": " + r.status() + " (" + r.detail() + ")"));
                }
            }
        }
        Set<String> enabled = new HashSet<>();
        Set<String> disabled = new HashSet<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (p.isEnabled()) enabled.add(p.getName());
            else disabled.add(p.getName());
        }
        Path serverRoot = plugin.pluginsDir().getParent() != null ? plugin.pluginsDir().getParent() : plugin.pluginsDir();
        PostRestartVerifier.ServerVerifyReport srv = PostRestartVerifier.verifyServerUpdate(
                plugin.serverUpdateStore(),
                plugin.serverBackups(),
                plugin.pluginsDir(),
                serverRoot,
                plugin.config().serverUpdatePaperJar(),
                ScamUpdates.bukkitCodeSource(),
                plugin.compat().minecraft(),
                plugin.compat().paperBuild(),
                enabled,
                disabled,
                reports,
                plugin.log());
        if (srv.status() != PostRestartVerifier.ServerVerifyStatus.NONE) {
            plugin.setPostRestartSummary(srv.summary());
            if (plugin.config().historyEnabled()) {
                String res = switch (srv.status()) {
                    case OK -> "OK";
                    case WARN -> "WARN";
                    default -> "FAILED";
                };
                String detail = srv.issues().isEmpty() ? srv.summary() : srv.summary() + " | " + String.join("; ", srv.issues());
                plugin.history().append(HistoryEntry.of("server-post-restart", res, "system", detail));
            }
            if (srv.status() != PostRestartVerifier.ServerVerifyStatus.OK) {
                Component warn = plugin.messages().render("serverupdate.verify-failed",
                        de.scamupdates.messaging.Messages.ph("summary", srv.summary()),
                        de.scamupdates.messaging.Messages.ph("backup", srv.backupId().isBlank() ? "-" : srv.backupId()));
                Bukkit.getConsoleSender().sendMessage(warn);
                for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                    if (Perm.NOTIFY.allows(n -> p.hasPermission(n))) {
                        p.sendMessage(warn);
                    }
                }
            }
        }
    }

    private void asyncChecks(CraftyConfig cc, int gen, boolean firstRun) {
        try {
            if (gen != generation.get()) return;
            boolean online = plugin.connectivity().refresh();
            if (gen != generation.get()) return;

            CraftyCoordinator.Evaluation craftyEval = plugin.craftyCoordinator().evaluateAndConnect(cc, plugin.config().localRestartCommand());
            if (gen != generation.get()) return;

            plugin.runMain(() -> {
                if (gen != generation.get() || !plugin.state().isOperational()) return;
                if (cc.enabled() && craftyEval.degraded()) {
                    plugin.notifier().sendCraftyDegraded(Bukkit.getConsoleSender(), craftyEval.detail());
                    for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                        if (Perm.NOTIFY.allows(n -> p.hasPermission(n))) {
                            plugin.notifier().sendCraftyDegraded(p, craftyEval.detail());
                        }
                    }
                }
                if (!online) {
                    plugin.notifier().sendOfflineNotice(Bukkit.getConsoleSender());
                    for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                        if (Perm.NOTIFY.allows(n -> p.hasPermission(n))) plugin.notifier().sendOfflineNotice(p);
                    }
                }
                schedulePeriodic();
                scheduleRestartTicker();
                if (firstRun) schedulePrune();
                if (plugin.state().isOnline()) {
                    if (plugin.config().checkOnStart()) {
                        runAutoCheck();
                    } else if (!plugin.queue().all().isEmpty()) {
                        List<String> queued = plugin.queue().all().stream().map(e -> e.plugin()).toList();
                        recheckQueuedAtStartup(queued, 0, gen);
                    }
                }
            });
        } catch (Throwable t) {
            plugin.log().error("Unerwarteter Fehler bei den asynchronen Startpruefungen (lokale Funktionen bleiben aktiv)", t);
        }
    }

    private void runAutoCheck() {
        if (!plugin.state().isOnline() || plugin.lock().isBusy() || plugin.updates() == null) return;
        plugin.updates().check().whenComplete((snap, err) -> plugin.runMain(() -> {
            if (err != null) {
                plugin.log().warn("Automatische Pruefung fehlgeschlagen: " + plugin.log().redact(String.valueOf(err.getMessage())));
                return;
            }
            plugin.notifier().broadcastToOnlineAdmins();
            plugin.notifier().broadcastQueueNotifications();
        }));
    }

    private void recheckQueuedAtStartup(List<String> queuedPlugins, int idx, int gen) {
        if (gen != generation.get() || !plugin.state().isOnline() || plugin.updates() == null) return;
        if (idx >= queuedPlugins.size()) {
            plugin.notifier().broadcastQueueNotifications();
            return;
        }
        String name = queuedPlugins.get(idx);
        plugin.updates().checkSingle(name, "queue-startup").whenComplete((st, err) -> plugin.runMain(() -> {
            if (err != null) {
                plugin.log().debug("Warteschlangen-Startpruefung fuer " + name + " uebersprungen: " + err.getMessage());
            }
            recheckQueuedAtStartup(queuedPlugins, idx + 1, gen);
        }));
    }

    private void schedulePrune() {
        long day = 24L * 60 * 60 * 20;
        plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, () -> {
            if (plugin.state().isOperational() && plugin.config().historyEnabled()) plugin.history().prune(System.currentTimeMillis());
        }, day, day);
    }

    private void schedulePeriodic() {
        int minutes = plugin.config().checkIntervalMinutes();
        if (minutes <= 0) return;
        long ticks = minutes * 60L * 20L;
        periodic = plugin.getServer().getScheduler().runTaskTimer(plugin, this::periodicTick, ticks, ticks);
    }

    private void periodicTick() {
        if (!plugin.state().isOperational()) return;
        if (plugin.state().isOnline()) {
            runAutoCheck();
            return;
        }
        plugin.io().submit(() -> {
            if (plugin.connectivity().refresh()) {
                plugin.runMain(this::runAutoCheck);
            }
        });
    }

    private void scheduleRestartTicker() {
        if (!plugin.config().restartsEnabled()) return;
        restartTicker = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            if (plugin.state().isOperational() && plugin.config().restartsEnabled()) {
                plugin.restartCoordinator().tick(System.currentTimeMillis());
            }
        }, 20L, 20L);
    }

    void stopScheduled() {
        BukkitTask t = periodic;
        if (t != null) t.cancel();
        periodic = null;
        BukkitTask rt = restartTicker;
        if (rt != null) rt.cancel();
        restartTicker = null;
    }

    private void fail(PluginState s, List<String> details, int gen) {
        if (gen != generation.get()) return;
        plugin.state().set(s, details);
        plugin.log().error("ScamUpdates deaktiviert: " + s + " - " + String.join("; ", details), null);
        plugin.runMain(() -> {
            if (gen != generation.get()) return;
            stopScheduled();
            plugin.dropServices();
            Component msg = plugin.notifier().stateErrorMessage();
            Bukkit.getConsoleSender().sendMessage(msg);
            for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
                if (Perm.NOTIFY.allows(n -> p.hasPermission(n))) plugin.notifier().sendStateError(p);
            }
        });
    }

    public void shutdown() {
        generation.incrementAndGet();
        stopScheduled();
    }
}
