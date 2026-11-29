package de.scamupdates.backup;

import de.scamupdates.logging.ScamLog;
import de.scamupdates.model.PluginInfo;
import de.scamupdates.utils.AtomicFiles;
import de.scamupdates.utils.Hashing;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Verwaltet vollstaendige, vorgangsbezogene Serverupdate-Snapshots unter
 * plugins/ScamUpdates/server-backups/<opId>/.
 * Jeder Snapshot enthaelt die gesicherte Paper-JAR, alle Plugin-JARs, Versionszuordnungen
 * und SHA-256-Pruefsummen. Plugin-Konfigurationsordner werden niemals beruehrt.
 */
public final class ServerBackupManager {

    public record PluginEntry(String name, String version, String fileName, String sha256, long sizeBytes) {}

    public record Snapshot(String opId, long createdAt, String actor,
                           String fromMc, int fromBuild, String targetMc, int targetBuild,
                           String paperFile, String paperSha256, long paperSizeBytes,
                           List<PluginEntry> plugins, long totalSizeBytes, boolean complete) {}

    public record IntegrityReport(boolean ok, boolean paperOk, int validPlugins, int totalPlugins, List<String> problems) {}

    private static final String MANIFEST = "manifest.yml";

    private final Path baseDir;
    private final ScamLog log;

