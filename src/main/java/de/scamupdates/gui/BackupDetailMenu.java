package de.scamupdates.gui;

import de.scamupdates.backup.BackupManager;
import de.scamupdates.backup.ServerBackupManager;
import de.scamupdates.history.HistoryEntry;
import de.scamupdates.security.Perm;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Set;

import static de.scamupdates.messaging.Messages.ph;

/**
 * Detailansicht fuer ein Server-Backup-Snapshot oder Einzelplugin-Backup mit
 * geschuetzter Wiederherstellung und kontrollierter Loeschung.
 */
final class BackupDetailMenu extends Menu {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());

    private final BackupOverviewMenu.Item item;
    private final BackupOverviewMenu.Filter backFilter;
    private final BackupOverviewMenu.Sort backSort;

    BackupDetailMenu(GuiService gui, Player viewer, BackupOverviewMenu.Item item,
                     BackupOverviewMenu.Filter backFilter, BackupOverviewMenu.Sort backSort) {
        super(gui, viewer);
        this.item = item;
        this.backFilter = backFilter;
        this.backSort = backSort;
    }

    @Override protected int rows() { return 5; }

    @Override
    protected Component title() {
        String name = item instanceof BackupOverviewMenu.Item.ServerItem si
                ? si.snapshot().opId()
                : ((BackupOverviewMenu.Item.PluginItem) item).entry().plugin();
        return gui.config().title("backup-detail", ph("name", name));
    }

    @Override
    protected void build() {
        frame();
        set(36, Button.of(gui.config().item("nav-back", Material.ARROW).build(),
                c -> new BackupOverviewMenu(gui, viewer, backFilter, backSort).open()));
        set(40, Button.of(gui.config().item("nav-close", Material.BARRIER).build(),
                c -> viewer.closeInventory()));

        if (item instanceof BackupOverviewMenu.Item.ServerItem si) {
            buildServerDetail(si);
        } else {
            buildPluginDetail((BackupOverviewMenu.Item.PluginItem) item);
        }
    }

    private void buildServerDetail(BackupOverviewMenu.Item.ServerItem si) {
        ServerBackupManager.Snapshot s = si.snapshot();
        String integrity = si.integrity().ok() ? "OK (SHA-256 verifiziert)"
                : "FEHLER: " + String.join(", ", si.integrity().problems());
        set(13, gui.item("backup-detail-info", Material.BOOK,
                ph("title", "Server-Snapshot " + s.opId()),
                ph("type", "Vollstaendiges Server-Backup"),
                ph("id", s.opId()),
                ph("version", s.fromMc() + " (#" + s.fromBuild() + ") -> " + s.targetMc() + " (#" + s.targetBuild() + ")"),
                ph("date", FMT.format(Instant.ofEpochMilli(s.createdAt()))),
                ph("size", BackupOverviewMenu.formatBytes(s.totalSizeBytes())),
                ph("integrity", integrity)).build());

        if (si.integrity().ok() && !s.paperFile().isBlank()) {
            set(20, Button.of(gui.item("backup-restore-all", Material.EMERALD).build(), Perm.RESTORE, c -> {
                viewer.closeInventory();
                gui.plugin().command().confirmOrRunDirect(viewer, "restore", Perm.RESTORE, "server-restore",
                        new TagResolver[]{ph("snapshot", s.opId()), ph("target", s.fromMc() + " #" + s.fromBuild()),
                                ph("paper", s.paperFile()), ph("plugins", s.plugins().size())},
                        () -> gui.plugin().command().executeServerRestore(viewer, s.opId(), true, Set.of()));
            }));
        }
        if (si.integrity().ok() && !s.plugins().isEmpty()) {
            set(22, Button.of(gui.item("backup-restore-plugins", Material.ENCHANTED_BOOK).build(), Perm.RESTORE, c -> {
                viewer.closeInventory();
                gui.plugin().command().confirmOrRunDirect(viewer, "restore", Perm.RESTORE, "server-restore",
                        new TagResolver[]{ph("snapshot", s.opId()), ph("target", s.fromMc()),
                                ph("paper", "nein"), ph("plugins", s.plugins().size())},
                        () -> gui.plugin().command().executeServerRestore(viewer, s.opId(), false, Set.of()));
            }));
        }
        set(24, Button.of(gui.item("backup-delete", Material.RED_CONCRETE).build(), Perm.BACKUP_DELETE, c -> {
            viewer.closeInventory();
            gui.plugin().command().confirmOrRunDirect(viewer, "backup-delete", Perm.BACKUP_DELETE, "server-backup-delete",
                    new TagResolver[]{ph("snapshot", s.opId())},
                    () -> deleteServerSnapshot(s.opId()));
        }));
    }

    private void buildPluginDetail(BackupOverviewMenu.Item.PluginItem pi) {
        BackupManager.Entry e = pi.entry();
        String integrity = pi.integrityOk() ? "OK (SHA-256 verifiziert)" : "Beschaedigt / Datei fehlt";
        set(13, gui.item("backup-detail-info", Material.BOOK,
                ph("title", "Plugin-Backup " + e.plugin()),
                ph("type", "Einzelplugin-Backup"),
                ph("id", e.plugin() + " (" + e.fileName() + ")"),
                ph("version", e.version()),
                ph("date", FMT.format(Instant.ofEpochMilli(e.createdAt()))),
                ph("size", BackupOverviewMenu.formatBytes(pi.sizeBytes())),
                ph("integrity", integrity)).build());

        if (pi.integrityOk()) {
            set(21, Button.of(gui.item("backup-restore-paper", Material.PAPER).build(), Perm.RESTORE, c -> {
                viewer.closeInventory();
                gui.plugin().command().requestRestore(viewer, e.plugin());
            }));
        }
        set(23, Button.of(gui.item("backup-delete", Material.RED_CONCRETE).build(), Perm.BACKUP_DELETE, c -> {
            viewer.closeInventory();
            gui.plugin().command().requestBackupDelete(viewer, e.plugin());
        }));
    }

    private void deleteServerSnapshot(String opId) {
        var handle = gui.plugin().lock().tryAcquire("backup-delete");
        if (handle.isEmpty()) {
            viewer.sendMessage(gui.plugin().messages().render("busy", ph("operation", String.valueOf(gui.plugin().lock().holder()))));
            return;
        }
        gui.plugin().io().submit(() -> {
            try (var h = handle.get()) {
                boolean deleted = gui.plugin().serverBackups().delete(opId);
                if (gui.plugin().config().historyEnabled()) {
                    gui.plugin().history().append(HistoryEntry.of("backup-delete", deleted ? "OK" : "WARN",
                            viewer.getName(), "Server-Backup geloescht: " + opId));
                }
                gui.plugin().runMain(() -> {
                    viewer.sendMessage(gui.plugin().messages().render("backup.deleted", ph("count", deleted ? 1 : 0)));
                    gui.config().sound(viewer, deleted ? "success" : "error");
                });
            } catch (Exception ex) {
                gui.plugin().log().error("Server-Backup-Loeschung fehlgeschlagen", ex);
                gui.plugin().runMain(() -> viewer.sendMessage(gui.plugin().messages().render("backup.delete-failed",
                        ph("error", gui.plugin().log().redact(String.valueOf(ex.getMessage()))))));
            }
        });
    }
}
