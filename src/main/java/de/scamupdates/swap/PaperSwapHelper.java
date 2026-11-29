package de.scamupdates.swap;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Eigenstaendiger externer Java-17-Helfer fuer den Paper-JAR-Austausch nach vollstaendigem Server-Exit.
 * Verwendet ausschliesslich JDK-Standardbibliotheken (keine Bukkit-/Plugin-Abhaengigkeiten), damit die
 * Plugin-JAR nie blockiert wird und Plattformunterschiede (Windows/Linux) sauber abgedeckt sind.
 */
public final class PaperSwapHelper {

    public enum ResultStatus {
        SWAPPED_RELAUNCHED,
        SWAPPED_NO_RELAUNCH,
        SWAPPED_RELAUNCH_FAILED,
        SWAP_FAILED_ROLLED_BACK,
        SWAP_FAILED_CRITICAL,
        PRECHECK_FAILED,
        TIMEOUT_WAIT_PID
    }

    public record Outcome(ResultStatus status, int exitCode, String detail) {}

    private PaperSwapHelper() {}

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("Verwendung: PaperSwapHelper <manifest-file>");
            System.exit(2);
        }
        Outcome out = execute(Path.of(args[0]), System.in);
        if (out.exitCode() != 0) {
            System.err.println("[PaperSwapHelper] " + out.status() + ": " + out.detail());
        }
        System.exit(out.exitCode());
    }

    /** Fuehrt Manifest-Pruefung, PID-Warten, atomaren Swap, ggf. Rollback und Server-Neustart aus. */
    public static Outcome execute(Path manifestFile, InputStream stdin) {
        Properties craftyProps = new Properties();
        Properties manifest = new Properties();
        try {
            if (manifestFile == null || !Files.isRegularFile(manifestFile)) {
                return new Outcome(ResultStatus.PRECHECK_FAILED, 2, "Swap-Manifest fehlt");
            }
            try (Reader r = Files.newBufferedReader(manifestFile, StandardCharsets.UTF_8)) {
                manifest.load(r);
            }
            if (Boolean.parseBoolean(manifest.getProperty("craftyStdin", "false")) && stdin != null) {
                byte[] raw = stdin.readNBytes(32768);
                if (raw.length > 0) {
                    craftyProps.load(new java.io.StringReader(new String(raw, StandardCharsets.UTF_8)));
                    Arrays.fill(raw, (byte) 0);
                }
            }
        } catch (IOException e) {
            return new Outcome(ResultStatus.PRECHECK_FAILED, 2, "Manifest konnte nicht gelesen werden: " + e.getMessage());
        }

        String opId = manifest.getProperty("opId", "unknown");
        Path serverRoot = Path.of(manifest.getProperty("serverRoot", ".")).toAbsolutePath().normalize();
        Path currentJar = resolveInside(serverRoot, manifest.getProperty("currentJar", ""));
        Path stagedJar = resolveInside(serverRoot, manifest.getProperty("stagedJar", ""));
        Path backupJar = resolveInside(serverRoot, manifest.getProperty("backupJar", ""));
        Path resultFile = resolveInside(serverRoot, manifest.getProperty("resultFile", ""));
        Path logFile = resolveInside(serverRoot, manifest.getProperty("logFile", ""));
        String expectedSha = manifest.getProperty("expectedSha256", "").trim();
        String expectedBackupSha = manifest.getProperty("backupSha256", "").trim();
        long targetPid = parseLong(manifest.getProperty("targetPid", "-1"), -1);
        long waitTimeoutMs = parseLong(manifest.getProperty("waitTimeoutMs", "120000"), 120000);
        String launchMode = manifest.getProperty("launchMode", "").trim().toUpperCase(Locale.ROOT);
        Path startScript = resolveInside(serverRoot, manifest.getProperty("startScript", ""));
        boolean dryRunNoSpawn = Boolean.parseBoolean(manifest.getProperty("testSkipProcessWait", "false"));

        if (currentJar == null || stagedJar == null || backupJar == null || resultFile == null) {
            return new Outcome(ResultStatus.PRECHECK_FAILED, 3, "Unsichere oder fehlende Pfadangabe im Swap-Manifest");
        }
        if ("SCRIPT".equals(launchMode) && (startScript == null || !Files.isRegularFile(startScript))) {
            writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, "", false, "Startskript fehlt oder liegt ausserhalb des Serververzeichnisses");
            return new Outcome(ResultStatus.PRECHECK_FAILED, 3, "Startskript ungueltig");
        }

        log(logFile, "Starte Paper-Swap fuer Vorgang " + opId + " (PID=" + targetPid + ", Modus=" + launchMode + ")");

        // 1. Staged JAR & Backup vor dem Warten verifizieren
        try {
            if (!isValidPaperJar(stagedJar)) {
                String msg = "Vorbereitete Paper-JAR ist ungueltig oder beschaedigt";
                writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, "", false, msg);
                log(logFile, "FEHLER: " + msg);
                return new Outcome(ResultStatus.PRECHECK_FAILED, 4, msg);
            }
            String stagedSha = sha256(stagedJar);
            if (!expectedSha.isEmpty() && !stagedSha.equalsIgnoreCase(expectedSha)) {
                String msg = "SHA-256 der vorbereiteten Paper-JAR weicht ab";
                writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, stagedSha, false, msg);
                log(logFile, "FEHLER: " + msg);
                return new Outcome(ResultStatus.PRECHECK_FAILED, 4, msg);
            }
            if (!Files.isRegularFile(backupJar)) {
                String msg = "Backup der vorherigen Paper-JAR fehlt";
                writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, "", false, msg);
                log(logFile, "FEHLER: " + msg);
                return new Outcome(ResultStatus.PRECHECK_FAILED, 4, msg);
            }
            if (!expectedBackupSha.isEmpty() && !sha256(backupJar).equalsIgnoreCase(expectedBackupSha)) {
                String msg = "Backup der vorherigen Paper-JAR hat falsche Pruefsumme";
                writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, "", false, msg);
                log(logFile, "FEHLER: " + msg);
                return new Outcome(ResultStatus.PRECHECK_FAILED, 4, msg);
            }
        } catch (IOException e) {
            String msg = "Vorpruefung fehlgeschlagen: " + e.getMessage();
            writeResult(resultFile, opId, ResultStatus.PRECHECK_FAILED, expectedSha, "", false, msg);
            log(logFile, "FEHLER: " + msg);
            return new Outcome(ResultStatus.PRECHECK_FAILED, 4, msg);
        }

        // 2. Auf vollstaendiges Beenden des Minecraft-Serverprozesses warten
        if (!dryRunNoSpawn && targetPid > 0) {
            boolean exited = waitForPidExit(targetPid, waitTimeoutMs);
            if (!exited) {
                String msg = "Server-Prozess (PID " + targetPid + ") wurde innerhalb von " + (waitTimeoutMs / 1000) + "s nicht beendet";
                writeResult(resultFile, opId, ResultStatus.TIMEOUT_WAIT_PID, expectedSha, "", false, msg);
                log(logFile, "ABBRUCH: " + msg);
                return new Outcome(ResultStatus.TIMEOUT_WAIT_PID, 5, msg);
            }
            sleepQuietly(350);
        }

        // 3. Atomarer Austausch mit direkter Ruecksicherungs-Wache
        Path guardCopy = currentJar.resolveSibling(currentJar.getFileName() + ".pre-swap-" + opId);
        Path tempNew = currentJar.resolveSibling(currentJar.getFileName() + ".new-" + opId);
        try {
            if (Files.isRegularFile(currentJar)) {
                Files.copy(currentJar, guardCopy, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.copy(stagedJar, tempNew, StandardCopyOption.REPLACE_EXISTING);
            if (!expectedSha.isEmpty() && !sha256(tempNew).equalsIgnoreCase(expectedSha)) {
                throw new IOException("Kopierte Zieldatei stimmt nicht mit expectedSha256 ueberein");
            }
            moveWithRetries(tempNew, currentJar);
            String finalSha = sha256(currentJar);
            if (!expectedSha.isEmpty() && !finalSha.equalsIgnoreCase(expectedSha)) {
                throw new IOException("Nach dem Verschieben stimmt SHA-256 von currentJar nicht ueberein");
            }
            deleteQuietly(guardCopy);
            deleteQuietly(stagedJar);
            log(logFile, "Paper-JAR erfolgreich getauscht -> SHA-256=" + finalSha);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(tempNew);
            log(logFile, "Swap fehlgeschlagen (" + e.getMessage() + "), starte Ruecksicherung ...");
            boolean restored = rollbackJar(guardCopy, backupJar, currentJar, expectedBackupSha, logFile);
            deleteQuietly(guardCopy);
            if (restored) {
                String msg = "Swap fehlgeschlagen, vorherige Paper-JAR wurde wiederhergestellt: " + e.getMessage();
                writeResult(resultFile, opId, ResultStatus.SWAP_FAILED_ROLLED_BACK, expectedSha, "", true, msg);
                return new Outcome(ResultStatus.SWAP_FAILED_ROLLED_BACK, 6, msg);
            }
            String msg = "KRITISCH: Swap und Ruecksicherung fehlgeschlagen: " + e.getMessage();
            writeResult(resultFile, opId, ResultStatus.SWAP_FAILED_CRITICAL, expectedSha, "", false, msg);
            return new Outcome(ResultStatus.SWAP_FAILED_CRITICAL, 7, msg);
        }

        // 4. Server kontrolliert neu starten
        if ("NONE".equals(launchMode)) {
            writeResult(resultFile, opId, ResultStatus.SWAPPED_NO_RELAUNCH, expectedSha, expectedSha, false, "Swap abgeschlossen (Neustart extern)");
            return new Outcome(ResultStatus.SWAPPED_NO_RELAUNCH, 0, "Swap abgeschlossen");
        }
        String relaunchErr = relaunch(serverRoot, launchMode, startScript, manifest.getProperty("scriptArgs", ""), craftyProps, logFile);
        if (relaunchErr != null) {
            writeResult(resultFile, opId, ResultStatus.SWAPPED_RELAUNCH_FAILED, expectedSha, expectedSha, false, relaunchErr);
            log(logFile, "WARNUNG: Paper-JAR getauscht, aber Server-Neustart fehlgeschlagen: " + relaunchErr);
            return new Outcome(ResultStatus.SWAPPED_RELAUNCH_FAILED, 8, relaunchErr);
        }
        writeResult(resultFile, opId, ResultStatus.SWAPPED_RELAUNCHED, expectedSha, expectedSha, false, "Paper-JAR getauscht und Serverstart ausgeloest");
        log(logFile, "Serverstart erfolgreich ausgeloest.");
        return new Outcome(ResultStatus.SWAPPED_RELAUNCHED, 0, "OK");
    }

    private static boolean rollbackJar(Path guardCopy, Path backupJar, Path currentJar, String expectedBackupSha, Path logFile) {
        Path source = Files.isRegularFile(guardCopy) ? guardCopy : backupJar;
        if (!Files.isRegularFile(source)) return false;
        try {
            Path rollbackTmp = currentJar.resolveSibling(currentJar.getFileName() + ".rollback.tmp");
            Files.copy(source, rollbackTmp, StandardCopyOption.REPLACE_EXISTING);
            moveWithRetries(rollbackTmp, currentJar);
            if (!expectedBackupSha.isEmpty() && source.equals(backupJar)
                    && !sha256(currentJar).equalsIgnoreCase(expectedBackupSha)) {
                return false;
            }
            log(logFile, "Vorherige Paper-JAR erfolgreich wiederhergestellt aus " + source.getFileName());
            return true;
        } catch (IOException ex) {
            log(logFile, "Ruecksicherung fehlgeschlagen: " + ex.getMessage());
            return false;
        }
    }

    private static String relaunch(Path serverRoot, String launchMode, Path startScript, String rawArgs,
                                   Properties craftyProps, Path logFile) {
        if ("CRAFTY".equals(launchMode)) {
            return relaunchCrafty(craftyProps, logFile);
        }
        if ("SCRIPT".equals(launchMode)) {
            return relaunchScript(serverRoot, startScript, rawArgs, logFile);
        }
        return "Unbekannter Startmodus: " + launchMode;
    }

    private static String relaunchScript(Path serverRoot, Path startScript, String rawArgs, Path logFile) {
        try {
            List<String> extraArgs = parseSafeArgs(rawArgs);
            List<String> cmd = new ArrayList<>();
            String fn = startScript.getFileName().toString().toLowerCase(Locale.ROOT);
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            if (windows || fn.endsWith(".bat") || fn.endsWith(".cmd")) {
                cmd.add("cmd.exe");
                cmd.add("/c");
                cmd.add(startScript.toAbsolutePath().toString());
            } else if (Files.isExecutable(startScript)) {
                cmd.add(startScript.toAbsolutePath().toString());
            } else {
                cmd.add("/bin/sh");
                cmd.add(startScript.toAbsolutePath().toString());
            }
            cmd.addAll(extraArgs);
            Path relaunchLog = resolveInside(serverRoot, "plugins/ScamUpdates/logs/swap-relaunch.log");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(serverRoot.toFile());
            if (relaunchLog != null) {
                Files.createDirectories(relaunchLog.getParent());
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(relaunchLog.toFile()));
                pb.redirectError(ProcessBuilder.Redirect.appendTo(relaunchLog.toFile()));
            } else {
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            }
            Process p = pb.start();
            sleepQuietly(500);
            if (!p.isAlive() && p.exitValue() != 0) {
                return "Startskript wurde sofort mit Exit-Code " + p.exitValue() + " beendet";
            }
            log(logFile, "Startskript gestartet: " + startScript.getFileName());
            return null;
        } catch (IOException | IllegalArgumentException e) {
            return "Startskript konnte nicht gestartet werden: " + e.getMessage();
        }
    }

    private static String relaunchCrafty(Properties crafty, Path logFile) {
        String baseUrl = crafty.getProperty("baseUrl", "").trim().replaceAll("/+$", "");
        String apiPath = crafty.getProperty("apiBasePath", "").trim().replaceAll("^/+", "").replaceAll("/+$", "");
        String serverId = crafty.getProperty("serverId", "").trim();
        String token = crafty.getProperty("apiToken", "");
        boolean verifySsl = Boolean.parseBoolean(crafty.getProperty("verifySsl", "true"));
        boolean allowHttp = Boolean.parseBoolean(crafty.getProperty("allowHttp", "false"));
        String caFileStr = crafty.getProperty("caFile", "").trim();
        int timeoutMs = (int) parseLong(crafty.getProperty("timeoutMs", "10000"), 10000);
        if (baseUrl.isEmpty() || apiPath.isEmpty() || serverId.isEmpty() || token.isEmpty()) {
            return "Crafty-Startkonfiguration unvollstaendig";
        }
        if (baseUrl.toLowerCase(Locale.ROOT).startsWith("http://") && !allowHttp) {
            return "Crafty-URL nutzt http:// ohne allowHttp";
        }
        try {
            Path caFile = caFileStr.isEmpty() ? null : Path.of(caFileStr);
            HttpClient client = HttpClient.newBuilder()
                    .sslContext(createSslContext(verifySsl, caFile))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofMillis(Math.max(1000, timeoutMs)))
                    .build();
            URI uri = URI.create(baseUrl + "/" + apiPath + "/servers/" + serverId + "/action/start_server");
            // Crafty benoetigt nach Prozess-Exit teils einen kurzen Moment, bis der Server als gestoppt gilt
            String lastErr = "unbekannt";
            for (int attempt = 1; attempt <= 5; attempt++) {
                if (attempt > 1) sleepQuietly(1500);
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofMillis(Math.max(1000, timeoutMs)))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String body = resp.body() == null ? "" : resp.body();
                    if (!body.contains("\"status\"") || body.toLowerCase(Locale.ROOT).contains("\"ok\"")) {
                        log(logFile, "Crafty start_server erfolgreich (HTTP " + resp.statusCode() + ", Versuch " + attempt + ")");
                        return null;
                    }
                    lastErr = "Crafty lehnte start_server ab";
                } else if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                    return "Crafty start_server Authentifizierung fehlgeschlagen (HTTP " + resp.statusCode() + ")";
                } else {
                    lastErr = "HTTP " + resp.statusCode();
                }
            }
            return "Crafty start_server fehlgeschlagen: " + lastErr;
        } catch (IOException | GeneralSecurityException e) {
            return "Crafty start_server Fehler: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Crafty start_server unterbrochen";
        }
    }

    private static List<String> parseSafeArgs(String rawArgs) {
        List<String> out = new ArrayList<>();
        if (rawArgs == null || rawArgs.isBlank()) return out;
        for (String tok : rawArgs.trim().split("\\s+")) {
            if (tok.isEmpty()) continue;
            if (!tok.matches("[A-Za-z0-9._:=/-]+")) {
                throw new IllegalArgumentException("Unsicheres Skript-Argument abgelehnt");
            }
            out.add(tok);
        }
        return out;
    }

    static boolean waitForPidExit(long pid, long timeoutMs) {
        Optional<ProcessHandle> phOpt = ProcessHandle.of(pid);
        if (phOpt.isEmpty()) return true;
        ProcessHandle ph = phOpt.get();
        long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMs);
        while (ph.isAlive()) {
            if (System.currentTimeMillis() >= deadline) return false;
            sleepQuietly(250);
        }
        return true;
    }

    private static void moveWithRetries(Path src, Path dst) throws IOException {
        Path parent = dst.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        IOException last = null;
        for (int attempt = 0; attempt < 15; attempt++) {
            try {
                try {
                    Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                last = e;
                sleepQuietly(400);
            }
        }
        throw last != null ? last : new IOException("Datei konnte nicht ersetzt werden: " + dst.getFileName());
    }

    static boolean isValidPaperJar(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) return false;
        try {
            if (Files.size(jar) < 1024L) return false;
            try (InputStream in = Files.newInputStream(jar)) {
                byte[] magic = in.readNBytes(4);
                if (magic.length < 4 || magic[0] != 'P' || magic[1] != 'K' || magic[2] != 3 || magic[3] != 4) return false;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                int count = 0;
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    if (++count > 150_000) return false;
                    String n = e.getName();
                    if (n.startsWith("/") || n.startsWith("\\") || n.contains("../") || n.contains("..\\") || n.equals("..")) {
                        return false;
                    }
                }
                return zip.getEntry("META-INF/MANIFEST.MF") != null
                        && (zip.getEntry("io/papermc/paperclip/Main.class") != null
                        || zip.getEntry("io/papermc/paperclip/Paperclip.class") != null
                        || zip.getEntry("META-INF/versions.list") != null
                        || zip.getEntry("META-INF/libraries.list") != null
                        || zip.getEntry("version.json") != null
                        || zip.getEntry("net/minecraft/server/Main.class") != null);
            }
        } catch (IOException e) {
            return false;
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Path resolveInside(Path root, String raw) {
        if (root == null || raw == null || raw.isBlank() || raw.indexOf('\0') >= 0) return null;
        Path cand = Path.of(raw.trim());
        Path abs = (cand.isAbsolute() ? cand : root.resolve(cand)).toAbsolutePath().normalize();
        if (!abs.startsWith(root) || abs.equals(root)) return null;
        return abs;
    }

    private static void writeResult(Path resultFile, String opId, ResultStatus status,
                                    String expectedSha, String actualSha, boolean rolledBack, String detail) {
        if (resultFile == null) return;
        Properties p = new Properties();
        p.setProperty("opId", opId);
        p.setProperty("status", status.name());
        p.setProperty("expectedSha256", expectedSha == null ? "" : expectedSha);
        p.setProperty("actualSha256", actualSha == null ? "" : actualSha);
        p.setProperty("rolledBack", String.valueOf(rolledBack));
        p.setProperty("detail", detail == null ? "" : detail);
        p.setProperty("timestamp", String.valueOf(System.currentTimeMillis()));
        try {
            Path parent = resultFile.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = resultFile.resolveSibling(resultFile.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(w, "ScamUpdates Paper Swap Result");
            }
            moveWithRetries(tmp, resultFile);
        } catch (IOException ignored) {
            // Best effort
        }
    }

    private static void log(Path logFile, String message) {
        if (logFile == null) return;
        try {
            Path parent = logFile.getParent();
            if (parent != null) Files.createDirectories(parent);
            String line = Instant.now() + " " + message + System.lineSeparator();
            try (OutputStream out = Files.newOutputStream(logFile,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // Best effort
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static long parseLong(String s, long fallback) {
        try { return Long.parseLong(s.trim()); } catch (RuntimeException e) { return fallback; }
    }

    private static SSLContext createSslContext(boolean verify, Path caFile) throws IOException, GeneralSecurityException {
        if (!verify) {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new TrustAll()}, null);
            return ctx;
        }
        if (caFile == null) return SSLContext.getDefault();
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(caFile)) {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            if (certs.isEmpty()) throw new IOException("Keine PEM-Zertifikate gefunden");
            int i = 0;
            for (Certificate c : certs) ks.setCertificateEntry("ca-" + (i++), c);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static final class TrustAll extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
