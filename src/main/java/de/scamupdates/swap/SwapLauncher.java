package de.scamupdates.swap;

import de.scamupdates.config.CraftyConfig;
import de.scamupdates.utils.AtomicFiles;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringWriter;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * Prueft Voraussetzungen fuer den externen Paper-JAR-Tausch, erzeugt eine isolierte
 * swap-helper.jar (ohne Abhaengigkeit zur Plugin-JAR) und startet den externen Helferprozess.
 * Crafty-Tokens werden ausschliesslich ueber stdin uebertragen, nie auf Festplatte oder in CLI-Argumenten.
 */
public final class SwapLauncher {

    public enum LaunchMode { SCRIPT, CRAFTY, NONE }

    public record Readiness(boolean ready, LaunchMode mode, Path startScript, String scriptArgs,
                            Path currentPaperJar, String detail) {}

    public record SwapPlan(String opId, Path serverRoot, Path workDir, Path currentJar, Path stagedJar,
                           Path backupJar, String expectedSha256, String backupSha256,
                           LaunchMode mode, Path startScript, String scriptArgs, CraftyConfig crafty,
                           long waitTimeoutMs, Path resultFile, Path logFile) {}

    public record LaunchOutcome(boolean launched, Path helperJar, Path manifestFile, Path resultFile, String detail) {}

    public record SwapResult(String opId, PaperSwapHelper.ResultStatus status, String expectedSha256,
                             String actualSha256, boolean rolledBack, String detail, long timestamp) {}

    private SwapLauncher() {}

    public static Readiness checkReadiness(Path serverRoot, boolean craftyEnabled, boolean craftyRestartEnabled,
                                           boolean craftyReady, CraftyConfig craftyCfg, String configuredScript,
                                           String configuredPaperJar, Path bukkitCodeSource) {
        if (serverRoot == null) {
            return new Readiness(false, LaunchMode.NONE, null, "", null, "Serververzeichnis nicht ermittelbar");
        }
        Path root = serverRoot.toAbsolutePath().normalize();
        LaunchMode mode;
        Path script = null;
        String scriptArgs = "";

        if (craftyEnabled) {
            if (!craftyRestartEnabled) {
                return new Readiness(false, LaunchMode.NONE, null, "", null,
                        "Crafty-Neustart ist in config.yml deaktiviert (crafty.restart.enabled: false)");
            }
            if (craftyCfg == null || !craftyCfg.missingSettings().isEmpty() || !craftyCfg.formatProblems().isEmpty()) {
                return new Readiness(false, LaunchMode.NONE, null, "", null,
                        "Crafty-Konfiguration ist unvollstaendig oder fehlerhaft");
            }
            if (!craftyReady) {
                return new Readiness(false, LaunchMode.NONE, null, "", null,
                        "Crafty Controller ist derzeit nicht verbunden/bereit");
            }
            mode = LaunchMode.CRAFTY;
        } else {
            ScriptResolution sr = locateStartScript(root, configuredScript);
            if (!sr.found()) {
                return new Readiness(false, LaunchMode.NONE, null, "", null, sr.detail());
            }
            mode = LaunchMode.SCRIPT;
            script = sr.script();
            scriptArgs = sr.args();
        }

        RunningJarLocator.Resolution jarRes = RunningJarLocator.locate(root, configuredPaperJar, script, bukkitCodeSource);
        if (!jarRes.found()) {
            return new Readiness(false, mode, script, scriptArgs, null, jarRes.detail());
        }
        String modeDesc = mode == LaunchMode.CRAFTY
                ? "Crafty Stop/Start + " + jarRes.detail()
                : "Startskript " + root.relativize(script) + " + " + jarRes.detail();
        return new Readiness(true, mode, script, scriptArgs, jarRes.jarPath(), modeDesc);
    }

    public record ScriptResolution(boolean found, Path script, String args, String detail) {}

