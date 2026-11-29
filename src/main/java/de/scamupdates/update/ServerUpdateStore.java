package de.scamupdates.update;

import de.scamupdates.logging.ScamLog;
import de.scamupdates.utils.AtomicFiles;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Persistiert die laufende bzw. zuletzt ausgefuehrte Serverupdate-Transaktion (Paper + Plugins gemeinsam)
 * in plugins/ScamUpdates/server-update.yml zur Neustart-Verifikation und Recovery.
 */
public final class ServerUpdateStore {

    public enum State {
        PLANNED,
        BACKED_UP,
        STAGED,
        SWAPPING,
        VERIFIED,
        VERIFIED_WITH_WARNINGS,
        VERIFICATION_FAILED,
        SWAP_FAILED,
        ROLLED_BACK
    }

    public record PlannedPlugin(String name, String fromVersion, String toVersion, String outcome, String detail) {}

    public record Transaction(String opId, State state, long createdAt, long updatedAt, String actor,
                              String fromMc, int fromBuild, String targetMc, int targetBuild,
                              String targetPaperFile, String targetPaperSha256,
                              String previousPaperFile, String previousPaperSha256,
                              String backupSnapshotId, String swapResultFile, boolean swapRequired,
                              List<PlannedPlugin> plugins, List<String> expectedActivePlugins, String detail) {

        public boolean isPendingVerification() {
            return state == State.STAGED || state == State.SWAPPING;
        }

        public Transaction withState(State nextState, String nextDetail) {
            return new Transaction(opId, nextState, createdAt, System.currentTimeMillis(), actor,
                    fromMc, fromBuild, targetMc, targetBuild, targetPaperFile, targetPaperSha256,
                    previousPaperFile, previousPaperSha256, backupSnapshotId, swapResultFile, swapRequired,
                    plugins, expectedActivePlugins, nextDetail);
        }
    }

    private final Path file;
    private final ScamLog log;
    private Transaction current;
    private boolean loaded;

    public ServerUpdateStore(Path file, ScamLog log) {
        this.file = file;
        this.log = log;
    }

    public synchronized Optional<Transaction> current() {
        load();
        return Optional.ofNullable(current);
    }

    public synchronized void save(Transaction tx) throws IOException {
        load();
        this.current = tx;
        persist();
    }

    public synchronized void updateState(State next, String detail) throws IOException {
        load();
        if (current == null) return;
        current = current.withState(next, detail);
        persist();
    }

    public synchronized void clear() throws IOException {
        loaded = true;
        current = null;
        Files.deleteIfExists(file);
    }

    private void load() {
        if (loaded) return;
        loaded = true;
        if (!Files.isRegularFile(file)) return;
        YamlConfiguration y = yaml();
        try {
            y.loadFromString(Files.readString(file));
        } catch (IOException | InvalidConfigurationException e) {
            log.error("server-update.yml nicht lesbar", e);
            return;
        }
        String opId = y.getString("op-id", "");
        if (opId.isBlank()) return;
        State state;
        try {
            state = State.valueOf(y.getString("state", "PLANNED"));
        } catch (IllegalArgumentException e) {
            state = State.PLANNED;
        }
        List<PlannedPlugin> plugins = new ArrayList<>();
        ConfigurationSection sec = y.getConfigurationSection("plugins");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                ConfigurationSection s = sec.getConfigurationSection(key);
                if (s == null) continue;
                plugins.add(new PlannedPlugin(
                        s.getString("name", key),
                        s.getString("from", "?"),
                        s.getString("to", "?"),
                        s.getString("outcome", ""),
                        s.getString("detail", "")));
            }
        }
        current = new Transaction(
                opId,
                state,
                y.getLong("created", 0L),
                y.getLong("updated", 0L),
                y.getString("actor", "system"),
                y.getString("from-mc", "?"),
                y.getInt("from-build", -1),
                y.getString("target-mc", "?"),
                y.getInt("target-build", -1),
                y.getString("target-paper-file", ""),
                y.getString("target-paper-sha256", ""),
                y.getString("previous-paper-file", ""),
                y.getString("previous-paper-sha256", ""),
                y.getString("backup-snapshot", ""),
                y.getString("swap-result-file", ""),
                y.getBoolean("swap-required", false),
                List.copyOf(plugins),
                List.copyOf(y.getStringList("expected-active-plugins")),
                y.getString("detail", ""));
    }

    private void persist() throws IOException {
        if (current == null) {
            Files.deleteIfExists(file);
            return;
        }
        Transaction t = current;
        YamlConfiguration y = yaml();
        y.set("op-id", t.opId());
        y.set("state", t.state().name());
        y.set("created", t.createdAt());
        y.set("updated", t.updatedAt());
        y.set("actor", t.actor());
        y.set("from-mc", t.fromMc());
        y.set("from-build", t.fromBuild());
        y.set("target-mc", t.targetMc());
        y.set("target-build", t.targetBuild());
        y.set("target-paper-file", t.targetPaperFile());
        y.set("target-paper-sha256", t.targetPaperSha256());
        y.set("previous-paper-file", t.previousPaperFile());
        y.set("previous-paper-sha256", t.previousPaperSha256());
        y.set("backup-snapshot", t.backupSnapshotId());
        y.set("swap-result-file", t.swapResultFile());
        y.set("swap-required", t.swapRequired());
        y.set("expected-active-plugins", t.expectedActivePlugins());
        y.set("detail", t.detail());
        for (PlannedPlugin p : t.plugins()) {
            String base = "plugins/" + p.name().toLowerCase(Locale.ROOT) + "/";
            y.set(base + "name", p.name());
            y.set(base + "from", p.fromVersion());
            y.set(base + "to", p.toVersion());
            y.set(base + "outcome", p.outcome());
            y.set(base + "detail", p.detail());
        }
        AtomicFiles.writeString(file, y.saveToString());
    }

    private static YamlConfiguration yaml() {
        YamlConfiguration y = new YamlConfiguration();
        y.options().pathSeparator('/');
        return y;
    }
}
