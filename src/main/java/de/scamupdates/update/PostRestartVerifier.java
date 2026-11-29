package de.scamupdates.update;

import de.scamupdates.backup.ServerBackupManager;
import de.scamupdates.logging.ScamLog;
import de.scamupdates.queue.UpdateQueueStore;
import de.scamupdates.scan.PluginJarIndex;
import de.scamupdates.swap.PaperSwapHelper;
import de.scamupdates.swap.RunningJarLocator;
import de.scamupdates.swap.SwapLauncher;
import de.scamupdates.utils.AtomicFiles;
import de.scamupdates.utils.Hashing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Prueft nach einem Neustart:
 * 1) einzelne vorgemerkte Plugin-Aenderungen gegen ihren SHA-256-Hash in plugins/,
 * 2) vollstaendige Serverupdates (aktive MC-Version, Paper-Build, laufende Paper-JAR-SHA-256,
 *    Swap-Helfer-Ergebnis sowie fehlende/deaktivierte Plugins nach dem Neustart).
 */
public final class PostRestartVerifier {
    private PostRestartVerifier() {}

    public enum Status { APPLIED, NOT_APPLIED, MISMATCH }

    public record Report(String plugin, String expectedVersion, Status status, String detail) {}

    public enum ServerVerifyStatus { NONE, OK, WARN, FAILED, ROLLED_BACK }

    public record ServerVerifyReport(ServerVerifyStatus status, String opId, String backupId,
                                     List<String> issues, String summary) {}

    public static List<Report> verify(TransactionStore store, Path pluginsDir, Path updateDir, ScamLog log) {
        return verify(store, pluginsDir, updateDir, log, null);
    }

    public static List<Report> verify(TransactionStore store, Path pluginsDir, Path updateDir, ScamLog log, UpdateQueueStore queue) {
        List<Report> reports = new ArrayList<>();
        List<TransactionStore.Pending> pending = store.all();
        if (pending.isEmpty()) return reports;
        Map<String, Path> index;
        try {
            index = PluginJarIndex.build(pluginsDir);
        } catch (IOException e) {
            log.error("Neustart-Pruefung: plugins-Ordner nicht lesbar", e);
            return reports;
        }
        for (TransactionStore.Pending p : pending) {
            Path installed = index.get(p.plugin().toLowerCase(Locale.ROOT));
            Report r;
            try {
                Path staged = AtomicFiles.requireInside(updateDir, p.stagedFile());
                if (installed != null && Hashing.sha256(installed).equalsIgnoreCase(p.stagedSha256())) {
                    r = new Report(p.plugin(), p.toVersion(), Status.APPLIED, "uebernommen");
                    store.remove(p.plugin());
                    if (queue != null) queue.remove(p.plugin());
                } else if (Files.isRegularFile(staged)) {
                    r = new Report(p.plugin(), p.toVersion(), Status.NOT_APPLIED,
                            "Datei liegt noch in plugins/update (Paper hat sie nicht uebernommen; Dateiname/Rechte pruefen)");
                } else {
                    r = new Report(p.plugin(), p.toVersion(), Status.MISMATCH,
                            "Datei nicht mehr vorgemerkt, installierte JAR weicht ab (extern geaendert?)");
                    store.remove(p.plugin());
                }
            } catch (IOException e) {
                r = new Report(p.plugin(), p.toVersion(), Status.MISMATCH, "Pruefung fehlgeschlagen: " + e.getMessage());
            }
            reports.add(r);
            String line = "Neustart-Pruefung " + r.plugin() + " -> " + r.expectedVersion() + ": " + r.status() + " (" + r.detail() + ")";
            if (r.status() == Status.APPLIED) log.info(line); else log.warn(line);
        }
        return reports;
    }