    public ServerBackupManager(Path baseDir, ScamLog log) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
        this.log = log;
    }

    public Path directory() { return baseDir; }

    /**
     * Erzeugt einen atomaren Snapshot in einem temporaeren Arbeitsordner und benennt ihn erst nach
     * vollstaendiger SHA-256-Pruefung um. Bei Fehlern werden bestehende Snapshots niemals beschaedigt.
     */
    public synchronized Snapshot createSnapshot(String opId, String actor,
                                                String fromMc, int fromBuild,
                                                String targetMc, int targetBuild,
                                                Path currentPaperJar,
                                                List<PluginInfo> plugins,
                                                int maxKeep) throws IOException {
        String cleanId = sanitizeId(opId);
        Files.createDirectories(baseDir);
        Path finalDir = requireSnapshotDir(cleanId);
        if (Files.exists(finalDir)) {
            throw new IOException("Server-Backup fuer Vorgang '" + cleanId + "' existiert bereits");
        }
        Path tmpDir = baseDir.resolve(cleanId + ".part-" + UUID.randomUUID());
        Path paperDir = tmpDir.resolve("paper");
        Path pluginsBackupDir = tmpDir.resolve("plugins");
        Files.createDirectories(paperDir);
        Files.createDirectories(pluginsBackupDir);

        try {
            long totalSize = 0L;
            String paperFile = "";
            String paperSha = "";
            long paperSize = 0L;
            if (currentPaperJar != null && Files.isRegularFile(currentPaperJar)) {
                paperFile = currentPaperJar.getFileName().toString();
                AtomicFiles.requireInside(paperDir, paperFile);
                Path paperDst = paperDir.resolve(paperFile);
                paperSha = Hashing.sha256(currentPaperJar);
                Files.copy(currentPaperJar, paperDst, StandardCopyOption.REPLACE_EXISTING);
                if (!paperSha.equalsIgnoreCase(Hashing.sha256(paperDst))) {
                    throw new IOException("Paper-Backup stimmt nach dem Kopieren nicht mit dem Original ueberein");
                }
                paperSize = Files.size(paperDst);
                totalSize += paperSize;
            }

            List<PluginEntry> entries = new ArrayList<>();
            if (plugins != null) {
                for (PluginInfo p : plugins) {
                    if (p.jarPath() == null || !Files.isRegularFile(p.jarPath())) continue;
                    String fileName = p.jarPath().getFileName().toString();
                    AtomicFiles.requireInside(pluginsBackupDir, fileName);
                    Path dst = pluginsBackupDir.resolve(fileName);
                    String sha = Hashing.sha256(p.jarPath());
                    Files.copy(p.jarPath(), dst, StandardCopyOption.REPLACE_EXISTING);
                    if (!sha.equalsIgnoreCase(Hashing.sha256(dst))) {
                        throw new IOException("Plugin-Backup fuer " + p.name() + " beschaedigt");
                    }
                    long size = Files.size(dst);
                    totalSize += size;
                    entries.add(new PluginEntry(p.name(), p.version() == null ? "?" : p.version(), fileName, sha, size));
                }
            }

            long now = System.currentTimeMillis();
            Snapshot snap = new Snapshot(cleanId, now, actor == null ? "system" : actor,
                    safeStr(fromMc, "?"), fromBuild, safeStr(targetMc, "?"), targetBuild,
                    paperFile, paperSha, paperSize, List.copyOf(entries), totalSize, true);

            writeManifest(tmpDir.resolve(MANIFEST), snap);
            Files.move(tmpDir, finalDir, StandardCopyOption.REPLACE_EXISTING);
            log.info("Server-Backup-Snapshot erstellt: " + cleanId + " (" + entries.size() + " Plugins, Paper="
                    + (paperFile.isEmpty() ? "-" : paperFile) + ")");
            pruneOld(maxKeep, cleanId);
            return snap;
        } catch (IOException | RuntimeException e) {
            deleteDirectoryQuietly(tmpDir);
            throw e;
        }
    }

    public synchronized List<Snapshot> list() {
        List<Snapshot> out = new ArrayList<>();
        if (!Files.isDirectory(baseDir)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(baseDir)) {
            for (Path dir : ds) {
                if (!Files.isDirectory(dir)) continue;
                String name = dir.getFileName().toString();
                if (name.contains(".part-")) continue;
                readManifest(dir).ifPresent(out::add);
            }
        } catch (IOException e) {
            log.warn("Server-Backups konnten nicht gelesen werden: " + e.getMessage());
        }
        out.sort(Comparator.comparingLong(Snapshot::createdAt).reversed());
        return out;
    }

    public synchronized Optional<Snapshot> get(String opId) {
        if (opId == null || opId.isBlank()) return Optional.empty();
        try {
            Path dir = requireSnapshotDir(sanitizeId(opId));
            if (!Files.isDirectory(dir)) return Optional.empty();
            return readManifest(dir);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public IntegrityReport verify(Snapshot snap) {
        if (snap == null || !snap.complete()) {
            return new IntegrityReport(false, false, 0, 0, List.of("Snapshot ist unvollstaendig"));
        }
        List<String> problems = new ArrayList<>();
        boolean paperOk = true;
        if (!snap.paperFile().isBlank()) {
            try {
                Path p = paperBackupFile(snap);
                if (!Files.isRegularFile(p) || !Hashing.sha256(p).equalsIgnoreCase(snap.paperSha256())) {
                    paperOk = false;
                    problems.add("Gesicherte Paper-JAR fehlt oder ist beschaedigt: " + snap.paperFile());
                }
            } catch (IOException e) {
                paperOk = false;
                problems.add("Paper-Backup nicht lesbar: " + e.getMessage());
            }
        }
        int valid = 0;
        for (PluginEntry pe : snap.plugins()) {
            try {
                Path p = pluginBackupFile(snap, pe);
                if (Files.isRegularFile(p) && Hashing.sha256(p).equalsIgnoreCase(pe.sha256())) {
                    valid++;
                } else {
                    problems.add("Plugin-Backup fehlt/beschaedigt: " + pe.name());
                }
            } catch (IOException e) {
                problems.add("Plugin-Backup nicht lesbar (" + pe.name() + "): " + e.getMessage());
            }
        }
        boolean ok = paperOk && valid == snap.plugins().size() && problems.isEmpty();
        return new IntegrityReport(ok, paperOk, valid, snap.plugins().size(), List.copyOf(problems));
    }

    public Path paperBackupFile(Snapshot snap) throws IOException {
        if (snap == null || snap.paperFile().isBlank()) {
            throw new IOException("Snapshot enthaelt keine Paper-JAR");
        }
        Path dir = requireSnapshotDir(sanitizeId(snap.opId())).resolve("paper");
        return AtomicFiles.requireInside(dir, snap.paperFile());
    }

    public Path pluginBackupFile(Snapshot snap, PluginEntry pe) throws IOException {
        Path dir = requireSnapshotDir(sanitizeId(snap.opId())).resolve("plugins");
        return AtomicFiles.requireInside(dir, pe.fileName());
    }

    public synchronized boolean delete(String opId) throws IOException {
        String clean = sanitizeId(opId);
        Path dir = requireSnapshotDir(clean);
        if (!Files.exists(dir)) return false;
        deleteDirectory(dir);
        log.info("Server-Backup geloescht: " + clean);
        return true;
    }

    public synchronized int deleteAll() throws IOException {
        int count = 0;
        for (Snapshot s : list()) {
            if (delete(s.opId())) count++;
        }
        return count;
    }

    private void pruneOld(int maxKeep, String protectOpId) {
        if (maxKeep <= 0) return;
        List<Snapshot> all = list();
        int completeCount = 0;
        for (Snapshot s : all) {
            if (!s.complete()) continue;
            completeCount++;
            if (completeCount > maxKeep && !s.opId().equals(protectOpId)) {
                try {
                    delete(s.opId());
                } catch (IOException e) {
                    log.warn("Altes Server-Backup konnte nicht bereinigt werden (" + s.opId() + "): " + e.getMessage());
                }
            }
        }
    }

    private Optional<Snapshot> readManifest(Path dir) {
        Path mf = dir.resolve(MANIFEST);
        if (!Files.isRegularFile(mf)) return Optional.empty();
        YamlConfiguration y = yaml();
        try {
            y.loadFromString(Files.readString(mf));
        } catch (IOException | InvalidConfigurationException e) {
            log.warn("Server-Backup-Manifest nicht lesbar (" + dir.getFileName() + "): " + e.getMessage());
            return Optional.empty();
        }
        String id = y.getString("op-id", dir.getFileName().toString());
        List<PluginEntry> plugins = new ArrayList<>();
        ConfigurationSection psec = y.getConfigurationSection("plugins");
        if (psec != null) {
            for (String k : psec.getKeys(false)) {
                ConfigurationSection s = psec.getConfigurationSection(k);
                if (s == null) continue;
                plugins.add(new PluginEntry(
                        s.getString("name", k),
                        s.getString("version", "?"),
                        s.getString("file", ""),
                        s.getString("sha256", ""),
                        s.getLong("size", 0L)));
            }
        }
        return Optional.of(new Snapshot(
                id,
                y.getLong("created", 0L),
                y.getString("actor", "system"),
                y.getString("from-mc", "?"),
                y.getInt("from-build", -1),
                y.getString("target-mc", "?"),
                y.getInt("target-build", -1),
                y.getString("paper/file", ""),
                y.getString("paper/sha256", ""),
                y.getLong("paper/size", 0L),
                List.copyOf(plugins),
                y.getLong("total-size", 0L),
                y.getBoolean("completed", false)));
    }

    private void writeManifest(Path target, Snapshot snap) throws IOException {
        YamlConfiguration y = yaml();
        y.set("op-id", snap.opId());
        y.set("created", snap.createdAt());
        y.set("actor", snap.actor());
        y.set("from-mc", snap.fromMc());
        y.set("from-build", snap.fromBuild());
        y.set("target-mc", snap.targetMc());
        y.set("target-build", snap.targetBuild());
        y.set("paper/file", snap.paperFile());
        y.set("paper/sha256", snap.paperSha256());
        y.set("paper/size", snap.paperSizeBytes());
        y.set("total-size", snap.totalSizeBytes());
        y.set("completed", snap.complete());
        for (PluginEntry pe : snap.plugins()) {
            String base = "plugins/" + pe.name().toLowerCase(Locale.ROOT) + "/";
            y.set(base + "name", pe.name());
            y.set(base + "version", pe.version());
            y.set(base + "file", pe.fileName());
            y.set(base + "sha256", pe.sha256());
            y.set(base + "size", pe.sizeBytes());
        }
        AtomicFiles.writeString(target, "# ScamUpdates Server-Backup-Snapshot (nur JARs & Metadaten; Plugin-Configs unangetastet)\n"
                + y.saveToString());
    }

    private Path requireSnapshotDir(String cleanId) throws IOException {
        Path p = baseDir.resolve(cleanId).normalize();
        if (!p.startsWith(baseDir) || p.equals(baseDir)) {
            throw new IOException("Unsicherer Snapshot-Pfad: " + cleanId);
        }
        return p;
    }

    private static String sanitizeId(String opId) throws IOException {
        if (opId == null || !opId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IOException("Ungueltige Vorgangs-ID fuer Server-Backup: " + opId);
        }
        return opId;
    }

    private static void deleteDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        try {
            deleteDirectory(dir);
        } catch (IOException ignored) {
            // Best effort Cleanup
        }
    }

    private static String safeStr(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s.trim();
    }

    private static YamlConfiguration yaml() {
        YamlConfiguration y = new YamlConfiguration();
        y.options().pathSeparator('/');
        return y;
    }
}
