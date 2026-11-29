package de.scamupdates.update;

import de.scamupdates.backup.BackupManager;
import de.scamupdates.backup.ServerBackupManager;
import de.scamupdates.compat.CompatInfo;
import de.scamupdates.config.ConfigManager;
import de.scamupdates.crafty.CraftyClient;
import de.scamupdates.crafty.CraftyCoordinator;
import de.scamupdates.history.HistoryEntry;
import de.scamupdates.history.HistoryStore;
import de.scamupdates.logging.ScamLog;
import de.scamupdates.match.MatchService;
import de.scamupdates.model.PluginInfo;
import de.scamupdates.model.UpdateCandidate;
import de.scamupdates.net.ConnectivityGuard;
import de.scamupdates.net.HttpService;
import de.scamupdates.net.PaperDownloads;
import de.scamupdates.ops.OpStatus;
import de.scamupdates.ops.OpType;
import de.scamupdates.ops.Operation;
import de.scamupdates.ops.OperationRegistry;
import de.scamupdates.queue.UpdateQueueStore;
import de.scamupdates.scan.PluginJarIndex;
import de.scamupdates.scan.PluginScanner;
import de.scamupdates.security.OperationLock;
import de.scamupdates.sources.SourceRegistry;
import de.scamupdates.state.StateManager;
import de.scamupdates.swap.PaperJarValidator;
import de.scamupdates.swap.RunningJarLocator;
import de.scamupdates.swap.SwapLauncher;
import de.scamupdates.utils.AtomicFiles;
import de.scamupdates.utils.Hashing;
import org.bukkit.Bukkit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Koordiniert vollstaendige Serverupdates (Paper + Plugins gemeinsam) sowie
 * die kontrollierte Wiederherstellung aus Server-Backup-Snapshots.
 */
public final class ServerUpdateService {

    public record TargetDiscovery(String currentMc, int currentBuild, PaperDownloads.PaperStatus status,
                                  List<ServerUpdatePlanner.TargetVersionOption> options) {}

    public record ExecutionOutcome(boolean ok, boolean swapTriggered, boolean restartNeeded,
                                   String opId, String backupId, List<String> details) {}

    public record RestoreOutcome(boolean ok, boolean swapTriggered, boolean restartNeeded,
                                 int pluginsRestored, List<String> details) {}

    private final StateManager state;
    private final ConfigManager config;
    private final ScamLog log;
    private final HttpService http;
    private final PaperDownloads paper;
    private final SourceRegistry registry;
    private final MatchService matches;
    private final TransactionStore transactions;
    private final Stager stager;
    private final BackupManager backups;
    private final ServerBackupManager serverBackups;
    private final ServerUpdateStore serverUpdateStore;
    private final OperationLock lock;
    private final OperationRegistry ops;
    private final ExecutorService io;
    private final Path serverRoot;
    private final Path pluginsDir;
    private final Path updateDir;
    private final Path dataDir;
    private final Path tmpDir;
    private final CraftyCoordinator craftyCoordinator;

    private volatile ConnectivityGuard connectivity;
    private volatile UpdateQueueStore queue;
    private volatile HistoryStore history;
    private volatile Supplier<List<PluginInfo>> pluginCollector = PluginScanner::collectMetadata;
    private volatile Supplier<String> mcVersion = Bukkit::getMinecraftVersion;
    private volatile Supplier<Integer> paperBuild = () -> -1;
    private volatile Supplier<Path> bukkitCodeSource = () -> null;
    private volatile Consumer<Runnable> mainRunner = r -> {};
    private volatile Runnable shutdownAction = Bukkit::shutdown;