    /** Verifiziert ein vorgemerktes/laufendes Serverupdate nach dem Serverstart anhand harter Pruefkriterien. */
    public static ServerVerifyReport verifyServerUpdate(ServerUpdateStore store,
                                                      ServerBackupManager backups,
                                                      Path pluginsDir,
                                                      Path serverRoot,
                                                      String configuredPaperJar,
                                                      Path bukkitCodeSource,
                                                      String activeMc,
                                                      int activeBuild,
                                                      Set<String> enabledPlugins,
                                                      Set<String> disabledPlugins,
                                                      List<Report> pluginReports,
                                                      ScamLog log) {
        if (store == null) return new ServerVerifyReport(ServerVerifyStatus.NONE, "", "", List.of(), "");
        Optional<ServerUpdateStore.Transaction> txOpt = store.current();
        if (txOpt.isEmpty() || !txOpt.get().isPendingVerification()) {
            return new ServerVerifyReport(ServerVerifyStatus.NONE, "", "", List.of(), "");
        }
        ServerUpdateStore.Transaction tx = txOpt.get();
        List<String> fatal = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        boolean rolledBack = false;

        // 1. Ergebnis des externen Swap-Helfers auswerten (falls Swap gefordert war)
        if (tx.swapRequired() && !tx.swapResultFile().isBlank()) {
            Path resPath = RunningJarLocator.confineInsideRoot(serverRoot, tx.swapResultFile());
            Optional<SwapLauncher.SwapResult> swapRes = SwapLauncher.readResult(resPath);
            if (swapRes.isEmpty()) {
                warnings.add("Swap-Protokoll fehlt oder nicht lesbar (" + tx.swapResultFile() + ")");
            } else {
                SwapLauncher.SwapResult sr = swapRes.get();
                if (sr.status() == PaperSwapHelper.ResultStatus.SWAP_FAILED_ROLLED_BACK) {
                    rolledBack = true;
                    fatal.add("Paper-JAR-Tausch fehlgeschlagen, vorherige Paper-JAR wurde zurueckgesichert: " + sr.detail());
                } else if (sr.status() == PaperSwapHelper.ResultStatus.SWAP_FAILED_CRITICAL
                        || sr.status() == PaperSwapHelper.ResultStatus.PRECHECK_FAILED
                        || sr.status() == PaperSwapHelper.ResultStatus.TIMEOUT_WAIT_PID) {
                    fatal.add("Paper-Swap fehlgeschlagen (" + sr.status() + "): " + sr.detail());
                } else if (sr.status() == PaperSwapHelper.ResultStatus.SWAPPED_RELAUNCH_FAILED) {
                    warnings.add("Paper-JAR wurde getauscht, aber automatischer Start meldete einen Fehler: " + sr.detail());
                }
            }
        }

        // 2. Aktive Minecraft-Version pruefen
        if (!tx.targetMc().isBlank() && !tx.targetMc().equals("?") && !tx.targetMc().equalsIgnoreCase(activeMc)) {
            fatal.add("Aktive Minecraft-Version ist '" + activeMc + "' statt erwartet '" + tx.targetMc() + "'");
        }

        // 3. Aktiven Paper-Build pruefen (wenn vom Server gemeldet)
        if (tx.swapRequired() && tx.targetBuild() > 0 && activeBuild > 0 && tx.targetBuild() != activeBuild) {
            fatal.add("Aktiver Paper-Build ist #" + activeBuild + " statt erwartet #" + tx.targetBuild());
        }

        // 4. SHA-256 der laufenden Paper-JAR pruefen
        if (tx.swapRequired() && !tx.targetPaperSha256().isBlank()) {
            RunningJarLocator.Resolution loc = RunningJarLocator.locate(serverRoot, configuredPaperJar, null, bukkitCodeSource);
            if (!loc.found() || loc.jarPath() == null) {
                warnings.add("Laufende Paper-JAR konnte zur SHA-256-Pruefung nicht eindeutig lokalisiert werden");
            } else {
                try {
                    String actualSha = Hashing.sha256(loc.jarPath());
                    if (!actualSha.equalsIgnoreCase(tx.targetPaperSha256())) {
                        fatal.add("SHA-256 der laufenden Paper-JAR weicht vom erwarteten Ziel-Build ab");
                    }
                } catch (IOException e) {
                    warnings.add("SHA-256 der Paper-JAR nicht lesbar: " + e.getMessage());
                }
            }
        }

        // 5. Uebernahme der vorgemerkten Plugin-Updates pruefen
        if (pluginReports != null) {
            for (Report r : pluginReports) {
                if (r.status() != Status.APPLIED) {
                    fatal.add("Plugin-Update nicht uebernommen: " + r.plugin() + " (" + r.detail() + ")");
                }
            }
        }

        // 6. Erwartete aktive Plugins und deaktivierte Plugins pruefen
        Set<String> enabledLower = enabledPlugins == null ? Set.of()
                : enabledPlugins.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        Set<String> disabledLower = disabledPlugins == null ? Set.of()
                : disabledPlugins.stream().map(s -> s.toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
        for (String expected : tx.expectedActivePlugins()) {
            String low = expected.toLowerCase(Locale.ROOT);
            if (disabledLower.contains(low)) {
                warnings.add("Plugin '" + expected + "' wurde nach dem Serverupdate deaktiviert");
            } else if (!enabledPlugins.isEmpty() && !enabledLower.contains(low)) {
                warnings.add("Zuvor aktives Plugin '" + expected + "' ist nach dem Neustart nicht aktiv");
            }
        }

        List<String> allIssues = new ArrayList<>(fatal);
        allIssues.addAll(warnings);

        ServerVerifyStatus status;
        ServerUpdateStore.State storeState;
        String summary;
        if (rolledBack) {
            status = ServerVerifyStatus.ROLLED_BACK;
            storeState = ServerUpdateStore.State.ROLLED_BACK;
            summary = "Serverupdate fehlgeschlagen (auf vorherige Paper-JAR zurueckgesichert; Backup " + tx.backupSnapshotId() + ")";
        } else if (!fatal.isEmpty()) {
            status = ServerVerifyStatus.FAILED;
            storeState = ServerUpdateStore.State.VERIFICATION_FAILED;
            summary = "Serverupdate-Verifikation fehlgeschlagen (" + fatal.size() + " Fehler; Backup " + tx.backupSnapshotId() + ")";
        } else if (!warnings.isEmpty()) {
            status = ServerVerifyStatus.WARN;
            storeState = ServerUpdateStore.State.VERIFIED_WITH_WARNINGS;
            summary = "Serverupdate " + tx.targetMc() + " #" + tx.targetBuild() + " mit " + warnings.size() + " Hinweis(en)";
        } else {
            status = ServerVerifyStatus.OK;
            storeState = ServerUpdateStore.State.VERIFIED;
            summary = "Serverupdate auf " + tx.targetMc() + " #" + tx.targetBuild() + " vollstaendig verifiziert";
        }

        try {
            store.save(tx.withState(storeState, summary));
        } catch (IOException e) {
            log.error("Serverupdate-Status konnte nicht gespeichert werden", e);
        }
        if (status == ServerVerifyStatus.OK) {
            log.info("Serverupdate-Pruefung OK: " + summary);
        } else {
            log.warn("Serverupdate-Pruefung " + status + ": " + summary + " -> " + String.join(" | ", allIssues));
        }
        return new ServerVerifyReport(status, tx.opId(), tx.backupSnapshotId(), List.copyOf(allIssues), summary);
    }

    /** Liefert einen Hinweis, falls nach dem Neustart ein fehlgeschlagenes/unvollstaendiges Serverupdate vorliegt. */
    public static Optional<ServerUpdateStore.Transaction> unresolvedFailure(ServerUpdateStore store) {
        if (store == null) return Optional.empty();
        return store.current().filter(t -> t.state() == ServerUpdateStore.State.VERIFICATION_FAILED
                || t.state() == ServerUpdateStore.State.SWAP_FAILED
                || t.state() == ServerUpdateStore.State.ROLLED_BACK
                || t.state() == ServerUpdateStore.State.VERIFIED_WITH_WARNINGS);
    }
}
