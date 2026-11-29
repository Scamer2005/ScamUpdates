package de.scamupdates.gui;

import de.scamupdates.backup.BackupManager;
import de.scamupdates.backup.ServerBackupManager;
import de.scamupdates.security.Perm;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import static de.scamupdates.messaging.Messages.ph;

/**
 * Backup-Uebersichts-GUI (Teil C): trennt Server-Snapshots und Einzelplugin-Backups klar,
 * zeigt Groesse, Zeitpunkt, Vorgangs-ID und Integritaetsstatus und erlaubt Filter/Sortierung.
 */
final class BackupOverviewMenu extends PagedMenu<BackupOverviewMenu.Item> {

    enum Filter { ALL, SERVER, PLUGIN }
    enum Sort { NEWEST, NAME, SIZE }

    sealed interface Item permits Item.ServerItem, Item.PluginItem {
        long createdAt();
        String sortName();
        long sizeBytes();

        record ServerItem(ServerBackupManager.Snapshot snapshot, ServerBackupManager.IntegrityReport integrity) implements Item {
            @Override public long createdAt() { return snapshot.createdAt(); }
            @Override public String sortName() { return snapshot.opId(); }
            @Override public long sizeBytes() { return snapshot.totalSizeBytes(); }
        }

        record PluginItem(BackupManager.Entry entry, boolean integrityOk, long sizeBytes) implements Item {
            @Override public long createdAt() { return entry.createdAt(); }
            @Override public String sortName() { return entry.plugin(); }
        }
    }

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final Filter filter;
    private final Sort sort;
    private final List<Item> data;

    BackupOverviewMenu(GuiService gui, Player viewer) {
        this(gui, viewer, Filter.ALL, Sort.NEWEST);
    }

    BackupOverviewMenu(GuiService gui, Player viewer, Filter filter, Sort sort) {
        super(gui, viewer);
        this.filter = filter;
        this.sort = sort;
        this.data = loadItems();
    }

    private List<Item> loadItems() {
        List<Item> out = new ArrayList<>();
        if (filter == Filter.ALL || filter == Filter.SERVER) {
            ServerBackupManager sbm = gui.plugin().serverBackups();
            if (sbm != null) {
                for (ServerBackupManager.Snapshot s : sbm.list()) {
                    out.add(new Item.ServerItem(s, sbm.verify(s)));
                }
            }
        }
        if (filter == Filter.ALL || filter == Filter.PLUGIN) {
            BackupManager bm = gui.plugin().backups();
            if (bm != null) {
                for (BackupManager.Entry e : bm.list()) {
                    boolean ok = bm.verify(e);
                    long size = 0L;
                    try { size = Files.size(bm.fileOf(e)); } catch (IOException ignored) {}
                    out.add(new Item.PluginItem(e, ok, size));
                }
            }
        }
        Comparator<Item> cmp = switch (sort) {
            case NEWEST -> Comparator.comparingLong(Item::createdAt).reversed();
            case NAME -> Comparator.comparing(i -> i.sortName().toLowerCase(Locale.ROOT));
            case SIZE -> Comparator.comparingLong(Item::sizeBytes).reversed();
        };
        out.sort(cmp);
        return out;
    }

    @Override protected int rows() { return 6; }

    @Override protected Component title() { return gui.config().title("backups", pageResolvers()); }

    @Override protected List<Item> entries() { return data; }

    @Override
    protected Button button(Item item) {
        if (item instanceof Item.ServerItem si) {
            ServerBackupManager.Snapshot s = si.snapshot();
            String integrity = si.integrity().ok() ? "OK (SHA-256 verifiziert)"
                    : "FEHLER (" + String.join(", ", si.integrity().problems()) + ")";
            String key = si.integrity().ok() ? "backup-server-entry" : "backup-server-broken";
            Material mat = si.integrity().ok() ? Material.ENDER_CHEST : Material.RED_SHULKER_BOX;
            return Button.of(gui.item(key, mat,
                    ph("id", s.opId()),
                    ph("date", FMT.format(Instant.ofEpochMilli(s.createdAt()))),
                    ph("from", s.fromMc() + (s.fromBuild() > 0 ? " #" + s.fromBuild() : "")),
                    ph("target", s.targetMc() + (s.targetBuild() > 0 ? " #" + s.targetBuild() : "")),
                    ph("plugins", s.plugins().size()),
                    ph("size", formatBytes(s.totalSizeBytes())),
                    ph("integrity", integrity)).build(), Perm.BACKUP,
                    c -> new BackupDetailMenu(gui, viewer, si, filter, sort).open());
        }
        Item.PluginItem pi = (Item.PluginItem) item;
        BackupManager.Entry e = pi.entry();
        String integrity = pi.integrityOk() ? "OK (SHA-256 verifiziert)" : "Beschaedigt / Datei fehlt";
        String key = pi.integrityOk() ? "backup-plugin-entry" : "backup-plugin-broken";
        Material mat = pi.integrityOk() ? Material.CHEST : Material.BARRIER;
        return Button.of(gui.item(key, mat,
                ph("plugin", e.plugin()),
                ph("version", e.version()),
                ph("file", e.fileName()),
                ph("size", formatBytes(pi.sizeBytes())),
                ph("date", FMT.format(Instant.ofEpochMilli(e.createdAt()))),
                ph("integrity", integrity)).build(), Perm.BACKUP,
                c -> new BackupDetailMenu(gui, viewer, pi, filter, sort).open());
    }

    @Override protected Button emptyButton() { return Button.display(gui.item("backup-empty", Material.STRUCTURE_VOID).build()); }

    @Override
    protected void extras(List<Item> all) {
        Filter nextFilter = Filter.values()[(filter.ordinal() + 1) % Filter.values().length];
        String filterLabel = gui.config().label("backup-filter-" + filter.name().toLowerCase(Locale.ROOT));
        set(Slots.EXTRA_LEFT, Button.of(gui.item("backup-filter", Material.HOPPER, ph("filter", filterLabel)).build(), Perm.BACKUP,
                c -> new BackupOverviewMenu(gui, viewer, nextFilter, sort).open()));

        Sort nextSort = Sort.values()[(sort.ordinal() + 1) % Sort.values().length];
        String sortLabel = gui.config().label("backup-sort-" + sort.name().toLowerCase(Locale.ROOT));
        set(Slots.EXTRA_RIGHT, Button.of(gui.item("backup-sort", Material.COMPARATOR, ph("sort", sortLabel)).build(), Perm.BACKUP,
                c -> new BackupOverviewMenu(gui, viewer, filter, nextSort).open()));
    }

    @Override protected void back() { gui.openMain(viewer); }

    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