    public static ScriptResolution locateStartScript(Path serverRoot, String configuredScript) {
        Path root = serverRoot.toAbsolutePath().normalize();
        // 1. Explizit in config.yml server-update.start-script
        if (configuredScript != null && !configuredScript.isBlank()) {
            ScriptResolution res = parseAndValidateScript(root, configuredScript, "server-update.start-script");
            if (!res.found()) return res;
            return res;
        }
        // 2. spigot.yml settings.restart-script
        Path spigotYml = root.resolve("spigot.yml");
        if (Files.isRegularFile(spigotYml)) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(spigotYml.toFile());
            String spigotScript = y.getString("settings.restart-script", "");
            if (spigotScript != null && !spigotScript.isBlank()) {
                ScriptResolution res = parseAndValidateScript(root, spigotScript, "spigot.yml");
                if (res.found()) return res;
            }
        }
        // 3. Bekannte Standardnamen passend zum Betriebssystem
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> candidates = win
                ? List.of("start.bat", "start.cmd", "run.bat", "run.cmd")
                : List.of("start.sh", "run.sh");
        List<Path> matches = new ArrayList<>();
        for (String name : candidates) {
            Path p = root.resolve(name).normalize();
            if (Files.isRegularFile(p)) matches.add(p);
        }
        if (matches.size() == 1) {
            return new ScriptResolution(true, matches.get(0), "", root.relativize(matches.get(0)).toString());
        }
        if (matches.size() > 1) {
            return new ScriptResolution(false, null, "",
                    "Mehrere Startskripte gefunden (" + matches.stream().map(m -> m.getFileName().toString()).toList()
                            + "). Bitte server-update.start-script eindeutig setzen.");
        }
        return new ScriptResolution(false, null, "",
                "Kein Startskript gefunden (weder server-update.start-script, spigot.yml noch start.sh/start.bat). "
                        + "Paper-JAR-Tausch wird ohne sicheren Neustartweg nicht ausgefuehrt.");
    }

    private static ScriptResolution parseAndValidateScript(Path root, String spec, String origin) {
        String[] parts = spec.trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) {
            return new ScriptResolution(false, null, "", origin + ": Startskript-Pfad ist leer");
        }
        Path p = RunningJarLocator.confineInsideRoot(root, parts[0]);
        if (p == null) {
            return new ScriptResolution(false, null, "", origin + ": Startskript verlaesst das Serververzeichnis (" + parts[0] + ")");
        }
        if (!Files.isRegularFile(p)) {
            return new ScriptResolution(false, null, "", origin + ": Startskript existiert nicht (" + parts[0] + ")");
        }
        StringBuilder args = new StringBuilder();
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].matches("[A-Za-z0-9._:=/-]+")) {
                return new ScriptResolution(false, null, "", origin + ": unsicheres Startskript-Argument abgelehnt");
            }
            if (args.length() > 0) args.append(' ');
            args.append(parts[i]);
        }
        return new ScriptResolution(true, p, args.toString(), root.relativize(p).toString());
    }

    /** Baut die isolierte swap-helper.jar und speichert das nicht-geheime Manifest. */
    public static LaunchOutcome prepareFiles(SwapPlan plan) throws IOException {
        Path root = plan.serverRoot().toAbsolutePath().normalize();
        Files.createDirectories(plan.workDir());
        Path helperJar = plan.workDir().resolve("swap-helper.jar");
        buildHelperJar(helperJar);

        Properties manifest = new Properties();
        manifest.setProperty("opId", plan.opId());
        manifest.setProperty("serverRoot", root.toString());
        manifest.setProperty("targetPid", String.valueOf(ProcessHandle.current().pid()));
        manifest.setProperty("currentJar", root.relativize(plan.currentJar().toAbsolutePath().normalize()).toString());
        manifest.setProperty("stagedJar", root.relativize(plan.stagedJar().toAbsolutePath().normalize()).toString());
        manifest.setProperty("backupJar", root.relativize(plan.backupJar().toAbsolutePath().normalize()).toString());
        manifest.setProperty("expectedSha256", plan.expectedSha256() == null ? "" : plan.expectedSha256());
        manifest.setProperty("backupSha256", plan.backupSha256() == null ? "" : plan.backupSha256());
        manifest.setProperty("waitTimeoutMs", String.valueOf(Math.max(5000L, plan.waitTimeoutMs())));
        manifest.setProperty("launchMode", plan.mode().name());
        if (plan.startScript() != null) {
            manifest.setProperty("startScript", root.relativize(plan.startScript().toAbsolutePath().normalize()).toString());
        }
        if (plan.scriptArgs() != null && !plan.scriptArgs().isBlank()) {
            manifest.setProperty("scriptArgs", plan.scriptArgs());
        }
        manifest.setProperty("resultFile", root.relativize(plan.resultFile().toAbsolutePath().normalize()).toString());
        manifest.setProperty("logFile", root.relativize(plan.logFile().toAbsolutePath().normalize()).toString());
        manifest.setProperty("craftyStdin", String.valueOf(plan.mode() == LaunchMode.CRAFTY && plan.crafty() != null));

        StringWriter sw = new StringWriter();
        manifest.store(sw, "ScamUpdates Paper Swap Manifest (keine Secrets)");
        Path manifestFile = plan.workDir().resolve("swap-manifest.properties");
        AtomicFiles.writeString(manifestFile, sw.toString());
        return new LaunchOutcome(false, helperJar, manifestFile, plan.resultFile(), "vorbereitet");
    }

    /** Startet den externen Java-17-Helferprozess mit derselben Java-Laufzeit. */
    public static LaunchOutcome launch(SwapPlan plan) throws IOException {
        LaunchOutcome prep = prepareFiles(plan);
        String javaBin = currentJavaExecutable();
        List<String> cmd = List.of(
                javaBin,
                "-Xmx64m",
                "-jar",
                prep.helperJar().toAbsolutePath().toString(),
                prep.manifestFile().toAbsolutePath().toString()
        );
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(plan.serverRoot().toFile());
        Path launcherLog = plan.logFile().resolveSibling("swap-launcher.log");
        Files.createDirectories(launcherLog.getParent());
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(launcherLog.toFile()));
        pb.redirectError(ProcessBuilder.Redirect.appendTo(launcherLog.toFile()));

        Process process = pb.start();
        try (OutputStream stdin = process.getOutputStream()) {
            if (plan.mode() == LaunchMode.CRAFTY && plan.crafty() != null) {
                Properties cp = new Properties();
                cp.setProperty("baseUrl", plan.crafty().baseUrl());
                cp.setProperty("apiBasePath", plan.crafty().apiBasePath());
                cp.setProperty("serverId", plan.crafty().serverId());
                cp.setProperty("apiToken", plan.crafty().apiToken());
                cp.setProperty("verifySsl", String.valueOf(plan.crafty().verifySsl()));
                cp.setProperty("allowHttp", String.valueOf(plan.crafty().allowHttp()));
                cp.setProperty("timeoutMs", String.valueOf(plan.crafty().timeoutMs()));
                if (plan.crafty().caFile() != null) {
                    cp.setProperty("caFile", plan.crafty().caFile().toAbsolutePath().toString());
                }
                StringWriter sw = new StringWriter();
                cp.store(sw, null);
                stdin.write(sw.toString().getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
        }
        // Kurze Plausibilitaetspruefung, ob der Helfer sauber hochlaeuft
        try {
            Thread.sleep(150);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!process.isAlive() && process.exitValue() != 0) {
            throw new IOException("Externer Swap-Helfer ist sofort mit Exit-Code " + process.exitValue() + " beendet worden");
        }
        return new LaunchOutcome(true, prep.helperJar(), prep.manifestFile(), prep.resultFile(),
                "Externer Swap-Helfer gestartet (PID " + process.pid() + ")");
    }

    public static Optional<SwapResult> readResult(Path resultFile) {
        if (resultFile == null || !Files.isRegularFile(resultFile)) return Optional.empty();
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(resultFile, StandardCharsets.UTF_8)) {
            p.load(r);
            PaperSwapHelper.ResultStatus status = PaperSwapHelper.ResultStatus.valueOf(p.getProperty("status", "PRECHECK_FAILED"));
            long ts;
            try { ts = Long.parseLong(p.getProperty("timestamp", "0")); } catch (NumberFormatException e) { ts = 0; }
            return Optional.of(new SwapResult(
                    p.getProperty("opId", ""),
                    status,
                    p.getProperty("expectedSha256", ""),
                    p.getProperty("actualSha256", ""),
                    Boolean.parseBoolean(p.getProperty("rolledBack", "false")),
                    p.getProperty("detail", ""),
                    ts));
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    static String currentJavaExecutable() {
        Optional<String> cmd = ProcessHandle.current().info().command();
        if (cmd.isPresent() && Files.isRegularFile(Path.of(cmd.get()))) {
            return cmd.get();
        }
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path bin = Path.of(System.getProperty("java.home", "."), "bin", win ? "java.exe" : "java");
        return Files.isRegularFile(bin) ? bin.toAbsolutePath().toString() : (win ? "java.exe" : "java");
    }

    static void buildHelperJar(Path targetJar) throws IOException {
        Set<String> classResources = collectHelperClassResources();
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        mf.getMainAttributes().put(Attributes.Name.MAIN_CLASS, PaperSwapHelper.class.getName());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos, mf)) {
            for (String res : classResources) {
                byte[] bytes;
                try (InputStream in = SwapLauncher.class.getClassLoader().getResourceAsStream(res)) {
                    if (in == null) throw new IOException("Helfer-Klasse fehlt im Classpath: " + res);
                    bytes = in.readAllBytes();
                }
                jos.putNextEntry(new JarEntry(res));
                jos.write(bytes);
                jos.closeEntry();
            }
        }
        Path tmp = targetJar.resolveSibling(targetJar.getFileName() + ".tmp");
        Files.write(tmp, baos.toByteArray());
        AtomicFiles.moveReplace(tmp, targetJar);
    }

    private static Set<String> collectHelperClassResources() {
        Set<String> resources = new LinkedHashSet<>();
        CodeSource cs = PaperSwapHelper.class.getProtectionDomain().getCodeSource();
        if (cs != null && cs.getLocation() != null) {
            try {
                Path loc = Path.of(cs.getLocation().toURI());
                if (Files.isDirectory(loc)) {
                    Path pkgDir = loc.resolve("de/scamupdates/swap");
                    if (Files.isDirectory(pkgDir)) {
                        try (Stream<Path> s = Files.list(pkgDir)) {
                            s.filter(p -> p.getFileName().toString().startsWith("PaperSwapHelper")
                                            && p.getFileName().toString().endsWith(".class"))
                                    .forEach(p -> resources.add("de/scamupdates/swap/" + p.getFileName()));
                        }
                    }
                } else if (Files.isRegularFile(loc)) {
                    try (JarFile jf = new JarFile(loc.toFile())) {
                        var en = jf.entries();
                        while (en.hasMoreElements()) {
                            String name = en.nextElement().getName();
                            if (name.startsWith("de/scamupdates/swap/PaperSwapHelper") && name.endsWith(".class")) {
                                resources.add(name);
                            }
                        }
                    }
                }
            } catch (URISyntaxException | IOException ignored) {
                // Fallback unten
            }
        }
        resources.add("de/scamupdates/swap/PaperSwapHelper.class");
        resources.add("de/scamupdates/swap/PaperSwapHelper$ResultStatus.class");
        resources.add("de/scamupdates/swap/PaperSwapHelper$Outcome.class");
        resources.add("de/scamupdates/swap/PaperSwapHelper$TrustAll.class");
        return resources;
    }
}
