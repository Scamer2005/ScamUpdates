package de.scamupdates.swap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Validiert heruntergeladene oder vorhandene Paper-/Server-JARs (Magic Bytes, Zip-Slip,
 * Server-/Paperclip-Indikatoren und optional SHA-256). Plugin-JARs werden abgewiesen.
 */
public final class PaperJarValidator {

    public static final class ValidationException extends Exception {
        public ValidationException(String message) { super(message); }
    }

    public record Info(long sizeBytes, String sha256, String mainClass) {}

    private static final int MAX_ENTRIES = 150_000;
    private static final long MIN_BYTES = 1024L;

    private PaperJarValidator() {}

    public static Info validate(Path jar, String expectedSha256) throws ValidationException {
        if (jar == null || !Files.isRegularFile(jar)) {
            throw new ValidationException("Paper-JAR fehlt oder ist keine regulaere Datei");
        }
        try {
            long size = Files.size(jar);
            if (size < MIN_BYTES) {
                throw new ValidationException("Paper-JAR ist unplausibel klein (" + size + " Bytes)");
            }
            try (InputStream in = Files.newInputStream(jar)) {
                byte[] magic = in.readNBytes(4);
                if (magic.length < 4 || magic[0] != 'P' || magic[1] != 'K' || magic[2] != 3 || magic[3] != 4) {
                    throw new ValidationException("Keine gueltige JAR-Datei (ungueltige Magic Bytes)");
                }
            }
            String mainClass = "";
            boolean hasPaperIndicator = false;
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                int count = 0;
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (++count > MAX_ENTRIES) {
                        throw new ValidationException("JAR enthaelt unplausibel viele Eintraege");
                    }
                    String name = entry.getName();
                    if (name.startsWith("/") || name.startsWith("\\")
                            || name.contains("../") || name.contains("..\\") || name.equals("..")) {
                        throw new ValidationException("JAR enthaelt unsichere Zip-Pfade (Zip-Slip)");
                    }
                }
                ZipEntry manifestEntry = zip.getEntry("META-INF/MANIFEST.MF");
                if (manifestEntry == null) {
                    throw new ValidationException("META-INF/MANIFEST.MF fehlt in der Server-JAR");
                }
                try (InputStream in = zip.getInputStream(manifestEntry)) {
                    Manifest mf = new Manifest(in);
                    String mc = mf.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
                    if (mc != null) {
                        mainClass = mc.trim();
                        String lower = mainClass.toLowerCase(Locale.ROOT);
                        if (lower.contains("paperclip") || lower.contains("minecraft") || lower.contains("bundler")) {
                            hasPaperIndicator = true;
                        }
                    }
                }
                if (!hasPaperIndicator) {
                    hasPaperIndicator = zip.getEntry("io/papermc/paperclip/Main.class") != null
                            || zip.getEntry("io/papermc/paperclip/Paperclip.class") != null
                            || zip.getEntry("META-INF/versions.list") != null
                            || zip.getEntry("META-INF/libraries.list") != null
                            || zip.getEntry("version.json") != null
                            || zip.getEntry("net/minecraft/server/Main.class") != null;
                }
                if (!hasPaperIndicator) {
                    throw new ValidationException("Datei enthaelt keine Paper-/Minecraft-Server-Struktur");
                }
            }
            String actualSha = sha256(jar);
            if (expectedSha256 != null && !expectedSha256.isBlank()
                    && !actualSha.equalsIgnoreCase(expectedSha256.trim())) {
                throw new ValidationException("SHA-256-Pruefsumme stimmt nicht ueberein");
            }
            return new Info(size, actualSha, mainClass);
        } catch (IOException e) {
            throw new ValidationException("Server-JAR nicht lesbar oder beschaedigt: " + e.getMessage());
        }
    }

    public static boolean isValid(Path jar) {
        try {
            validate(jar, null);
            return true;
        } catch (ValidationException e) {
            return false;
        }
    }

    public static String sha256(Path file) throws IOException {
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
            throw new IllegalStateException("SHA-256 nicht verfuegbar", e);
        }
    }

    /** Liest falls vorhanden die Serverversion aus version.json / META-INF/versions.list. */
    public static String readVersionHint(Path jar) {
        if (jar == null || !Files.isRegularFile(jar)) return "";
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry vj = zip.getEntry("version.json");
            if (vj != null && vj.getSize() < 16384) {
                try (InputStream in = zip.getInputStream(vj)) {
                    String txt = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    int idx = txt.indexOf("\"id\"");
                    if (idx >= 0) {
                        int q1 = txt.indexOf('"', idx + 4);
                        int q2 = q1 >= 0 ? txt.indexOf('"', q1 + 1) : -1;
                        if (q1 >= 0 && q2 > q1) return txt.substring(q1 + 1, q2).trim();
                    }
                }
            }
        } catch (IOException ignored) {
            // Optionaler Hinweis
        }
        return "";
    }
}
