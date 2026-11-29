package de.scamupdates.restart;

import de.scamupdates.TestJars;
import de.scamupdates.logging.ScamLog;
import de.scamupdates.queue.UpdateQueueStore;
import de.scamupdates.swap.PaperSwapHelper;
import de.scamupdates.update.PostRestartVerifier;
import de.scamupdates.update.ServerUpdateStore;
import de.scamupdates.update.TransactionStore;
import de.scamupdates.utils.AtomicFiles;
import de.scamupdates.utils.Hashing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PostRestartServerUpdateVerifierTest {

    @TempDir Path dir;
    final ScamLog log = new ScamLog(Logger.getLogger("VerifyTest"), null);

    @Test
    void verifiesSuccessfulServerUpdateAndClearsPendingAlert() throws Exception {
        Path root = Files.createDirectories(dir.resolve("srv"));
        Path plugins = Files.createDirectories(root.resolve("plugins"));
        Path updateDir = Files.createDirectories(plugins.resolve("update"));
        Path data = Files.createDirectories(plugins.resolve("ScamUpdates"));

        Path paperJar = TestJars.paperJar(root.resolve("paper.jar"), "26.3", "target-264");
        String paperSha = Hashing.sha256(paperJar);
        Path installedFoo = TestJars.plugin(plugins.resolve("Foo.jar"), "Foo", "2.0", "foo-v2");
        String fooSha = Hashing.sha256(installedFoo);

        TransactionStore tx = new TransactionStore(data.resolve("transactions.yml"), log);
        tx.put(new TransactionStore.Pending("Foo", TransactionStore.Kind.UPDATE, "1.0", "2.0", "Foo.jar", fooSha, 100L));

        Path resFile = data.resolve("swap-result-op1.properties");
        AtomicFiles.writeString(resFile, "opId=op1\nstatus=" + PaperSwapHelper.ResultStatus.SWAPPED_RELAUNCHED + "\nactualSha256=" + paperSha + "\n");

        ServerUpdateStore store = new ServerUpdateStore(data.resolve("server-update.yml"), log);
        store.save(new ServerUpdateStore.Transaction(
                "op1", ServerUpdateStore.State.SWAPPING, 1L, 2L, "Admin",
                "1.21.11", 100, "26.3", 264, "paper-26.3-264.jar", paperSha,
                "paper-1.21.11-100.jar", "oldsha", "op1", "plugins/ScamUpdates/swap-result-op1.properties",
                true, List.of(), List.of("Foo", "Bar"), "swapping"));

        List<PostRestartVerifier.Report> pluginReports = PostRestartVerifier.verify(tx, plugins, updateDir, log,
                new UpdateQueueStore(data.resolve("queue.yml"), log));
        PostRestartVerifier.ServerVerifyReport srv = PostRestartVerifier.verifyServerUpdate(
                store, null, plugins, root, "paper.jar", null,
                "26.3", 264, Set.of("Foo", "Bar"), Set.of(), pluginReports, log);

        assertEquals(PostRestartVerifier.ServerVerifyStatus.OK, srv.status(), srv.issues().toString());
        assertTrue(PostRestartVerifier.unresolvedFailure(store).isEmpty());
        assertEquals(ServerUpdateStore.State.VERIFIED, store.current().orElseThrow().state());
    }

    @Test
    void reportsFailedOrRolledBackOrDisabledPluginsHonestly() throws Exception {
        Path root = Files.createDirectories(dir.resolve("srv2"));
        Path plugins = Files.createDirectories(root.resolve("plugins"));
        Path data = Files.createDirectories(plugins.resolve("ScamUpdates"));
        Path paperJar = TestJars.paperJar(root.resolve("paper.jar"), "1.21.11", "still-old");
        String oldSha = Hashing.sha256(paperJar);

        Path resFile = data.resolve("swap-result-op2.properties");
        AtomicFiles.writeString(resFile, "opId=op2\nstatus=" + PaperSwapHelper.ResultStatus.SWAP_FAILED_ROLLED_BACK
                + "\nrolledBack=true\ndetail=copy failed\n");

        ServerUpdateStore store = new ServerUpdateStore(data.resolve("server-update.yml"), log);
        store.save(new ServerUpdateStore.Transaction(
                "op2", ServerUpdateStore.State.SWAPPING, 1L, 2L, "Admin",
                "1.21.11", 100, "26.3", 264, "paper-26.3-264.jar", "b".repeat(64),
                "paper-1.21.11-100.jar", oldSha, "op2", "plugins/ScamUpdates/swap-result-op2.properties",
                true, List.of(), List.of("Foo", "BrokenPlugin"), "swapping"));

        PostRestartVerifier.ServerVerifyReport srv = PostRestartVerifier.verifyServerUpdate(
                store, null, plugins, root, "paper.jar", null,
                "1.21.11", 100, Set.of("Foo"), Set.of("BrokenPlugin"), List.of(), log);

        assertEquals(PostRestartVerifier.ServerVerifyStatus.ROLLED_BACK, srv.status());
        assertTrue(PostRestartVerifier.unresolvedFailure(store).isPresent());
        assertTrue(srv.issues().stream().anyMatch(s -> s.contains("zurueckgesichert")));
        assertTrue(srv.issues().stream().anyMatch(s -> s.contains("BrokenPlugin")));
    }
}
