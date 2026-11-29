package de.scamupdates.backup;

import de.scamupdates.TestJars;
import de.scamupdates.logging.ScamLog;
import de.scamupdates.model.PluginInfo;
import de.scamupdates.utils.Hashing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ServerBackupManagerTest {

    @TempDir Path dir;
    final ScamLog log = new ScamLog(Logger.getLogger("ServerBackupTest"), null);

    @Test
    void createsAtomicVerifiedSnapshotWithoutTouchingPluginConfigDirectories() throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path paper = TestJars.paperJar(dir.resolve("paper-1.21.4.jar"), "1.21.4", "paper");
        Path fooJar = TestJars.plugin(plugins.resolve("Foo.jar"), "Foo", "1.0.0", "foo-1");
        Path barJar = TestJars.plugin(plugins.resolve("Bar.jar"), "Bar", "2.1.0", "bar-1");
        Path fooCfg = Files.writeString(Files.createDirectories(plugins.resolve("Foo")).resolve("config.yml"), "custom: keep\n");

        ServerBackupManager mgr = new ServerBackupManager(plugins.resolve("ScamUpdates/server-backups"), log);
        ServerBackupManager.Snapshot snap = mgr.createSnapshot(
                "op-100", "Admin", "1.21.4", 100, "26.3", 264, paper,
                List.of(
                        new PluginInfo("Foo", "1.0.0", List.of(), null, null, null, fooJar),
                        new PluginInfo("Bar", "2.1.0", List.of(), null, null, null, barJar)
                ), 5);

        assertEquals("op-100", snap.opId());
        assertEquals(2, snap.plugins().size());
        assertEquals(Hashing.sha256(paper), snap.paperSha256());

        ServerBackupManager.IntegrityReport ir = mgr.verify(snap);
        assertTrue(ir.ok(), ir.problems().toString());
        assertTrue(ir.paperOk());
        assertEquals(2, ir.validPlugins());
        assertEquals("custom: keep\n", Files.readString(fooCfg), "Fremde Plugin-Configs duerfen nie geaendert werden");

        // Reload nach Serverneustart
        ServerBackupManager reloaded = new ServerBackupManager(plugins.resolve("ScamUpdates/server-backups"), log);
        ServerBackupManager.Snapshot loaded = reloaded.get("op-100").orElseThrow();
        assertTrue(reloaded.verify(loaded).ok());
    }

    @Test
    void detectsTamperedSnapshotFilesAndEnforcesRetentionAndSafeDeletion() throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path paper = TestJars.paperJar(dir.resolve("paper.jar"), "1.21.11", "p");
        Path fooJar = TestJars.plugin(plugins.resolve("Foo.jar"), "Foo", "1.0", "f");
        ServerBackupManager mgr = new ServerBackupManager(plugins.resolve("ScamUpdates/server-backups"), log);

        List<PluginInfo> list = List.of(new PluginInfo("Foo", "1.0", List.of(), null, null, null, fooJar));
        mgr.createSnapshot("op-1", "Admin", "1.21.4", 1, "1.21.11", 2, paper, list, 2);
        Thread.sleep(15);
        mgr.createSnapshot("op-2", "Admin", "1.21.11", 2, "26.1.2", 3, paper, list, 2);
        Thread.sleep(15);
        ServerBackupManager.Snapshot s3 = mgr.createSnapshot("op-3", "Admin", "26.1.2", 3, "26.3", 4, paper, list, 2);

        List<ServerBackupManager.Snapshot> remaining = mgr.list();
        assertEquals(2, remaining.size(), "Retention muss aeltesten Snapshot aufbewahrungsgemaess bereinigen");
        assertTrue(mgr.get("op-1").isEmpty());
        assertTrue(mgr.get("op-2").isPresent());
        assertTrue(mgr.get("op-3").isPresent());

        // Manipulation erkennen
        Files.writeString(mgr.pluginBackupFile(s3, s3.plugins().get(0)), "tampered");
        ServerBackupManager.IntegrityReport tamperedReport = mgr.verify(s3);
        assertFalse(tamperedReport.ok());

        // Gezieltes Loeschen beruehrt anderen Snapshot nicht
        assertTrue(mgr.delete("op-3"));
        assertTrue(mgr.get("op-3").isEmpty());
        assertTrue(mgr.verify(mgr.get("op-2").orElseThrow()).ok());
    }
}
