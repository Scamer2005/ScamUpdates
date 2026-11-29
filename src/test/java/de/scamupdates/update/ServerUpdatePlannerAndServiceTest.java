package de.scamupdates.update;

import com.sun.net.httpserver.HttpServer;
import de.scamupdates.TestJars;
import de.scamupdates.backup.BackupManager;
import de.scamupdates.backup.ServerBackupManager;
import de.scamupdates.compat.CompatInfo;
import de.scamupdates.config.ConfigManager;
import de.scamupdates.history.HistoryEntry;
import de.scamupdates.history.HistoryStore;
import de.scamupdates.logging.ScamLog;
import de.scamupdates.match.MatchService;
import de.scamupdates.match.MatchStore;
import de.scamupdates.model.Channel;
import de.scamupdates.model.PluginInfo;
import de.scamupdates.model.ProjectRef;
import de.scamupdates.model.RemoteRelease;
import de.scamupdates.net.ConnectivityGuard;
import de.scamupdates.net.HttpService;
import de.scamupdates.net.InternetCheck;
import de.scamupdates.net.PaperDownloads;
import de.scamupdates.ops.OperationRegistry;
import de.scamupdates.security.OperationLock;
import de.scamupdates.sources.ReleaseQuery;
import de.scamupdates.sources.SourceRegistry;
import de.scamupdates.sources.UpdateSource;
import de.scamupdates.state.PluginState;
import de.scamupdates.state.StateManager;
import de.scamupdates.swap.SwapLauncher;
import de.scamupdates.utils.Hashing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ServerUpdatePlannerAndServiceTest {

    @TempDir Path dir;

    Path serverRoot, pluginsDir, updateDir, backupDir, serverBackupDir, dataDir;
    Path runningPaperJar, compatJar, currentJar, incompatJar, unknownJar, noReleaseJar, brokenJar;
    byte[] runningPaperBytes, targetPaperBytes;
    String runningPaperSha, targetPaperSha, compatV2Sha, brokenV2Sha;

    HttpServer httpServer;
    int port;
    ExecutorService io;

    final AtomicReference<InternetCheck.Report> probe = new AtomicReference<>(
            new InternetCheck.Report(InternetCheck.Verdict.CONNECTED, List.of()));
    final AtomicReference<String> serverMcVersion = new AtomicReference<>("1.21.11");
    final AtomicReference<Integer> serverBuild = new AtomicReference<>(10);
    final AtomicReference<String> advertisedPaperSha = new AtomicReference<>();
    final AtomicReference<byte[]> brokenPluginBody = new AtomicReference<>();
    final AtomicBoolean shutdownCalled = new AtomicBoolean(false);

    ScamLog log;
    ConfigManager config;
    StateManager state;
    OperationLock lock;
    BackupManager backups;
    ServerBackupManager serverBackups;
    TransactionStore transactions;
    ServerUpdateStore serverUpdateStore;
    HistoryStore history;
    SourceRegistry registry;
    MatchService matches;
    ServerUpdateService service;

    @BeforeEach
    void setUp() throws Exception {
        io = Executors.newFixedThreadPool(2);
        serverRoot = dir.resolve("server");
        pluginsDir = serverRoot.resolve("plugins");
        updateDir = pluginsDir.resolve("update");
        backupDir = pluginsDir.resolve("update-backup");
        dataDir = pluginsDir.resolve("ScamUpdates");
        serverBackupDir = dataDir.resolve("server-backups");
        Files.createDirectories(serverRoot);
        Files.createDirectories(pluginsDir);

        runningPaperJar = TestJars.paperJar(serverRoot.resolve("paper.jar"), "1.21.11", "old-paper-build-10");
        runningPaperBytes = Files.readAllBytes(runningPaperJar);
        runningPaperSha = Hashing.sha256(runningPaperJar);

        Path targetPaperFile = TestJars.paperJar(dir.resolve("remote/paper-26.3-12.jar"), "26.3", "new-paper-build-12");
        targetPaperBytes = Files.readAllBytes(targetPaperFile);
        targetPaperSha = Hashing.sha256(targetPaperFile);
        advertisedPaperSha.set(targetPaperSha);

        // Startskript anlegen (fuer SwapLauncher.checkReadiness)
        Path startScript = serverRoot.resolve("start.sh");
        Files.writeString(startScript, "#!/bin/sh\necho started\n", StandardCharsets.UTF_8);

        // Installierte Plugins anlegen
        compatJar = TestJars.plugin(pluginsDir.resolve("CompatPlugin.jar"), "CompatPlugin", "1.0", "compat-old");
        currentJar = TestJars.plugin(pluginsDir.resolve("CurrentPlugin.jar"), "CurrentPlugin", "2.0", "current-2.0");
        incompatJar = TestJars.plugin(pluginsDir.resolve("IncompatPlugin.jar"), "IncompatPlugin", "1.0", "incompat-1.0");
        unknownJar = TestJars.plugin(pluginsDir.resolve("UnknownPlugin.jar"), "UnknownPlugin", "1.0", "unknown-1.0");
        noReleaseJar = TestJars.plugin(pluginsDir.resolve("NoReleasePlugin.jar"), "NoReleasePlugin", "1.0", "norel-1.0");
        brokenJar = TestJars.plugin(pluginsDir.resolve("BrokenPlugin.jar"), "BrokenPlugin", "1.0", "broken-old");

        Path compatV2 = TestJars.plugin(dir.resolve("remote/CompatPlugin-2.0.jar"), "CompatPlugin", "2.0", "1.21", "compat-new");
        byte[] compatV2Bytes = Files.readAllBytes(compatV2);
        compatV2Sha = Hashing.sha256(compatV2);

        // Fehlerhaftes Remote-Plugin: gueltige Checksumme, aber falscher Plugin-Name -> JarValidator lehnt ab!
        Path wrongNameJar = TestJars.plugin(dir.resolve("remote/BrokenPlugin-2.0.jar"), "WrongPluginName", "2.0", "26.3", "bad");
        brokenPluginBody.set(Files.readAllBytes(wrongNameJar));
        brokenV2Sha = Hashing.sha256(wrongNameJar);

        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = httpServer.getAddress().getPort();

        httpServer.createContext("/paper", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body;
            int code = 200;
            if (path.equals("/paper")) {
                String json = """
                        {"versions":{"1.20":["1.20.4"],"1.21":["1.21.4","1.21.11"],"26":["26.2","26.3"]}}
                        """;
                body = json.getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/paper/versions/26.3/builds")) {
                String json = """
                        [
                          {"id":13,"channel":"EXPERIMENTAL","downloads":{"server:default":{"name":"paper-26.3-13.jar","url":"http://127.0.0.1:%d/files/paper-26.3-12.jar","checksums":{"sha256":"%s"},"size":%d}}},
                          {"id":12,"channel":"STABLE","downloads":{"server:default":{"name":"paper-26.3-12.jar","url":"http://127.0.0.1:%d/files/paper-26.3-12.jar","checksums":{"sha256":"%s"},"size":%d}}}
                        ]
                        """.formatted(port, advertisedPaperSha.get(), targetPaperBytes.length,
                        port, advertisedPaperSha.get(), targetPaperBytes.length);
                body = json.getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/paper/versions/1.21.11/builds")) {
                String json = """
                        [{"id":10,"channel":"STABLE","downloads":{"server:default":{"name":"paper.jar","url":"http://127.0.0.1:%d/files/paper-26.3-12.jar","checksums":{"sha256":"%s"},"size":%d}}}]
                        """.formatted(port, runningPaperSha, runningPaperBytes.length);
                body = json.getBytes(StandardCharsets.UTF_8);
            } else if (path.equals("/paper/versions/1.20.4/builds")) {
                String json = """
                        [{"id":5,"channel":"STABLE","downloads":{"server:default":{"name":"paper-1.20.4-5.jar","url":"http://127.0.0.1:%d/files/paper-26.3-12.jar","checksums":{"sha256":"%s"},"size":%d}}}]
                        """.formatted(port, advertisedPaperSha.get(), targetPaperBytes.length);
                body = json.getBytes(StandardCharsets.UTF_8);
            } else {
                code = 404;
                body = "not found".getBytes(StandardCharsets.UTF_8);
            }
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        httpServer.createContext("/files/paper-26.3-12.jar", ex -> {
            ex.sendResponseHeaders(200, targetPaperBytes.length);
            ex.getResponseBody().write(targetPaperBytes);
            ex.close();
        });
        httpServer.createContext("/files/CompatPlugin.jar", ex -> {
            ex.sendResponseHeaders(200, compatV2Bytes.length);
            ex.getResponseBody().write(compatV2Bytes);
            ex.close();
        });
        httpServer.createContext("/files/UnknownPlugin.jar", ex -> {
            ex.sendResponseHeaders(200, targetPaperBytes.length);
            ex.getResponseBody().write(targetPaperBytes);
            ex.close();
        });
        httpServer.createContext("/files/BrokenPlugin.jar", ex -> {
            byte[] b = brokenPluginBody.get();
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        httpServer.start();

        log = new ScamLog(Logger.getLogger("ServerUpdateTest"), null);
        String defaults = new String(getClass().getResourceAsStream("/config.yml").readAllBytes(), StandardCharsets.UTF_8);
        String userYaml = """
                config-version: 3
                compat:
                  tested-versions: ["1.20.4", "1.21.4", "1.21.11", "26.3"]
                crafty:
                  enabled: false
                downloads:
                  allow-http: true
                  all-or-nothing: false
                http:
                  request-delay-ms: 0
                server-update:
                  enabled: true
                  paper-jar: "paper.jar"
                  start-script: "start.sh"
                  allow-downgrade: false
                  swap-wait-seconds: 10
                plugins:
                  CompatPlugin:
                    source: modrinth
                    project-id: "compat"
                  CurrentPlugin:
                    source: modrinth
                    project-id: "current"
                  IncompatPlugin:
                    source: modrinth
                    project-id: "incompat"
                  UnknownPlugin:
                    source: direct
                    download-url: "http://127.0.0.1:%d/files/UnknownPlugin.jar"
                    version: "2.0"
                  NoReleasePlugin:
                    source: modrinth
                    project-id: "norel"
                  BrokenPlugin:
                    source: modrinth
                    project-id: "broken"
                  ExcludedPlugin:
                    enabled: false
                """.formatted(port);
        config = new ConfigManager(null, log);
        var loadRes = config.loadFromString(userYaml, defaults);
        assertTrue(loadRes.ok(), loadRes.problems().toString());

        state = new StateManager();
        state.set(PluginState.ACTIVE, List.of("OK"));
        ConnectivityGuard guard = new ConnectivityGuard(state, probe::get, log);

        backups = new BackupManager(backupDir, log);
        serverBackups = new ServerBackupManager(serverBackupDir, log);
        transactions = new TransactionStore(dataDir.resolve("transactions.yml"), log);
        serverUpdateStore = new ServerUpdateStore(dataDir.resolve("server-update.yml"), log);
        history = new HistoryStore(dataDir.resolve("history.jsonl"), log, () -> 30, () -> 100);
        lock = new OperationLock();

        HttpService http = new HttpService("Test", Duration.ofSeconds(5), 0, true, log);
        PaperDownloads paper = new PaperDownloads(http, "http://127.0.0.1:" + port + "/paper");
        registry = new SourceRegistry(http, config);
        registry.register(new MockCompatSource(port, compatV2Sha, brokenV2Sha));
        matches = new MatchService(config, registry, new MatchStore(dataDir.resolve("matches.yml"), log), log);
        OperationRegistry ops = new OperationRegistry(dataDir.resolve("operations.yml"), log);

        service = new ServerUpdateService(state, config, log, http, paper, registry, matches, transactions,
                new Stager(updateDir, backups), backups, serverBackups, serverUpdateStore,
                lock, ops, io, serverRoot, pluginsDir, updateDir, dataDir, null);
        service.setConnectivity(guard);
        service.setHistory(history);
        service.setMcVersion(serverMcVersion::get);
        service.setPaperBuild(serverBuild::get);
        service.setMainRunner(Runnable::run);
        service.setShutdownAction(() -> shutdownCalled.set(true));
        service.setPluginCollector(() -> List.of(
                new PluginInfo("CompatPlugin", "1.0", List.of(), null, null, null, compatJar),
                new PluginInfo("CurrentPlugin", "2.0", List.of(), null, null, null, currentJar),
                new PluginInfo("IncompatPlugin", "1.0", List.of(), null, null, null, incompatJar),
                new PluginInfo("UnknownPlugin", "1.0", List.of(), null, null, null, unknownJar),
                new PluginInfo("NoReleasePlugin", "1.0", List.of(), null, null, null, noReleaseJar)
        ));
    }

    @AfterEach
    void tearDown() {
        ProcessHandle.current().descendants()
                .filter(ph -> ph.info().commandLine().map(c -> c.contains("swap-helper")).orElse(false))
                .forEach(ProcessHandle::destroyForcibly);
        if (httpServer != null) httpServer.stop(0);
        if (io != null) io.shutdownNow();
    }

    @Test
    void targetVersionEvaluationDistinguishesUpgradeDowngradeIntraAndUnsupportedFutureFamilies() {
        List<String> tested = List.of("1.20.4", "1.21.4", "1.21.11", "26.3");

        var upgrade = ServerUpdatePlanner.evaluateTargetVersion("1.21.11", "26.3", tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.UPGRADE, upgrade.relation());
        assertTrue(upgrade.supported());
        assertFalse(upgrade.downgrade());

        var downgrade = ServerUpdatePlanner.evaluateTargetVersion("1.21.11", "1.20.4", tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.DOWNGRADE, downgrade.relation());
        assertTrue(downgrade.supported());
        assertTrue(downgrade.downgrade());

        var same = ServerUpdatePlanner.evaluateTargetVersion("1.21.11", "1.21.11", tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.INTRA_VERSION_UPDATE, same.relation());

        // Unbekannte zukuenftige Versionsfamilien duerfen NIEMALS automatisch als unterstuetzt gelten
        var future27 = ServerUpdatePlanner.evaluateTargetVersion("26.3", "27.0", tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.UNSUPPORTED_VERSION, future27.relation());
        assertFalse(future27.supported());
        assertEquals(CompatInfo.Status.UNSUPPORTED_NEWER, future27.compat().status());

        var future122 = ServerUpdatePlanner.evaluateTargetVersion("1.21.11", "1.22", tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.UNSUPPORTED_VERSION, future122.relation());
        assertFalse(future122.supported());

        // Build-Klassifikation innerhalb gleicher MC-Version
        PaperDownloads.Build newerB = new PaperDownloads.Build(20, "STABLE", "p.jar", "u", "h", 10);
        PaperDownloads.Build sameB = new PaperDownloads.Build(10, "STABLE", "p.jar", "u", "h", 10);
        PaperDownloads.Build olderB = new PaperDownloads.Build(5, "STABLE", "p.jar", "u", "h", 10);
        CompatInfo okCompat = CompatInfo.evaluate("1.21.11", null, tested);
        assertEquals(ServerUpdatePlanner.VersionRelation.INTRA_VERSION_UPDATE,
                ServerUpdatePlanner.classifyBuildTransition("1.21.11", 10, "1.21.11", newerB, okCompat));
        assertEquals(ServerUpdatePlanner.VersionRelation.SAME_BUILD,
                ServerUpdatePlanner.classifyBuildTransition("1.21.11", 10, "1.21.11", sameB, okCompat));
        assertEquals(ServerUpdatePlanner.VersionRelation.DOWNGRADE,
                ServerUpdatePlanner.classifyBuildTransition("1.21.11", 10, "1.21.11", olderB, okCompat));
    }

    @Test
    void plannerRejectsExperimentalBuildsAndDisallowedDowngradesAndFlagsUnknownPluginCompat() {
        var discovery = service.discoverTargets().join();
        assertEquals("1.21.11", discovery.currentMc());
        assertEquals("26.3", discovery.status().newestMinecraft());
        assertTrue(discovery.status().newerMinecraftAvailable());

        // 1. Experimental build direkt angefragt -> Blocker
        var expPlan = service.plan("26.3", 13).join();
        assertTrue(expPlan.hasBlockers());
        assertTrue(expPlan.blockers().stream().anyMatch(b -> b.contains("STABLE")));

        // 2. Downgrade bei allow-downgrade: false -> Blocker
        var dgPlan = service.plan("1.20.4", null).join();
        assertEquals(ServerUpdatePlanner.VersionRelation.DOWNGRADE, dgPlan.relation());
        assertTrue(dgPlan.hasBlockers());

        // 3. Regulaerer Upgrade-Plan 1.21.11 -> 26.3 #12
        var plan = service.plan("26.3", null).join();
        assertFalse(plan.hasBlockers(), plan.blockers().toString());
        assertEquals(12, plan.targetBuild().id());
        assertTrue(plan.swapNeeded());
        assertTrue(plan.requiresExplicitRiskConfirm());

        assertEquals(1, plan.count(ServerUpdatePlanner.PluginCompat.COMPATIBLE_UPDATE));
        assertEquals(1, plan.count(ServerUpdatePlanner.PluginCompat.COMPATIBLE_CURRENT));
        assertEquals(1, plan.count(ServerUpdatePlanner.PluginCompat.KNOWN_INCOMPATIBLE));
        assertEquals(1, plan.count(ServerUpdatePlanner.PluginCompat.UNKNOWN_COMPATIBILITY));
        assertEquals(1, plan.count(ServerUpdatePlanner.PluginCompat.NO_MATCHING_RELEASE));

        var compatEntry = plan.plugins().stream().filter(p -> p.plugin().name().equals("CompatPlugin")).findFirst().orElseThrow();
        assertTrue(compatEntry.selectedByDefault());

        var unknownEntry = plan.plugins().stream().filter(p -> p.plugin().name().equals("UnknownPlugin")).findFirst().orElseThrow();
        assertFalse(unknownEntry.selectedByDefault());
        assertFalse(plan.warnings().isEmpty());
    }

    @Test
    void executeCreatesSnapshotStagesPluginsRejectsTamperedPaperAndTriggersControlledSwap() throws Exception {
        // 1. Manipulierte Paper-SHA-256 -> Abbruch vor Backup-Ueberschreibung bzw. ohne Swap-Launch
        advertisedPaperSha.set("0".repeat(64));
        var badPlan = service.plan("26.3", null).join();
        assertThrows(CompletionException.class, () -> service.execute(badPlan, null, "Admin", s -> {}).join());
        assertFalse(shutdownCalled.get());
        assertTrue(serverUpdateStore.current().isPresent());
        assertEquals(ServerUpdateStore.State.BACKED_UP, serverUpdateStore.current().get().state());
        assertArrayEquals(runningPaperBytes, Files.readAllBytes(runningPaperJar));

        // Snapshot loeschen, damit sauber fuer gueltigen Lauf
        for (var s : serverBackups.list()) serverBackups.delete(s.opId());
        advertisedPaperSha.set(targetPaperSha);

        // 2. Gueltiges kombiniertes Serverupdate (1.21.11 #10 -> 26.3 #12 + CompatPlugin 2.0)
        var plan = service.plan("26.3", null).join();
        var outcome = service.execute(plan, Set.of("CompatPlugin"), "Admin", s -> {}).join();

        assertTrue(outcome.ok(), outcome.details().toString());
        assertTrue(outcome.swapTriggered());
        assertTrue(outcome.restartNeeded());
        assertTrue(shutdownCalled.get());

        // Vollstaendiges Server-Backup wurde erstellt und ist integre
        var snap = serverBackups.get(outcome.backupId()).orElseThrow();
        assertTrue(serverBackups.verify(snap).ok());
        assertEquals(runningPaperSha, snap.paperSha256());

        // Plugin vorgemerkt, laufendes Plugin & laufende Paper-JAR unveraendert
        assertTrue(Files.isRegularFile(updateDir.resolve("CompatPlugin.jar")));
        assertEquals(compatV2Sha, Hashing.sha256(updateDir.resolve("CompatPlugin.jar")));
        assertEquals("1.0", backups.get("CompatPlugin").orElseThrow().version());
        assertTrue(transactions.get("CompatPlugin").isPresent());
        assertArrayEquals(runningPaperBytes, Files.readAllBytes(runningPaperJar));

        // Server-Transaktion im Zustand SWAPPING, Helper + Manifest erzeugt
        var tx = serverUpdateStore.current().orElseThrow();
        assertEquals(ServerUpdateStore.State.SWAPPING, tx.state());
        assertEquals("26.3", tx.targetMc());
        assertTrue(Files.isRegularFile(dataDir.resolve("swap-helper").resolve(outcome.opId()).resolve("swap-helper.jar")));

        // Protokoll wurde geschrieben
        List<HistoryEntry> hist = history.list(HistoryStore.Sort.NEWEST);
        assertTrue(hist.stream().anyMatch(e -> "server-update".equals(e.action()) && "OK".equals(e.result())));
    }

    @Test
    void pluginErrorInCombinedUpdateSkipsGracefullyWhenOptionalAndAbortsWhenAllOrNothing() throws Exception {
        service.setPluginCollector(() -> List.of(
                new PluginInfo("CompatPlugin", "1.0", List.of(), null, null, null, compatJar),
                new PluginInfo("BrokenPlugin", "1.0", List.of(), null, null, null, brokenJar)
        ));
        var plan = service.plan("26.3", null).join();

        // all-or-nothing: false -> CompatPlugin wird vorgemerkt, BrokenPlugin dokumentiert uebersprungen
        var okOutcome = service.execute(plan, Set.of("CompatPlugin", "BrokenPlugin"), "Admin", s -> {}).join();
        assertTrue(okOutcome.ok());
        assertTrue(transactions.get("CompatPlugin").isPresent());
        assertTrue(transactions.get("BrokenPlugin").isEmpty());
        var tx = serverUpdateStore.current().orElseThrow();
        assertTrue(tx.plugins().stream().anyMatch(p -> p.name().equals("BrokenPlugin") && "SKIPPED_ERROR".equals(p.outcome())));

        // Aufraeumen & all-or-nothing: true -> Abbruch fuer gesamten Vorgang ohne Swap
        transactions.remove("CompatPlugin");
        Files.deleteIfExists(updateDir.resolve("CompatPlugin.jar"));
        shutdownCalled.set(false);
        assertTrue(config.updateSetting("downloads.all-or-nothing", true).ok());

        var plan2 = service.plan("26.3", null).join();
        assertThrows(CompletionException.class,
                () -> service.execute(plan2, Set.of("CompatPlugin", "BrokenPlugin"), "Admin", s -> {}).join());
        assertFalse(shutdownCalled.get());
    }

    @Test
    void sameBuildPluginOnlyAndSnapshotRestoreAndGuardsWork() throws Exception {
        // 1. Gleiche MC & gleicher Paper-Build -> swapNeeded == false, kein Swap-Helfer noetig
        serverBuild.set(10);
        service.setPluginCollector(() -> List.of(
                new PluginInfo("CompatPlugin", "1.0", List.of(), null, null, null, compatJar)
        ));
        // Mock fuer 1.21.11 muss kompatibles Update liefern
        var sameBuildPlan = service.plan("1.21.11", null).join();
        assertFalse(sameBuildPlan.swapNeeded());
        assertEquals(ServerUpdatePlanner.VersionRelation.SAME_BUILD, sameBuildPlan.relation());

        var noSwapOutcome = service.execute(sameBuildPlan, Set.of("CompatPlugin"), "Admin", s -> {}).join();
        assertTrue(noSwapOutcome.ok());
        assertFalse(noSwapOutcome.swapTriggered());
        assertTrue(noSwapOutcome.restartNeeded());
        assertFalse(shutdownCalled.get());

        // 2. Plugins-only Snapshot-Restore: installierte Plugin-JAR modifizieren/loeschen und Snapshot wiederherstellen
        transactions.remove("CompatPlugin");
        Files.deleteIfExists(updateDir.resolve("CompatPlugin.jar"));
        Files.deleteIfExists(compatJar); // fehlt jetzt in plugins/

        var restorePlugins = service.restoreSnapshot(noSwapOutcome.backupId(), false, null, "Admin").join();
        assertTrue(restorePlugins.ok());
        assertFalse(restorePlugins.swapTriggered());
        assertEquals(1, restorePlugins.pluginsRestored());
        assertTrue(Files.isRegularFile(compatJar));

        // 3. OperationLock blockiert parallele Ausfuehrung
        try (var ignored = lock.tryAcquire("other").orElseThrow()) {
            CompletionException busy = assertThrows(CompletionException.class,
                    () -> service.execute(sameBuildPlan, Set.of("CompatPlugin"), "Admin", s -> {}).join());
            assertInstanceOf(UpdateService.BusyException.class, busy.getCause());
        }

        // 4. Offline-Zustand blockiert discoverTargets & plan sauber
        probe.set(new InternetCheck.Report(InternetCheck.Verdict.NO_INTERNET, List.of()));
        state.set(PluginState.ACTIVE_OFFLINE, List.of("offline"));
        CompletionException off = assertThrows(CompletionException.class, () -> service.discoverTargets().join());
        assertInstanceOf(StateManager.OfflineException.class, off.getCause());
    }

    private static final class MockCompatSource implements UpdateSource {
        private final int port;
        private final String compatSha;
        private final String brokenSha;

        private MockCompatSource(int port, String compatSha, String brokenSha) {
            this.port = port;
            this.compatSha = compatSha;
            this.brokenSha = brokenSha;
        }

        @Override public String id() { return "modrinth"; }
        @Override public String displayName() { return "Mock"; }
        @Override public boolean supportsSearch() { return false; }
        @Override public List<ProjectRef> search(PluginInfo plugin) { return List.of(); }

        @Override
        public Optional<RemoteRelease> latest(ProjectRef project, ReleaseQuery q) throws IOException {
            return switch (project.projectId()) {
                case "compat" -> Optional.of(new RemoteRelease(
                        "2.0", Channel.STABLE,
                        "http://127.0.0.1:" + port + "/files/CompatPlugin.jar",
                        "CompatPlugin-2.0.jar",
                        Map.of("SHA-256", compatSha), -1,
                        List.of("1.21.11", "26.3"), false));
                case "current" -> Optional.of(new RemoteRelease(
                        "2.0", Channel.STABLE,
                        "http://127.0.0.1:" + port + "/files/CompatPlugin.jar",
                        "CurrentPlugin-2.0.jar",
                        Map.of(), -1,
                        List.of("26.3"), false));
                case "incompat" -> {
                    if (q.requireMcMatch()) yield Optional.empty();
                    yield Optional.of(new RemoteRelease(
                            "1.5", Channel.STABLE,
                            "http://127.0.0.1:" + port + "/files/CompatPlugin.jar",
                            "IncompatPlugin-1.5.jar",
                            Map.of(), -1,
                            List.of("1.21.4"), false));
                }
                case "norel" -> Optional.empty();
                case "broken" -> Optional.of(new RemoteRelease(
                        "2.0", Channel.STABLE,
                        "http://127.0.0.1:" + port + "/files/BrokenPlugin.jar",
                        "BrokenPlugin-2.0.jar",
                        Map.of("SHA-256", brokenSha), -1,
                        List.of("26.3"), false));
                default -> Optional.empty();
            };
        }
    }
}
