package de.scamupdates.update;

import de.scamupdates.compat.CompatInfo;
import de.scamupdates.compat.ServerVersion;
import de.scamupdates.config.ConfigManager;
import de.scamupdates.config.ManualMapping;
import de.scamupdates.match.MatchService;
import de.scamupdates.model.Channel;
import de.scamupdates.model.PluginInfo;
import de.scamupdates.model.ProjectRef;
import de.scamupdates.model.RemoteRelease;
import de.scamupdates.net.PaperDownloads;
import de.scamupdates.sources.McVersionMatcher;
import de.scamupdates.sources.ReleaseQuery;
import de.scamupdates.sources.SourceRegistry;
import de.scamupdates.sources.UpdateSource;
import de.scamupdates.swap.SwapLauncher;
import de.scamupdates.utils.Hashing;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Plant ein vollstaendiges Serverupdate (Paper-Zielversion + Build + Kompatibilitaet aller
 * installierten Plugins gegen die Ziel-MC-Version) ohne bereits Dateien zu veraendern.
 */
public final class ServerUpdatePlanner {

    public enum VersionRelation {
        INTRA_VERSION_UPDATE,
        SAME_BUILD,
        UPGRADE,
        DOWNGRADE,
        UNSUPPORTED_VERSION,
        UNKNOWN_VERSION
    }

    public enum PluginCompat {
        COMPATIBLE_UPDATE,
        COMPATIBLE_CURRENT,
        KNOWN_INCOMPATIBLE,
        UNKNOWN_COMPATIBILITY,
        NO_MATCHING_RELEASE,
        EXCLUDED,
        PENDING_RESTART,
        ERROR
    }

    public record TargetVersionOption(String mcVersion, VersionRelation relation, CompatInfo compat,
                                      boolean supported, boolean downgrade) {}

    public record PluginPlan(PluginInfo plugin, PluginCompat compat, ProjectRef project,
                             RemoteRelease release, boolean selectedByDefault, String detail) {}

    public record ServerPlan(String fromMc, int fromBuild, String targetMc, PaperDownloads.Build targetBuild,
                             VersionRelation relation, CompatInfo targetCompat,
                             boolean swapNeeded, SwapLauncher.Readiness readiness,
                             List<PluginPlan> plugins, List<String> warnings, List<String> blockers) {

        public boolean hasBlockers() { return !blockers.isEmpty(); }
        public boolean requiresExplicitRiskConfirm() {
            return relation == VersionRelation.DOWNGRADE
                    || !targetCompat.isSupported()
                    || targetCompat.status() == CompatInfo.Status.UNTESTED
                    || count(PluginCompat.UNKNOWN_COMPATIBILITY) > 0
                    || count(PluginCompat.KNOWN_INCOMPATIBLE) > 0;
        }
        public long count(PluginCompat c) { return plugins.stream().filter(p -> p.compat() == c).count(); }
    }

    private ServerUpdatePlanner() {}

    /** Bewertet eine Ziel-MC-Version gegen die aktuelle Version und Unterstuetzungsmatrix. */
    public static TargetVersionOption evaluateTargetVersion(String currentMc, String targetMc,
                                                            List<String> testedVersions) {
        CompatInfo targetCompat = CompatInfo.evaluate(targetMc, null, testedVersions);
        Optional<ServerVersion> cur = ServerVersion.parse(currentMc);
        Optional<ServerVersion> tgt = ServerVersion.parse(targetMc);
        if (cur.isEmpty() || tgt.isEmpty()) {
            return new TargetVersionOption(targetMc, VersionRelation.UNKNOWN_VERSION, targetCompat,
                    targetCompat.isSupported(), false);
        }
        if (!targetCompat.isSupported()) {
            return new TargetVersionOption(targetMc, VersionRelation.UNSUPPORTED_VERSION, targetCompat, false, false);
        }
        int cmp = tgt.get().compareTo(cur.get());
        VersionRelation rel;
        if (cmp > 0) rel = VersionRelation.UPGRADE;
        else if (cmp < 0) rel = VersionRelation.DOWNGRADE;
        else rel = VersionRelation.INTRA_VERSION_UPDATE;
        return new TargetVersionOption(targetMc, rel, targetCompat, true, rel == VersionRelation.DOWNGRADE);
    }