    public ServerUpdateService(StateManager state, ConfigManager config, ScamLog log, HttpService http,
                               PaperDownloads paper, SourceRegistry registry, MatchService matches,
                               TransactionStore transactions, Stager stager, BackupManager backups,
                               ServerBackupManager serverBackups, ServerUpdateStore serverUpdateStore,
                               OperationLock lock, OperationRegistry ops, ExecutorService io,
                               Path serverRoot, Path pluginsDir, Path updateDir, Path dataDir,
                               CraftyCoordinator craftyCoordinator) {
        this.state = state;
        this.config = config;
        this.log = log;
        this.http = http;
        this.paper = paper;
        this.registry = registry;
        this.matches = matches;
        this.transactions = transactions;
        this.stager = stager;
        this.backups = backups;
        this.serverBackups = serverBackups;
        this.serverUpdateStore = serverUpdateStore;
        this.lock = lock;
        this.ops = ops;
        this.io = io;
        this.serverRoot = serverRoot.toAbsolutePath().normalize();
        this.pluginsDir = pluginsDir.toAbsolutePath().normalize();
        this.updateDir = updateDir.toAbsolutePath().normalize();
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.tmpDir = this.dataDir.resolve("tmp");
        this.craftyCoordinator = craftyCoordinator;
    }

    public void setConnectivity(ConnectivityGuard connectivity) { this.connectivity = connectivity; }
    public void setQueue(UpdateQueueStore queue) { this.queue = queue; }
    public void setHistory(HistoryStore history) { this.history = history; }
    public void setPluginCollector(Supplier<List<PluginInfo>> pluginCollector) { this.pluginCollector = pluginCollector; }
    public void setMcVersion(Supplier<String> mcVersion) { this.mcVersion = mcVersion; }
    public void setPaperBuild(Supplier<Integer> paperBuild) { this.paperBuild = paperBuild; }
    public void setBukkitCodeSource(Supplier<Path> bukkitCodeSource) { this.bukkitCodeSource = bukkitCodeSource; }
    public void setMainRunner(Consumer<Runnable> mainRunner) { this.mainRunner = mainRunner; }
    public void setShutdownAction(Runnable shutdownAction) { this.shutdownAction = shutdownAction; }

