package de.scamupdates.swap;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ermittelt eindeutig die laufende Paper-Launcher-JAR im Server-Stammverzeichnis.
 * Wenn die Zuordnung unklar oder mehrdeutig ist, wird sauber abgebrochen statt zu raten.
 */
public final class RunningJarLocator {

    public enum Source { CONFIGURED, PROCESS_ARGS, START_SCRIPT, ROOT_SCAN, CODE_SOURCE, NONE }

    public record Resolution(boolean found, Path jarPath, Source source, String detail) {}

    private static final Pattern SCRIPT_JAR = Pattern.compile("-jar\\s+(?:\"([^\"]+)\"|'([^']+)'|(\\S+))");

    private RunningJarLocator() {}

    public static Resolution locate(Path serverRoot, String configuredJar, Path startScript, Path bukkitCodeSource) {
        if (serverRoot == null) {
            return new Resolution(false, null, Source.NONE, "Server-Stammverzeichnis unbekannt");
        }
        Path root = serverRoot.toAbsolutePath().normalize();

        // 1. Explizite Konfiguration hat immer Vorrang
        if (configuredJar != null && !configuredJar.isBlank()) {
            Path p = confineInsideRoot(root, configuredJar.trim());
            if (p == null) {
                return new Resolution(false, null, Source.NONE,
                        "server-update.paper-jar ('" + configuredJar + "') liegt ausserhalb des Serververzeichnisses");
            }
            if (!Files.isRegularFile(p)) {
                return new Resolution(false, null, Source.NONE,
                        "Konfigurierte Paper-JAR nicht gefunden: " + root.relativize(p));
            }
            if (!PaperJarValidator.isValid(p)) {
                return new Resolution(false, null, Source.NONE,
                        "Konfigurierte Datei ist keine gueltige Paper-/Server-JAR: " + root.relativize(p));
            }
            return new Resolution(true, p, Source.CONFIGURED, root.relativize(p).toString());
        }

        // 2. Laufende JVM-Argumente (-jar ...)
        Optional<Path> fromJvm = fromProcessArgs(root);
        if (fromJvm.isPresent()) {
            Path p = fromJvm.get();
            return new Resolution(true, p, Source.PROCESS_ARGS, root.relativize(p).toString());
        }

        // 3. Erkanntes Startskript (-jar ...)
        if (startScript != null && Files.isRegularFile(startScript)) {
            Optional<Path> fromScript = fromStartScript(root, startScript);
            if (fromScript.isPresent()) {
                Path p = fromScript.get();
                return new Resolution(true, p, Source.START_SCRIPT, root.relativize(p).toString());
            }
        }

        // 4. Eindeutiger Scan im Server-Stammverzeichnis (Tiefe 1)
        List<Path> candidates = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, "*.jar")) {
            for (Path candidate : ds) {
                Path norm = candidate.toAbsolutePath().normalize();
                if (!Files.isRegularFile(norm)) continue;
                String fn = norm.getFileName().toString().toLowerCase(Locale.ROOT);
                if (fn.contains("scamupdates")) continue;
                if (PaperJarValidator.isValid(norm)) {
                    candidates.add(norm);
                }
            }
        } catch (IOException e) {
            return new Resolution(false, null, Source.NONE, "Serververzeichnis nicht lesbar: " + e.getMessage());
        }
        if (candidates.size() == 1) {
            Path p = candidates.get(0);
            return new Resolution(true, p, Source.ROOT_SCAN, root.relativize(p).toString());
        }
        if (candidates.size() > 1) {
            List<String> names = candidates.stream().map(c -> c.getFileName().toString()).sorted().toList();
            return new Resolution(false, null, Source.NONE,
                    "Mehrere moegliche Server-JARs im Stammverzeichnis gefunden (" + String.join(", ", names)
                            + "). Bitte server-update.paper-jar explizit setzen.");
        }

        // 5. Bukkit-CodeSource nur akzeptieren, wenn sie direkt im Server-Root liegt (nicht cache/versions)
        if (bukkitCodeSource != null) {
            Path cs = bukkitCodeSource.toAbsolutePath().normalize();
            if (root.equals(cs.getParent()) && Files.isRegularFile(cs) && PaperJarValidator.isValid(cs)) {
                return new Resolution(true, cs, Source.CODE_SOURCE, root.relativize(cs).toString());
            }
        }

        return new Resolution(false, null, Source.NONE,
                "Aktive Paper-Launcher-JAR konnte nicht eindeutig ermittelt werden. Bitte server-update.paper-jar konfigurieren.");
    }

    private static Optional<Path> fromProcessArgs(Path root) {
        try {
            ProcessHandle.Info info = ProcessHandle.current().info();
            Optional<String[]> argsOpt = info.arguments();
            if (argsOpt.isPresent()) {
                String[] args = argsOpt.get();
                for (int i = 0; i < args.length - 1; i++) {
                    if ("-jar".equals(args[i])) {
                        Path resolved = validateCandidate(root, args[i + 1]);
                        if (resolved != null) return Optional.of(resolved);
                    }
                }
            }
            String cmd = System.getProperty("sun.java.command", "");
            if (!cmd.isBlank()) {
                String first = cmd.trim().split("\\s+")[0];
                if (first.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                    Path resolved = validateCandidate(root, first);
                    if (resolved != null) return Optional.of(resolved);
                }
            }
        } catch (RuntimeException ignored) {
            // Best effort
        }
        return Optional.empty();
    }

    static Optional<Path> fromStartScript(Path root, Path script) {
        try {
            String content = Files.readString(script);
            Matcher m = SCRIPT_JAR.matcher(content);
            List<Path> found = new ArrayList<>();
            while (m.find()) {
                String raw = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
                Path p = validateCandidate(root, raw);
                if (p != null && !found.contains(p)) found.add(p);
            }
            if (found.size() == 1) return Optional.of(found.get(0));
        } catch (IOException ignored) {
            // Skript nicht lesbar
        }
        return Optional.empty();
    }

    private static Path validateCandidate(Path root, String raw) {
        if (raw == null || raw.isBlank() || raw.contains("$") || raw.contains("%") || raw.contains("*")) return null;
        Path p = confineInsideRoot(root, raw);
        if (p == null || !Files.isRegularFile(p)) return null;
        // Paperclip cache jars (versions/...) sind nicht die Root-Launcher-JAR
        Path rel = root.relativize(p);
        if (rel.getNameCount() > 1) return null;
        return PaperJarValidator.isValid(p) ? p : null;
    }

    public static Path confineInsideRoot(Path root, String rawPath) {
        if (rawPath == null || rawPath.isBlank() || rawPath.indexOf('\0') >= 0) return null;
        Path candidate = Path.of(rawPath);
        Path resolved = (candidate.isAbsolute() ? candidate : root.resolve(candidate)).toAbsolutePath().normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) return null;
        return resolved;
    }
}