    public static VersionRelation classifyBuildTransition(String fromMc, int fromBuild,
                                                          String targetMc, PaperDownloads.Build targetBuild,
                                                          CompatInfo targetCompat) {
        if (!targetCompat.isSupported()) {
            return targetCompat.status() == CompatInfo.Status.UNKNOWN
                    ? VersionRelation.UNKNOWN_VERSION
                    : VersionRelation.UNSUPPORTED_VERSION;
        }
        Optional<ServerVersion> cur = ServerVersion.parse(fromMc);
        Optional<ServerVersion> tgt = ServerVersion.parse(targetMc);
        if (cur.isEmpty() || tgt.isEmpty()) return VersionRelation.UNKNOWN_VERSION;
        int cmp = tgt.get().compareTo(cur.get());
        if (cmp > 0) return VersionRelation.UPGRADE;
        if (cmp < 0) return VersionRelation.DOWNGRADE;
        if (targetBuild == null || fromBuild <= 0) return VersionRelation.INTRA_VERSION_UPDATE;
        if (targetBuild.id() > fromBuild) return VersionRelation.INTRA_VERSION_UPDATE;
        if (targetBuild.id() == fromBuild) return VersionRelation.SAME_BUILD;
        return VersionRelation.DOWNGRADE;
    }

    /** Erstellt den vollstaendigen Update-Plan inkl. Plugin-Kompatibilitaetsanalyse fuer targetMc. */
    public static ServerPlan buildPlan(String fromMc, int fromBuild, String targetMc,
                                       PaperDownloads.Build targetBuild,
                                       SwapLauncher.Readiness readiness,
                                       List<PluginInfo> plugins,
                                       ConfigManager config,
                                       SourceRegistry registry,
                                       MatchService matches,
                                       TransactionStore transactions,
                                       boolean allowDowngrade,
                                       boolean onlineAvailable) throws InterruptedException {
        CompatInfo targetCompat = CompatInfo.evaluate(targetMc, null, config.testedVersions());
        VersionRelation rel = classifyBuildTransition(fromMc, fromBuild, targetMc, targetBuild, targetCompat);
        boolean swapNeeded = targetBuild != null && (fromBuild <= 0 || !fromMc.equalsIgnoreCase(targetMc) || targetBuild.id() != fromBuild);

        List<String> blockers = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        if (!targetCompat.isSupported()) {
            blockers.add("Zielversion " + targetMc + " wird nicht unterstuetzt (" + targetCompat.status() + ")");
        } else if (targetCompat.status() == CompatInfo.Status.UNTESTED && config.warnOnUntested()) {
            warnings.add("Minecraft " + targetMc + " liegt im unterstuetzten Bereich, ist aber nicht in compat.tested-versions eingetragen.");
        }
        if (targetBuild == null) {
            blockers.add("Kein stabiler Paper-Build fuer Minecraft " + targetMc + " gefunden.");
        } else if (!"STABLE".equalsIgnoreCase(targetBuild.channel())) {
            blockers.add("Nur STABLE-Paper-Builds sind fuer automatische Serverupdates freigegeben.");
        }
        if (rel == VersionRelation.DOWNGRADE) {
            if (!allowDowngrade) {
                blockers.add("Downgrade auf " + targetMc + (targetBuild != null ? " #" + targetBuild.id() : "")
                        + " ist in der Konfiguration deaktiviert (server-update.allow-downgrade).");
            } else {
                warnings.add("ACHTUNG DOWNGRADE: Ein Rueckschritt von " + fromMc + " auf " + targetMc
                        + " kann Welten und Plugin-Daten unbrauchbar machen!");
            }
        }
        if (swapNeeded) {
            if (readiness == null || !readiness.ready()) {
                blockers.add("Paper-JAR-Tausch nicht moeglich: " + (readiness == null ? "Bereitschaft nicht geprueft" : readiness.detail()));
            }
            if (!onlineAvailable) {
                blockers.add("Keine Internetverbindung fuer Paper-/Plugin-Download verfuegbar.");
            }
        }

        List<PluginPlan> pluginPlans = new ArrayList<>();
        for (PluginInfo p : plugins) {
            pluginPlans.add(evaluatePlugin(p, fromMc, targetMc, config, registry, matches, transactions));
        }

        long unknownCount = pluginPlans.stream().filter(x -> x.compat() == PluginCompat.UNKNOWN_COMPATIBILITY).count();
        long incompatCount = pluginPlans.stream().filter(x -> x.compat() == PluginCompat.KNOWN_INCOMPATIBLE).count();
        long noReleaseCount = pluginPlans.stream().filter(x -> x.compat() == PluginCompat.NO_MATCHING_RELEASE).count();
        if (unknownCount > 0) {
            warnings.add(unknownCount + " Plugin(s) haben keine belastbaren Kompatibilitaetsdaten fuer " + targetMc + ".");
        }
        if (incompatCount > 0) {
            warnings.add(incompatCount + " Plugin(s) sind fuer " + targetMc + " als inkompatibel gemeldet und werden uebersprungen.");
        }
        if (noReleaseCount > 0) {
            warnings.add(noReleaseCount + " Plugin(s) haben kein passendes Release fuer " + targetMc + " angeboten.");
        }

        return new ServerPlan(fromMc, fromBuild, targetMc, targetBuild, rel, targetCompat,
                swapNeeded, readiness, List.copyOf(pluginPlans), List.copyOf(warnings), List.copyOf(blockers));
    }

