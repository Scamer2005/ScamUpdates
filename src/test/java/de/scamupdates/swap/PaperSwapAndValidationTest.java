package de.scamupdates.swap;

import com.sun.net.httpserver.HttpServer;
import de.scamupdates.TestJars;
import de.scamupdates.config.CraftyConfig;
import de.scamupdates.utils.Hashing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PaperSwapAndValidationTest {

    @TempDir Path dir;

    /** Dummy-Kindprozess fuer echte PID-Warte- und Swap-Tests. */
    public static final class DummyServer {
        public static void main(String[] args) throws Exception {
            long sleepMs = args.length >= 1 ? Long.parseLong(args[0]) : 300L;
            if (args.length >= 2 && "CORRUPT_STAGED".equals(args[1]) && args.length >= 3) {
                Thread.sleep(250);
                Files.writeString(Path.of(args[2]), "tampered-after-precheck", StandardCharsets.UTF_8);
            } else {
                Thread.sleep(sleepMs);
            }
        }
    }

    @Test
    void paperJarValidatorAcceptsRealPaperAndRejectsPluginsHtmlWrongHashAndZipSlip() throws Exception {
        Path valid = TestJars.paperJar(dir.resolve("paper-26.3.jar"), "26.3", "server-bytes");
        String sha = Hashing.sha256(valid);
        PaperJarValidator.Info info = PaperJarValidator.validate(valid, sha);
        assertEquals("io.papermc.paperclip.Main", info.mainClass());
        assertEquals("26.3", PaperJarValidator.readVersionHint(valid));

        assertThrows(PaperJarValidator.ValidationException.class,
                () -> PaperJarValidator.validate(valid, "0".repeat(64)));

        Path plugin = TestJars.plugin(dir.resolve("SomePlugin.jar"), "SomePlugin", "1.0", "1.21", "x".repeat(2000));
        assertThrows(PaperJarValidator.ValidationException.class,
                () -> PaperJarValidator.validate(plugin, null));

        Path html = Files.writeString(dir.resolve("fake-paper.jar"), "<html><body>404</body></html>".repeat(60));
        assertThrows(PaperJarValidator.ValidationException.class,
                () -> PaperJarValidator.validate(html, null));

        Path zipSlip = dir.resolve("slip.jar");
        try (OutputStream os = Files.newOutputStream(zipSlip); ZipOutputStream zip = new ZipOutputStream(os)) {
            TestJars.put(zip, "META-INF/MANIFEST.MF", "Main-Class: io.papermc.paperclip.Main\n".getBytes(StandardCharsets.UTF_8));
            TestJars.put(zip, "io/papermc/paperclip/Main.class", new byte[1200]);
            TestJars.put(zip, "../../evil.sh", "rm".getBytes(StandardCharsets.UTF_8));
        }
        assertThrows(PaperJarValidator.ValidationException.class,
                () -> PaperJarValidator.validate(zipSlip, null));
    }

    @Test
    void runningJarLocatorResolvesExplicitScriptAndRootScanAndRejectsAmbiguousOrTraversal() throws Exception {
        Path root = Files.createDirectories(dir.resolve("srv"));
        Path paper = TestJars.paperJar(root.resolve("paper-1.21.11.jar"), "1.21.11", "v1");
        Path script = Files.writeString(root.resolve("start.sh"), "#!/bin/sh\njava -Xmx2G -jar paper-1.21.11.jar --nogui\n");

        RunningJarLocator.Resolution byConfig = RunningJarLocator.locate(root, "paper-1.21.11.jar", null, null);
        assertTrue(byConfig.found());
        assertEquals(RunningJarLocator.Source.CONFIGURED, byConfig.source());
        assertEquals(paper.normalize(), byConfig.jarPath().normalize());

        RunningJarLocator.Resolution byScript = RunningJarLocator.locate(root, "", script, null);
        assertTrue(byScript.found());
        assertEquals(RunningJarLocator.Source.START_SCRIPT, byScript.source());

        RunningJarLocator.Resolution traversal = RunningJarLocator.locate(root, "../outside.jar", null, null);
        assertFalse(traversal.found());

        TestJars.paperJar(root.resolve("paper-26.3.jar"), "26.3", "v2");
        RunningJarLocator.Resolution ambiguous = RunningJarLocator.locate(root, "", null, null);
        assertFalse(ambiguous.found(), "Mehrdeutige Root-JARs muessen abgelehnt werden");
        assertTrue(ambiguous.detail().contains("Mehrere"));
    }

    @Test
    void swapReadinessDetectsScriptAndCraftyAndAbortsWhenMissing() throws Exception {
        Path root = Files.createDirectories(dir.resolve("ready"));
        TestJars.paperJar(root.resolve("paper.jar"), "1.21.11", "cur");

        // Weder Script noch Crafty
        SwapLauncher.Readiness none = SwapLauncher.checkReadiness(root, false, false, false, null, "", "", null);
        assertFalse(none.ready());

        // Startskript erkannt
        Path sh = Files.writeString(root.resolve("start.sh"), "#!/bin/sh\njava -jar paper.jar\n");
        sh.toFile().setExecutable(true);
        SwapLauncher.Readiness scriptMode = SwapLauncher.checkReadiness(root, false, false, false, null, "", "", null);
        assertTrue(scriptMode.ready(), scriptMode.detail());
        assertEquals(SwapLauncher.LaunchMode.SCRIPT, scriptMode.mode());

        // Crafty-Modus aktiv & bereit
        CraftyConfig cc = new CraftyConfig(true, "https://crafty.example:8443", "/api/v2", "secret-token-1234", "srv-1",
                5000, true, null, false, true);
        SwapLauncher.Readiness craftyMode = SwapLauncher.checkReadiness(root, true, true, true, cc, "", "paper.jar", null);
        assertTrue(craftyMode.ready(), craftyMode.detail());
        assertEquals(SwapLauncher.LaunchMode.CRAFTY, craftyMode.mode());
    }

    @Test
    void helperJarExecutesInSeparateChildJvmWaitsForDummyPidSwapsPaperAndLaunchesStartScript() throws Exception {
        Path root = Files.createDirectories(dir.resolve("childjvm"));
        Path currentJar = TestJars.paperJar(root.resolve("paper.jar"), "1.21.4", "old-paper");
        Path stagedJar = TestJars.paperJar(root.resolve("plugins/ScamUpdates/tmp/paper-new.jar"), "26.3", "new-paper");
        Path backupJar = root.resolve("plugins/ScamUpdates/server-backups/op1/paper/paper.jar");
        Files.createDirectories(backupJar.getParent());
        Files.copy(currentJar, backupJar);
        String oldSha = Hashing.sha256(currentJar);
        String newSha = Hashing.sha256(stagedJar);

        Path marker = root.resolve("relaunch-marker.txt");
        Path startSh = Files.writeString(root.resolve("start.sh"),
                "#!/bin/sh\necho STARTED > \"" + marker.toAbsolutePath() + "\"\n");
        startSh.toFile().setExecutable(true);

        Path workDir = root.resolve("plugins/ScamUpdates/swap-helper/op1");
        Path resultFile = root.resolve("plugins/ScamUpdates/swap-result-op1.properties");
        Path logFile = root.resolve("plugins/ScamUpdates/logs/swap-op1.log");

        // Dummy-Kindprozess starten, auf den der Helfer ueber seine echte PID wartet
        Process dummy = new ProcessBuilder(
                SwapLauncher.currentJavaExecutable(),
                "-cp", System.getProperty("java.class.path"),
                DummyServer.class.getName(),
                "450").start();
        try {
            SwapLauncher.SwapPlan plan = new SwapLauncher.SwapPlan(
                    "op1", root, workDir, currentJar, stagedJar, backupJar, newSha, oldSha,
                    SwapLauncher.LaunchMode.SCRIPT, startSh, "", null, 15_000L, resultFile, logFile);
            SwapLauncher.LaunchOutcome prep = SwapLauncher.prepareFiles(plan);
            assertTrue(Files.isRegularFile(prep.helperJar()));

            // Manifest auf Dummy-PID umstellen
            Properties mf = new Properties();
            try (var r = Files.newBufferedReader(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.load(r); }
            mf.setProperty("targetPid", String.valueOf(dummy.pid()));
            try (var w = Files.newBufferedWriter(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.store(w, null); }

            Process helperProc = new ProcessBuilder(
                    SwapLauncher.currentJavaExecutable(),
                    "-Xmx64m",
                    "-jar", prep.helperJar().toAbsolutePath().toString(),
                    prep.manifestFile().toAbsolutePath().toString()
            ).directory(root.toFile()).start();

            boolean finished = helperProc.waitFor(20, TimeUnit.SECONDS);
            assertTrue(finished, "Swap-Helfer muss nach Dummy-Exit fertig werden");
            assertEquals(0, helperProc.exitValue());

            assertEquals(newSha, Hashing.sha256(currentJar), "currentJar muss auf neue Paper-JAR getauscht sein");
            assertTrue(Files.isRegularFile(marker), "Startskript muss nach dem Swap gestartet worden sein");
            SwapLauncher.SwapResult sr = SwapLauncher.readResult(resultFile).orElseThrow();
            assertEquals(PaperSwapHelper.ResultStatus.SWAPPED_RELAUNCHED, sr.status());
            assertEquals(newSha, sr.actualSha256());
        } finally {
            dummy.destroyForcibly();
        }
    }

    @Test
    void helperAbortsWithoutTouchingCurrentJarWhenPidWaitTimesOut() throws Exception {
        Path root = Files.createDirectories(dir.resolve("timeout"));
        Path currentJar = TestJars.paperJar(root.resolve("paper.jar"), "1.21.4", "old");
        Path stagedJar = TestJars.paperJar(root.resolve("plugins/ScamUpdates/tmp/new.jar"), "26.3", "new");
        Path backupJar = root.resolve("plugins/ScamUpdates/server-backups/op2/paper/paper.jar");
        Files.createDirectories(backupJar.getParent());
        Files.copy(currentJar, backupJar);
        String oldSha = Hashing.sha256(currentJar);
        String newSha = Hashing.sha256(stagedJar);
        Path startSh = Files.writeString(root.resolve("start.sh"), "#!/bin/sh\nexit 0\n");

        Process stubborn = new ProcessBuilder(
                SwapLauncher.currentJavaExecutable(),
                "-cp", System.getProperty("java.class.path"),
                DummyServer.class.getName(),
                "15000").start();
        try {
            Path workDir = root.resolve("plugins/ScamUpdates/swap-helper/op2");
            Path resultFile = root.resolve("plugins/ScamUpdates/swap-result-op2.properties");
            Path logFile = root.resolve("plugins/ScamUpdates/logs/swap-op2.log");
            SwapLauncher.LaunchOutcome prep = SwapLauncher.prepareFiles(new SwapLauncher.SwapPlan(
                    "op2", root, workDir, currentJar, stagedJar, backupJar, newSha, oldSha,
                    SwapLauncher.LaunchMode.SCRIPT, startSh, "", null, 1000L, resultFile, logFile));

            Properties mf = new Properties();
            try (var r = Files.newBufferedReader(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.load(r); }
            mf.setProperty("targetPid", String.valueOf(stubborn.pid()));
            mf.setProperty("waitTimeoutMs", "1000");
            try (var w = Files.newBufferedWriter(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.store(w, null); }

            PaperSwapHelper.Outcome out = PaperSwapHelper.execute(prep.manifestFile(), InputStreamNull.EMPTY);
            assertEquals(PaperSwapHelper.ResultStatus.TIMEOUT_WAIT_PID, out.status());
            assertEquals(oldSha, Hashing.sha256(currentJar), "Bei PID-Timeout darf currentJar nicht angefasst werden");
            assertEquals(PaperSwapHelper.ResultStatus.TIMEOUT_WAIT_PID, SwapLauncher.readResult(resultFile).orElseThrow().status());
        } finally {
            stubborn.destroyForcibly();
        }
    }

    @Test
    void helperAutomaticallyRollsBackCurrentJarWhenSwapVerificationFails() throws Exception {
        Path root = Files.createDirectories(dir.resolve("rollback"));
        Path currentJar = TestJars.paperJar(root.resolve("paper.jar"), "1.21.4", "old-good");
        Path stagedJar = TestJars.paperJar(root.resolve("plugins/ScamUpdates/tmp/new.jar"), "26.3", "new");
        Path backupJar = root.resolve("plugins/ScamUpdates/server-backups/op3/paper/paper.jar");
        Files.createDirectories(backupJar.getParent());
        Files.copy(currentJar, backupJar);
        String oldSha = Hashing.sha256(currentJar);
        String newSha = Hashing.sha256(stagedJar);
        Path startSh = Files.writeString(root.resolve("start.sh"), "#!/bin/sh\nexit 0\n");

        // Dummy ueberschreibt stagedJar waehrend des Wartens -> Precheck bestand, Copy danach schlaegt wegen Hash fehl -> Rollback!
        Process tamperer = new ProcessBuilder(
                SwapLauncher.currentJavaExecutable(),
                "-cp", System.getProperty("java.class.path"),
                DummyServer.class.getName(),
                "500", "CORRUPT_STAGED", stagedJar.toAbsolutePath().toString()).start();
        try {
            Path workDir = root.resolve("plugins/ScamUpdates/swap-helper/op3");
            Path resultFile = root.resolve("plugins/ScamUpdates/swap-result-op3.properties");
            Path logFile = root.resolve("plugins/ScamUpdates/logs/swap-op3.log");
            SwapLauncher.LaunchOutcome prep = SwapLauncher.prepareFiles(new SwapLauncher.SwapPlan(
                    "op3", root, workDir, currentJar, stagedJar, backupJar, newSha, oldSha,
                    SwapLauncher.LaunchMode.SCRIPT, startSh, "", null, 15000L, resultFile, logFile));

            Properties mf = new Properties();
            try (var r = Files.newBufferedReader(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.load(r); }
            mf.setProperty("targetPid", String.valueOf(tamperer.pid()));
            try (var w = Files.newBufferedWriter(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.store(w, null); }

            PaperSwapHelper.Outcome out = PaperSwapHelper.execute(prep.manifestFile(), InputStreamNull.EMPTY);
            assertEquals(PaperSwapHelper.ResultStatus.SWAP_FAILED_ROLLED_BACK, out.status());
            assertEquals(oldSha, Hashing.sha256(currentJar), "Vorherige Paper-JAR muss automatisch wiederhergestellt sein");
            SwapLauncher.SwapResult sr = SwapLauncher.readResult(resultFile).orElseThrow();
            assertEquals(PaperSwapHelper.ResultStatus.SWAP_FAILED_ROLLED_BACK, sr.status());
            assertTrue(sr.rolledBack());
        } finally {
            tamperer.destroyForcibly();
        }
    }

    @Test
    void helperCraftyRelaunchPostsStartServerAndNeverWritesTokenToDisk() throws Exception {
        String secretToken = "crafty-super-secret-token-xyz";
        AtomicInteger startCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/servers/srv-9/action/start_server", ex -> {
            startCalls.incrementAndGet();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            int code = ("Bearer " + secretToken).equals(auth) && "POST".equals(ex.getRequestMethod()) ? 200 : 401;
            byte[] body = (code == 200 ? "{\"status\":\"ok\"}" : "{\"status\":\"error\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path root = Files.createDirectories(dir.resolve("craftyrelaunch"));
            Path currentJar = TestJars.paperJar(root.resolve("paper.jar"), "1.21.4", "old");
            Path stagedJar = TestJars.paperJar(root.resolve("plugins/ScamUpdates/tmp/new.jar"), "26.3", "new");
            Path backupJar = root.resolve("plugins/ScamUpdates/server-backups/op4/paper/paper.jar");
            Files.createDirectories(backupJar.getParent());
            Files.copy(currentJar, backupJar);
            String oldSha = Hashing.sha256(currentJar);
            String newSha = Hashing.sha256(stagedJar);

            CraftyConfig cc = new CraftyConfig(true, "http://127.0.0.1:" + port, "/api/v2",
                    secretToken, "srv-9", 5000, true, null, true, true);
            Path workDir = root.resolve("plugins/ScamUpdates/swap-helper/op4");
            Path resultFile = root.resolve("plugins/ScamUpdates/swap-result-op4.properties");
            Path logFile = root.resolve("plugins/ScamUpdates/logs/swap-op4.log");

            SwapLauncher.LaunchOutcome prep = SwapLauncher.prepareFiles(new SwapLauncher.SwapPlan(
                    "op4", root, workDir, currentJar, stagedJar, backupJar, newSha, oldSha,
                    SwapLauncher.LaunchMode.CRAFTY, null, "", cc, 10000L, resultFile, logFile));

            Properties mf = new Properties();
            try (var r = Files.newBufferedReader(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.load(r); }
            mf.setProperty("testSkipProcessWait", "true");
            try (var w = Files.newBufferedWriter(prep.manifestFile(), StandardCharsets.UTF_8)) { mf.store(w, null); }

            String stdinData = "baseUrl=http://127.0.0.1:" + port + "\napiBasePath=/api/v2\nserverId=srv-9\napiToken="
                    + secretToken + "\nverifySsl=true\nallowHttp=true\ntimeoutMs=5000\n";
            PaperSwapHelper.Outcome out = PaperSwapHelper.execute(prep.manifestFile(),
                    new ByteArrayInputStream(stdinData.getBytes(StandardCharsets.UTF_8)));

            assertEquals(PaperSwapHelper.ResultStatus.SWAPPED_RELAUNCHED, out.status(), out.detail());
            assertEquals(1, startCalls.get());
            assertFalse(Files.readString(prep.manifestFile()).contains(secretToken));
            assertFalse(Files.readString(resultFile).contains(secretToken));
            assertFalse(Files.readString(logFile).contains(secretToken));
        } finally {
            server.stop(0);
        }
    }

    private static final class InputStreamNull {
        static final java.io.InputStream EMPTY = new ByteArrayInputStream(new byte[0]);
    }
}