    /** Laedt verfuegbare Paper-Zielversionen asynchron. */
    public CompletableFuture<TargetDiscovery> discoverTargets() {
        CompletableFuture<TargetDiscovery> f = new CompletableFuture<>();
        try {
            state.requireActive();
        } catch (IllegalStateException e) {
            f.completeExceptionally(e);
            return f;
        }
        io.submit(() -> {
            try {
                if (!state.isOnline() && connectivity != null) connectivity.ensureOnlineOrRefresh();
                state.requireOnline();
                String curMc = mcVersion.get();
                int curBuild = paperBuild.get();
                PaperDownloads.PaperStatus st = paper.status(curMc, curBuild);
                List<String> versions = paper.versions();
                List<ServerUpdatePlanner.TargetVersionOption> options = new ArrayList<>();
                for (String v : versions) {
                    options.add(ServerUpdatePlanner.evaluateTargetVersion(curMc, v, config.testedVersions()));
                }
                f.complete(new TargetDiscovery(curMc, curBuild, st, List.copyOf(options)));
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f;
    }

    /** Plant ein Serverupdate fuer targetMc (stabilster Build oder konkret gewaehlter Build) inklusive Plugin-Analyse. */
    public CompletableFuture<ServerUpdatePlanner.ServerPlan> plan(String targetMc, Integer requestedBuildId) {
        CompletableFuture<ServerUpdatePlanner.ServerPlan> f = new CompletableFuture<>();
        try {
            state.requireActive();
        } catch (IllegalStateException e) {
            f.completeExceptionally(e);
            return f;
        }
        List<PluginInfo> metas = pluginCollector.get();
        io.submit(() -> {
            try {
                if (!state.isOnline() && connectivity != null) connectivity.ensureOnlineOrRefresh();
                state.requireOnline();
                String fromMc = mcVersion.get();
                int fromBuild = paperBuild.get();
                List<PluginInfo> plugins = PluginJarIndex.attach(metas, pluginsDir);

                List<PaperDownloads.Build> builds = paper.builds(targetMc);
                PaperDownloads.Build targetBuild = null;
                if (requestedBuildId != null && requestedBuildId > 0) {
                    targetBuild = builds.stream().filter(b -> b.id() == requestedBuildId).findFirst().orElse(null);
                } else {
                    targetBuild = builds.stream().filter(b -> "STABLE".equalsIgnoreCase(b.channel())).findFirst().orElse(null);
                }

                SwapLauncher.Readiness readiness = evaluateSwapReadiness();
                ServerUpdatePlanner.ServerPlan plan = ServerUpdatePlanner.buildPlan(
                        fromMc, fromBuild, targetMc, targetBuild, readiness, plugins,
                        config, registry, matches, transactions,
                        config.serverUpdateAllowDowngrade(), state.isOnline());
                f.complete(plan);
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f;
    }

    public SwapLauncher.Readiness evaluateSwapReadiness() {
        boolean craftyReady = craftyCoordinator != null && craftyCoordinator.isReady();
        return SwapLauncher.checkReadiness(
                serverRoot,
                config.craftyEnabled(),
                config.crafty().restartEnabled(),
                craftyReady,
                config.crafty(),
                config.serverUpdateStartScript(),
                config.serverUpdatePaperJar(),
                bukkitCodeSource.get());
    }

    /** Fuehrt ein geplantes Serverupdate transaktional aus (Backup -> Paper & Plugin Download -> Staging -> Swap + Stop). */
    public CompletableFuture<ExecutionOutcome> execute(ServerUpdatePlanner.ServerPlan plan,
                                                     Set<String> selectedPlugins,
                                                     String actor,
                                                     Consumer<String> progress) {
        CompletableFuture<ExecutionOutcome> f = new CompletableFuture<>();
        try {
            state.requireActive();
        } catch (IllegalStateException e) {
            f.completeExceptionally(e);
            return f;
        }
        if (plan == null || plan.hasBlockers()) {
            f.complete(new ExecutionOutcome(false, false, false, "", "",
                    plan == null ? List.of("Kein gueltiger Update-Plan") : plan.blockers()));
            return f;
        }
        Optional<OperationLock.Handle> handle = lock.tryAcquire("server-update");
        if (handle.isEmpty()) {
            f.completeExceptionally(new UpdateService.BusyException(lock.holder()));
            return f;
        }
        List<PluginInfo> currentMetas = pluginCollector.get();
        String safeActor = actor == null || actor.isBlank() ? "system" : actor;
        Consumer<String> notify = progress == null ? s -> {} : progress;

        try {
            io.submit(() -> {
                Operation op = null;
                Path paperTmp = null;
                try (OperationLock.Handle h = handle.get()) {
                    if (!state.isOnline() && connectivity != null) connectivity.ensureOnlineOrRefresh();
                    state.requireOnline();

                    op = ops.begin(OpType.SERVER_UPDATE, plan.targetMc(), safeActor).orElse(null);
                    String opId = op != null ? op.id() : "srv-" + UUID.randomUUID().toString().substring(0, 8);
                    List<PluginInfo> installed = PluginJarIndex.attach(currentMetas, pluginsDir);

                    // 1. Laufende Paper-JAR erneut pruefen (bei Swap zwingend)
                    SwapLauncher.Readiness readiness = evaluateSwapReadiness();
                    if (plan.swapNeeded() && !readiness.ready()) {
                        String msg = "Swap-Vorpruefung fehlgeschlagen: " + readiness.detail();
                        finishFailed(op, safeActor, msg);
                        f.complete(new ExecutionOutcome(false, false, false, opId, "", List.of(msg)));
                        return;
                    }
                    Path currentPaperJar = readiness.currentPaperJar();
                    if (currentPaperJar == null) {
                        RunningJarLocator.Resolution loc = RunningJarLocator.locate(
                                serverRoot, config.serverUpdatePaperJar(), null, bukkitCodeSource.get());
                        currentPaperJar = loc.jarPath();
                    }

                    // 2. Vollstaendiges Server-Backup erstellen BEFORE any files change
                    notify.accept("Erstelle vollstaendigen Server-Backup-Snapshot (" + opId + ") ...");
                    if (op != null) ops.progress(op, 10, "Server-Backup");
                    ServerBackupManager.Snapshot snapshot = serverBackups.createSnapshot(
                            opId, safeActor, plan.fromMc(), plan.fromBuild(),
                            plan.targetMc(), plan.targetBuild().id(),
                            currentPaperJar, installed, config.maxServerSnapshots());

                    List<String> expectedActive = installed.stream().map(PluginInfo::name).toList();
                    String resultRel = "plugins/ScamUpdates/swap-result-" + opId + ".properties";
                    ServerUpdateStore.Transaction tx = new ServerUpdateStore.Transaction(
                            opId, ServerUpdateStore.State.BACKED_UP, System.currentTimeMillis(), System.currentTimeMillis(),
                            safeActor, plan.fromMc(), plan.fromBuild(), plan.targetMc(), plan.targetBuild().id(),
                            plan.targetBuild().fileName(), plan.targetBuild().sha256(),
                            snapshot.paperFile(), snapshot.paperSha256(), snapshot.opId(), resultRel,
                            plan.swapNeeded(), List.of(), expectedActive, "Server-Backup erstellt");
                    serverUpdateStore.save(tx);

                    // 3. Paper-JAR herunterladen & strikt pruefen
                    if (plan.swapNeeded()) {
                        notify.accept("Lade Paper " + plan.targetMc() + " #" + plan.targetBuild().id() + " herunter ...");
                        if (op != null) ops.progress(op, 30, "Paper-Download");
                        Files.createDirectories(tmpDir);
                        paperTmp = tmpDir.resolve("paper-" + opId + ".jar.part");
                        String paperUrl = plan.targetBuild().url();
                        if (paperUrl == null || paperUrl.isBlank()) {
                            throw new IOException("Paper-Download-URL fehlt fuer Build #" + plan.targetBuild().id());
                        }
                        http.download(paperUrl, paperTmp, config.maxDownloadBytes(), Duration.ofSeconds(config.downloadTimeoutSeconds()));
                        if (plan.targetBuild().sha256() == null || plan.targetBuild().sha256().isBlank()) {
                            throw new IOException("Paper-API hat keine SHA-256-Pruefsumme geliefert; Abbruch aus Sicherheitsgruenden");
                        }
                        PaperJarValidator.validate(paperTmp, plan.targetBuild().sha256());
                        log.info("Paper-JAR validiert (" + plan.targetBuild().fileName() + ", SHA-256 OK).");
                    }

                    // 4. Ausgewaehlte Plugins gegen targetMc herunterladen & stagen
                    notify.accept("Bereite ausgewaehlte Plugin-Updates fuer " + plan.targetMc() + " vor ...");
                    if (op != null) ops.progress(op, 55, "Plugin-Updates");
                    Set<String> selectedLower = new HashSet<>();
                    if (selectedPlugins != null) {
                        for (String s : selectedPlugins) selectedLower.add(s.toLowerCase(Locale.ROOT));
                    }
                    DownloadPipeline pipeline = new DownloadPipeline(tmpDir,
                            (url, target) -> http.download(url, target, config.maxDownloadBytes(), Duration.ofSeconds(config.downloadTimeoutSeconds())),
                            plan.targetMc(), config.requireChecksum());

                    List<ServerUpdateStore.PlannedPlugin> plannedOutcomes = new ArrayList<>();
                    List<String> details = new ArrayList<>();
                    int stagedPlugins = 0;
                    int pluginFailures = 0;

                    for (ServerUpdatePlanner.PluginPlan pp : plan.plugins()) {
                        String pName = pp.plugin().name();
                        boolean chosen = selectedPlugins == null ? pp.selectedByDefault()
                                : selectedLower.contains(pName.toLowerCase(Locale.ROOT));
                        if (!chosen || pp.release() == null || pp.release().downloadUrl() == null || pp.release().downloadUrl().isBlank()) {
                            plannedOutcomes.add(new ServerUpdateStore.PlannedPlugin(
                                    pName, pp.plugin().version(), pp.release() == null ? "-" : pp.release().version(),
                                    pp.compat().name(), pp.detail()));
                            continue;
                        }
                        if (transactions.get(pName).isPresent()) {
                            plannedOutcomes.add(new ServerUpdateStore.PlannedPlugin(
                                    pName, pp.plugin().version(), pp.release().version(),
                                    "ALREADY_PENDING", "Bereits vorgemerkt"));
                            continue;
                        }
                        if (pp.plugin().jarPath() == null) {
                            pluginFailures++;
                            plannedOutcomes.add(new ServerUpdateStore.PlannedPlugin(
                                    pName, pp.plugin().version(), pp.release().version(),
                                    "SKIPPED_ERROR", "Installierte JAR nicht gefunden"));
                            continue;
                        }
                        try {
                            UpdateCandidate cand = new UpdateCandidate(pp.plugin(), pp.project(), pp.release());
                            DownloadPipeline.Prepared prep = pipeline.prepare(cand);
                            Stager.Result sr = stager.stage(pName, pp.plugin().version(), pp.plugin().jarPath(), prep.tmp());
                            transactions.put(new TransactionStore.Pending(pName, TransactionStore.Kind.UPDATE,
                                    pp.plugin().version(), pp.release().version(),
                                    sr.stagedFile().getFileName().toString(), sr.sha256(), System.currentTimeMillis()));
                            if (queue != null) queue.remove(pName);
                            stagedPlugins++;
                            plannedOutcomes.add(new ServerUpdateStore.PlannedPlugin(
                                    pName, pp.plugin().version(), pp.release().version(),
                                    "STAGED", "Vorgemerkt (" + pp.compat() + ")"));
                            notify.accept("Plugin vorgemerkt: " + pName + " -> " + pp.release().version());
                        } catch (DownloadPipeline.DownloadException | IOException e) {
                            pluginFailures++;
                            String errMsg = log.redact(String.valueOf(e.getMessage()));
                            plannedOutcomes.add(new ServerUpdateStore.PlannedPlugin(
                                    pName, pp.plugin().version(), pp.release().version(),
                                    "SKIPPED_ERROR", errMsg));
                            details.add(pName + ": uebersprungen (" + errMsg + ")");
                            log.warn("Plugin-Update im Serverupdate uebersprungen (" + pName + "): " + errMsg);
                        }
                    }

                    // All-or-nothing Check falls aktiviert
                    if (config.allOrNothing() && pluginFailures > 0) {
                        throw new IOException("Serverupdate abgebrochen (downloads.all-or-nothing aktiv; " + pluginFailures + " Plugin-Fehler).");
                    }

                    // 5. Transaktion sichern
                    ServerUpdateStore.Transaction stagedTx = new ServerUpdateStore.Transaction(
                            opId, ServerUpdateStore.State.STAGED, tx.createdAt(), System.currentTimeMillis(),
                            safeActor, plan.fromMc(), plan.fromBuild(), plan.targetMc(), plan.targetBuild().id(),
                            plan.targetBuild().fileName(), plan.targetBuild().sha256(),
                            snapshot.paperFile(), snapshot.paperSha256(), snapshot.opId(), resultRel,
                            plan.swapNeeded(), List.copyOf(plannedOutcomes), expectedActive,
                            stagedPlugins + " Plugin(s) vorgemerkt");
                    serverUpdateStore.save(stagedTx);

                    // 6. Ohne Paper-Wechsel: normaler Plugin-Neustart genuegt
                    if (!plan.swapNeeded()) {
                        details.add("Paper-Build ist bereits aktuell; " + stagedPlugins + " Plugin-Update(s) vorgemerkt.");
                        recordHistory("server-update", pluginFailures > 0 ? "WARN" : "OK", safeActor,
                                "Serverupdate ohne Paper-Swap (" + plan.targetMc() + "): " + stagedPlugins + " Plugin(s) vorgemerkt",
                                plan.targetMc(), plannedOutcomes);
                        if (op != null) ops.finish(op, OpStatus.SUCCEEDED, stagedPlugins + " Plugin(s) vorgemerkt");
                        f.complete(new ExecutionOutcome(true, false, stagedPlugins > 0, opId, snapshot.opId(), List.copyOf(details)));
                        return;
                    }

                    // 7. Mit Paper-JAR-Tausch: externen Java-17-Helfer starten und Server sauber herunterfahren
                    if (op != null) ops.progress(op, 85, "Starte externen Swap-Helfer");
                    Path stagedPaperFinal = dataDir.resolve("tmp").resolve("paper-staged-" + opId + ".jar");
                    AtomicFiles.moveReplace(paperTmp, stagedPaperFinal);
                    paperTmp = null;

                    Path backupPaper = serverBackups.paperBackupFile(snapshot);
                    Path swapWorkDir = dataDir.resolve("swap-helper").resolve(opId);
                    SwapLauncher.SwapPlan swapPlan = new SwapLauncher.SwapPlan(
                            opId, serverRoot, swapWorkDir, currentPaperJar, stagedPaperFinal, backupPaper,
                            plan.targetBuild().sha256(), snapshot.paperSha256(),
                            readiness.mode(), readiness.startScript(), readiness.scriptArgs(),
                            config.crafty(), config.serverUpdateSwapWaitSeconds() * 1000L,
                            serverRoot.resolve(resultRel), dataDir.resolve("logs").resolve("swap-helper-" + opId + ".log"));

                    SwapLauncher.LaunchOutcome launch = SwapLauncher.launch(swapPlan);
                    serverUpdateStore.save(stagedTx.withState(ServerUpdateStore.State.SWAPPING, launch.detail()));
                    recordHistory("server-update", pluginFailures > 0 ? "WARN" : "OK", safeActor,
                            "Serverupdate vorbereitet (" + plan.fromMc() + " -> " + plan.targetMc() + " #"
                                    + plan.targetBuild().id() + ", " + stagedPlugins + " Plugins); starte Swap + Neustart",
                            plan.targetMc(), plannedOutcomes);
                    if (op != null) ops.finish(op, OpStatus.SUCCEEDED, "Swap-Helfer gestartet; Server stoppt");

                    details.add("Server-Backup: " + snapshot.opId());
                    details.add("Paper-Ziel: " + plan.targetMc() + " #" + plan.targetBuild().id());
                    details.add("Plugins vorgemerkt: " + stagedPlugins + (pluginFailures > 0 ? " (" + pluginFailures + " uebersprungen)" : ""));
                    details.add(launch.detail());

                    notify.accept("Swap-Helfer aktiv. Server faehrt kontrolliert herunter ...");
                    triggerControlledStop(readiness.mode());
                    f.complete(new ExecutionOutcome(true, true, true, opId, snapshot.opId(), List.copyOf(details)));
                } catch (Throwable t) {
                    if (paperTmp != null) AtomicFiles.deleteQuietly(paperTmp);
                    String err = log.redact(String.valueOf(t.getMessage()));
                    log.error("Serverupdate fehlgeschlagen", t);
                    finishFailed(op, safeActor, err);
                    f.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            handle.get().close();
            f.completeExceptionally(e);
        }
        return f;
    }

    /**
     * Stellt Plugins und/oder die vorherige Paper-JAR kontrolliert aus einem Server-Backup-Snapshot wieder her.
     */
    public CompletableFuture<RestoreOutcome> restoreSnapshot(String snapshotId, boolean restorePaper,
                                                             Set<String> pluginNames, String actor) {
        CompletableFuture<RestoreOutcome> f = new CompletableFuture<>();
        try {
            state.requireActive();
        } catch (IllegalStateException e) {
            f.completeExceptionally(e);
            return f;
        }
        Optional<OperationLock.Handle> handle = lock.tryAcquire("server-restore");
        if (handle.isEmpty()) {
            f.completeExceptionally(new UpdateService.BusyException(lock.holder()));
            return f;
        }
        List<PluginInfo> metas = pluginCollector.get();
        String safeActor = actor == null || actor.isBlank() ? "system" : actor;

        try {
            io.submit(() -> {
                Operation op = null;
                try (OperationLock.Handle h = handle.get()) {
                    op = ops.begin(OpType.RESTORE, "server:" + snapshotId, safeActor).orElse(null);
                    Optional<ServerBackupManager.Snapshot> snapOpt = serverBackups.get(snapshotId);
                    if (snapOpt.isEmpty()) {
                        String msg = "Server-Backup '" + snapshotId + "' nicht gefunden";
                        finishFailed(op, safeActor, msg);
                        f.complete(new RestoreOutcome(false, false, false, 0, List.of(msg)));
                        return;
                    }
                    ServerBackupManager.Snapshot snap = snapOpt.get();
                    ServerBackupManager.IntegrityReport ir = serverBackups.verify(snap);
                    if (!ir.ok()) {
                        String msg = "Server-Backup ist beschaedigt/unvollstaendig: " + String.join("; ", ir.problems());
                        finishFailed(op, safeActor, msg);
                        f.complete(new RestoreOutcome(false, false, false, 0, List.of(msg)));
                        return;
                    }

                    SwapLauncher.Readiness readiness = restorePaper ? evaluateSwapReadiness() : null;
                    if (restorePaper && !readiness.ready()) {
                        String msg = "Paper-Wiederherstellung nicht moeglich: " + readiness.detail();
                        finishFailed(op, safeActor, msg);
                        f.complete(new RestoreOutcome(false, false, false, 0, List.of(msg)));
                        return;
                    }

                    List<PluginInfo> installed = PluginJarIndex.attach(metas, pluginsDir);
                    Set<String> filter = new HashSet<>();
                    if (pluginNames != null) {
                        for (String n : pluginNames) filter.add(n.toLowerCase(Locale.ROOT));
                    }
                    int restoredPlugins = 0;
                    List<String> details = new ArrayList<>();
                    List<ServerUpdateStore.PlannedPlugin> planned = new ArrayList<>();

                    for (ServerBackupManager.PluginEntry pe : snap.plugins()) {
                        if (!filter.isEmpty() && !filter.contains(pe.name().toLowerCase(Locale.ROOT))) continue;
                        if (transactions.get(pe.name()).isPresent()) {
                            details.add(pe.name() + ": bereits vorgemerkt, uebersprungen");
                            continue;
                        }
                        Path backupJar = serverBackups.pluginBackupFile(snap, pe);
                        PluginInfo cur = installed.stream()
                                .filter(p -> p.name().equalsIgnoreCase(pe.name()))
                                .findFirst().orElse(null);
                        if (cur != null && cur.jarPath() != null) {
                            if (Hashing.sha256(cur.jarPath()).equalsIgnoreCase(pe.sha256())) {
                                continue;
                            }
                            Files.createDirectories(tmpDir);
                            Path tmp = tmpDir.resolve("restore-" + UUID.randomUUID() + ".part");
                            try {
                                Files.copy(backupJar, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                String targetMc = restorePaper ? snap.fromMc() : mcVersion.get();
                                JarValidator.validate(tmp, pe.name(), targetMc);
                                Stager.Result sr = stager.stage(pe.name(), cur.version(), cur.jarPath(), tmp);
                                transactions.put(new TransactionStore.Pending(pe.name(), TransactionStore.Kind.RESTORE,
                                        cur.version(), pe.version(), sr.stagedFile().getFileName().toString(), sr.sha256(),
                                        System.currentTimeMillis()));
                                restoredPlugins++;
                                planned.add(new ServerUpdateStore.PlannedPlugin(pe.name(), cur.version(), pe.version(), "STAGED", "Rollback"));
                            } finally {
                                AtomicFiles.deleteQuietly(tmp);
                            }
                        } else {
                            // Fehlendes Plugin direkt in plugins/ wiederherstellen
                            Path target = AtomicFiles.requireInside(pluginsDir, pe.fileName());
                            Files.createDirectories(pluginsDir);
                            Path tmp = tmpDir.resolve("restore-direct-" + UUID.randomUUID() + ".part");
                            Files.createDirectories(tmpDir);
                            try {
                                Files.copy(backupJar, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                AtomicFiles.moveReplace(tmp, target);
                                restoredPlugins++;
                                planned.add(new ServerUpdateStore.PlannedPlugin(pe.name(), "fehlend", pe.version(), "RESTORED_DIRECT", "JAR wiederhergestellt"));
                            } finally {
                                AtomicFiles.deleteQuietly(tmp);
                            }
                        }
                    }

                    if (!restorePaper) {
                        String msg = restoredPlugins + " Plugin(s) aus Server-Backup " + snap.opId() + " wiederhergestellt/vorgemerkt.";
                        recordHistory("server-restore", "OK", safeActor, msg, mcVersion.get(), planned);
                        if (op != null) ops.finish(op, OpStatus.SUCCEEDED, msg);
                        details.add(msg);
                        f.complete(new RestoreOutcome(true, false, restoredPlugins > 0, restoredPlugins, List.copyOf(details)));
                        return;
                    }

                    // Paper-JAR ebenfalls aus Snapshot wiederherstellen (ueber externen Swap-Helfer)
                    Path backupPaper = serverBackups.paperBackupFile(snap);
                    PaperJarValidator.validate(backupPaper, snap.paperSha256());
                    String restoreOpId = op != null ? op.id() : "rst-" + UUID.randomUUID().toString().substring(0, 8);
                    Files.createDirectories(tmpDir);
                    Path stagedRestorePaper = tmpDir.resolve("paper-restore-" + restoreOpId + ".jar");
                    Files.copy(backupPaper, stagedRestorePaper, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                    String resultRel = "plugins/ScamUpdates/swap-result-" + restoreOpId + ".properties";
                    ServerUpdateStore.Transaction tx = new ServerUpdateStore.Transaction(
                            restoreOpId, ServerUpdateStore.State.SWAPPING, System.currentTimeMillis(), System.currentTimeMillis(),
                            safeActor, mcVersion.get(), paperBuild.get(), snap.fromMc(), snap.fromBuild(),
                            snap.paperFile(), snap.paperSha256(), "", "", snap.opId(), resultRel, true,
                            List.copyOf(planned), snap.plugins().stream().map(ServerBackupManager.PluginEntry::name).toList(),
                            "Wiederherstellung aus Backup " + snap.opId());
                    serverUpdateStore.save(tx);

                    Path swapWorkDir = dataDir.resolve("swap-helper").resolve(restoreOpId);
                    SwapLauncher.SwapPlan swapPlan = new SwapLauncher.SwapPlan(
                            restoreOpId, serverRoot, swapWorkDir, readiness.currentPaperJar(), stagedRestorePaper, backupPaper,
                            snap.paperSha256(), snap.paperSha256(),
                            readiness.mode(), readiness.startScript(), readiness.scriptArgs(),
                            config.crafty(), config.serverUpdateSwapWaitSeconds() * 1000L,
                            serverRoot.resolve(resultRel), dataDir.resolve("logs").resolve("swap-helper-" + restoreOpId + ".log"));
                    SwapLauncher.LaunchOutcome launch = SwapLauncher.launch(swapPlan);

                    String msg = "Recovery auf " + snap.fromMc() + " #" + snap.fromBuild() + " vorbereitet (" + restoredPlugins + " Plugins)";
                    recordHistory("server-restore", "OK", safeActor, msg, snap.fromMc(), planned);
                    if (op != null) ops.finish(op, OpStatus.SUCCEEDED, msg);
                    details.add(msg);
                    details.add(launch.detail());

                    triggerControlledStop(readiness.mode());
                    f.complete(new RestoreOutcome(true, true, true, restoredPlugins, List.copyOf(details)));
                } catch (Throwable t) {
                    String err = log.redact(String.valueOf(t.getMessage()));
                    log.error("Server-Backup-Wiederherstellung fehlgeschlagen", t);
                    finishFailed(op, safeActor, err);
                    f.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            handle.get().close();
            f.completeExceptionally(e);
        }
        return f;
    }

    private void triggerControlledStop(SwapLauncher.LaunchMode mode) {
        if (mode == SwapLauncher.LaunchMode.CRAFTY && craftyCoordinator != null) {
            CraftyClient client = craftyCoordinator.client();
            if (client != null) {
                CraftyClient.Result res = client.stopServer();
                if (res.ok()) {
                    log.info("Crafty stop_server angenommen (HTTP " + res.httpStatus() + ").");
                    return;
                }
                log.warn("Crafty stop_server abgelehnt (" + res.message() + "), nutze direkten Server-Stopp.");
            }
        }
        mainRunner.accept(shutdownAction);
    }

    private void finishFailed(Operation op, String actor, String msg) {
        if (op != null) ops.finish(op, OpStatus.FAILED, msg);
        HistoryStore h = history;
        if (h != null) h.append(HistoryEntry.of("server-update", "FAILED", actor, msg));
    }

    private void recordHistory(String action, String result, String actor, String message,
                               String targetMc, List<ServerUpdateStore.PlannedPlugin> plugins) {
        HistoryStore h = history;
        if (h == null) return;
        List<HistoryEntry.Detail> details = new ArrayList<>();
        for (ServerUpdateStore.PlannedPlugin p : plugins) {
            details.add(new HistoryEntry.Detail(p.name(), p.fromVersion(), p.toVersion(), p.outcome() + ": " + p.detail()));
        }
        h.append(HistoryEntry.of(action, result, actor, message).withMcTarget(targetMc).withDetails(details));
    }
}