    static PluginPlan evaluatePlugin(PluginInfo p, String fromMc, String targetMc, ConfigManager config,
                                     SourceRegistry registry, MatchService matches, TransactionStore transactions)
            throws InterruptedException {
        if (transactions.get(p.name()).isPresent()) {
            return new PluginPlan(p, PluginCompat.PENDING_RESTART, null, null, false,
                    "Bereits vorgemerkt; Neustart ausstehend");
        }
        MatchService.Resolution res;
        try {
            res = matches.resolve(p);
        } catch (RuntimeException e) {
            return new PluginPlan(p, PluginCompat.ERROR, null, null, false, "Zuordnung fehlgeschlagen: " + e.getMessage());
        }
        if (res.type() == MatchService.Type.EXCLUDED) {
            return new PluginPlan(p, PluginCompat.EXCLUDED, null, null, false, "Vom Admin ausgeschlossen");
        }
        if (res.type() == MatchService.Type.PENDING || res.type() == MatchService.Type.UNMATCHED) {
            return new PluginPlan(p, PluginCompat.UNKNOWN_COMPATIBILITY, null, null, false,
                    "Keine zugeordnete Updatequelle; Kompatibilitaet fuer " + targetMc + " unbekannt");
        }
        ProjectRef project = res.project();
        if (p.jarPath() == null) {
            return new PluginPlan(p, PluginCompat.ERROR, project, null, false, "Installierte JAR-Datei nicht gefunden");
        }
        if (!registry.enabled(project.sourceId())) {
            return new PluginPlan(p, PluginCompat.UNKNOWN_COMPATIBILITY, project, null, false,
                    "Quelle '" + project.sourceId() + "' deaktiviert; Kompatibilitaet unbekannt");
        }
        UpdateSource source = registry.get(project.sourceId()).orElse(null);
        if (source == null) {
            return new PluginPlan(p, PluginCompat.ERROR, project, null, false, "Unbekannte Quelle: " + project.sourceId());
        }
        Channel channel = config.manualMapping(p.name()).map(ManualMapping::channel).orElse(config.defaultChannel());
        try {
            // 1. Zuerst gezielt fuer Ziel-MC-Version anfragen
            Optional<RemoteRelease> exact = source.latest(project, new ReleaseQuery(channel, targetMc, true, p));
            if (exact.isPresent()) {
                RemoteRelease rel = exact.get();
                // Ohne gameVersions darf Kompatibilitaet NIEMALS als bestaetigt gelten!
                if (rel.gameVersions().isEmpty()) {
                    boolean newer = isNewerOrDifferent(p, rel, config);
                    return new PluginPlan(p, PluginCompat.UNKNOWN_COMPATIBILITY, project, rel, false,
                            newer ? "Update " + rel.version() + " vorhanden, aber keine MC-Versionsangabe der Quelle"
                                    : "Version installiert, aber Quelle liefert keine MC-Kompatibilitaetsdaten");
                }
                if (!McVersionMatcher.anyMatches(rel.gameVersions(), targetMc)) {
                    return new PluginPlan(p, PluginCompat.KNOWN_INCOMPATIBLE, project, rel, false,
                            "Release " + rel.version() + " unterstuetzt nicht " + targetMc
                                    + " (nur: " + String.join(", ", rel.gameVersions()) + ")");
                }
                boolean needsUpdate = isNewerOrDifferent(p, rel, config);
                if (needsUpdate && rel.downloadUrl() != null && !rel.downloadUrl().isBlank()) {
                    return new PluginPlan(p, PluginCompat.COMPATIBLE_UPDATE, project, rel, true,
                            "Kompatibles Update fuer " + targetMc + ": " + p.version() + " -> " + rel.version());
                }
                if (needsUpdate) {
                    return new PluginPlan(p, PluginCompat.COMPATIBLE_CURRENT, project, rel, false,
                            "Kompatibel laut Quelle, aber kein Direktdownload (" + project.url() + ")");
                }
                return new PluginPlan(p, PluginCompat.COMPATIBLE_CURRENT, project, rel, false,
                        "Bereits aktuell und kompatibel mit " + targetMc);
            }

            // 2. Kein direkter Treffer fuer targetMc -> pruefen, ob ein anderes Release nur andere MC-Versionen angibt
            Optional<RemoteRelease> fallback = source.latest(project, new ReleaseQuery(channel, targetMc, false, p));
            if (fallback.isPresent()) {
                RemoteRelease rel = fallback.get();
                if (!rel.gameVersions().isEmpty() && !McVersionMatcher.anyMatches(rel.gameVersions(), targetMc)) {
                    return new PluginPlan(p, PluginCompat.KNOWN_INCOMPATIBLE, project, rel, false,
                            "Neuestes Release " + rel.version() + " ist nur fuer " + String.join(", ", rel.gameVersions())
                                    + " ausgewiesen, nicht fuer " + targetMc);
                }
                return new PluginPlan(p, PluginCompat.UNKNOWN_COMPATIBILITY, project, rel, false,
                        "Release " + rel.version() + " hat keine verifizierbaren MC-Daten fuer " + targetMc);
            }
            return new PluginPlan(p, PluginCompat.NO_MATCHING_RELEASE, project, null, false,
                    "Kein passendes Release fuer " + targetMc + " gefunden");
        } catch (IOException e) {
            return new PluginPlan(p, PluginCompat.ERROR, project, null, false, "Abfrage fehlgeschlagen: " + e.getMessage());
        }
    }

    private static boolean isNewerOrDifferent(PluginInfo p, RemoteRelease rel, ConfigManager config) throws IOException {
        if (rel.hashDecides()) {
            String expected = rel.hashes().get("SHA-256");
            return expected != null && !Hashing.sha256(p.jarPath()).equalsIgnoreCase(expected);
        }
        return VersionComparator.isNewer(rel.version(), p.version(), config.unknownOrderAsUpdate());
    }
}
