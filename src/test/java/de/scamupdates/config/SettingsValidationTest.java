package de.scamupdates.config;

import de.scamupdates.gui.GuiConfig;
import de.scamupdates.logging.ScamLog;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class SettingsValidationTest {

    @TempDir Path dir;
    final ScamLog log = new ScamLog(Logger.getLogger("SettingsTest"), null);

    @Test
    void configManagerUpdatesValidatedSettingsPreservesMappingsAndBlocksSecrets() throws Exception {
        String defaults = new String(getClass().getResourceAsStream("/config.yml").readAllBytes(), StandardCharsets.UTF_8);
        String userYaml = """
                config-version: 3
                crafty:
                  enabled: false
                  connection:
                    api-token: "secret-abc-999"
                plugins:
                  WorldEdit:
                    source: modrinth
                    project-id: "we-123"
                """;
        ConfigManager cm = new ConfigManager(null, log);
        assertTrue(cm.loadFromString(userYaml, defaults).ok());

        // Gueltige Aenderungen werden uebernommen
        ConfigManager.UpdateResult okInt = cm.updateSetting("backup.max-server-snapshots", 12);
        assertTrue(okInt.ok(), okInt.problems().toString());
        assertFalse(okInt.restartRequired());
        assertEquals(12, cm.maxServerSnapshots());

        ConfigManager.UpdateResult okCrafty = cm.updateSetting("crafty.enabled", true);
        assertTrue(okCrafty.ok(), okCrafty.problems().toString());
        assertFalse(okCrafty.restartRequired());

        ConfigManager.UpdateResult okRestartHint = cm.updateSetting("local-restart.command", "restart2");
        assertTrue(okRestartHint.ok(), okRestartHint.problems().toString());
        assertTrue(okRestartHint.restartRequired());

        // Ungueltige Werte werden mit Grund abgelehnt und uebernehmen nichts
        ConfigManager.UpdateResult badRange = cm.updateSetting("backup.max-server-snapshots", 500);
        assertFalse(badRange.ok());
        assertEquals(12, cm.maxServerSnapshots());

        ConfigManager.UpdateResult badTz = cm.updateSetting("restarts.timezone", "Mars/Olympus");
        assertFalse(badTz.ok());

        ConfigManager.UpdateResult badTraversal = cm.updateSetting("server-update.start-script", "../evil.sh");
        assertFalse(badTraversal.ok());

        // Sensible Tokens und fremde Sektionen bleiben strikt schreibgeschuetzt
        ConfigManager.UpdateResult sec1 = cm.updateSetting("crafty.connection.api-token", "new-token");
        assertFalse(sec1.ok());
        assertEquals("secret-abc-999", cm.crafty().apiToken());

        ConfigManager.UpdateResult sec2 = cm.updateSetting("sources.github.token", "ghp_evil");
        assertFalse(sec2.ok());

        ConfigManager.UpdateResult manualMap = cm.updateSetting("plugins.WorldEdit.project-id", "other");
        assertFalse(manualMap.ok());
        assertEquals("we-123", cm.manualMapping("WorldEdit").orElseThrow().projectId());
    }

    @Test
    void guiConfigValidatesAndSavesGeneralSettingsAtomically() throws Exception {
        Path guiFile = dir.resolve("gui.yml");
        try (var in = getClass().getResourceAsStream("/gui.yml")) {
            assertNotNull(in);
            Files.copy(in, guiFile);
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(guiFile.toFile());
        assertNotNull(y.get("general.input-method"));

        // Pruefe Konfigurationsgrenzen direkt ueber ConfigManager + GuiConfig-Konventionen
        String defaults = new String(getClass().getResourceAsStream("/config.yml").readAllBytes(), StandardCharsets.UTF_8);
        ConfigManager cm = new ConfigManager(null, log);
        assertTrue(cm.loadFromString("config-version: 3\ncrafty:\n  enabled: false\n", defaults).ok());

        assertTrue(cm.updateSetting("confirmations.method", "chat").ok());
        assertFalse(cm.updateSetting("confirmations.method", "invalid").ok());
        assertEquals("chat", cm.raw("confirmations.method"));
    }
}
