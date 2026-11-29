package de.scamupdates.gui;

import de.scamupdates.config.ConfigManager;
import de.scamupdates.model.Channel;
import de.scamupdates.security.Perm;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static de.scamupdates.messaging.Messages.ph;

/**
 * Kategorisierte Einstellungs-GUI (Teil D):
 * Schalter & Enums per Klick, Zahlen-/Textwerte ueber Amboss/Chat mit Live-Validierung,
 * kritische Aenderungen mit Bestaetigungscode, sensible Tokens strikt schreibgeschuetzt.
 */
final class SettingsMenu extends PagedMenu<SettingsMenu.Option> {

    enum Category {
        OVERVIEW("Uebersicht"),
        UPDATES("Updates & Pruefungen"),
        PAPER("Paper & Serverupdates"),
        BACKUPS("Backups & Grenzen"),
        RESTARTS("Neustarts & Queue"),
        CRAFTY("Crafty-Integration"),
        SECURITY("Sicherheit & Hinweise"),
        GUI("GUI-Verhalten");

        final String label;
        Category(String label) { this.label = label; }
    }

    enum Kind { CATEGORY, BOOLEAN, INT, STRING, ENUM, READONLY }

    record Option(String label, String path, Kind kind, String description,
                  List<String> enumValues, boolean critical, boolean guiConfigKey) {}

    private final Category category;

    SettingsMenu(GuiService gui, Player viewer) {
        this(gui, viewer, Category.OVERVIEW);
    }

    SettingsMenu(GuiService gui, Player viewer, Category category) {
        super(gui, viewer);
        this.category = category;
    }

    @Override protected int rows() { return 6; }

    @Override protected Component title() { return gui.config().title("settings", ph("category", category.label)); }

    @Override
    protected List<Option> entries() {
        List<Option> out = new ArrayList<>();
        switch (category) {
            case OVERVIEW -> {
                out.add(cat("UPDATES", "Updates & Pruefungen", "Updateverhalten, Auto-Checks, Kanal & Downloads"));
                out.add(cat("PAPER", "Paper & Serverupdates", "Serverupdates, Kompatibilitaetswarnung & Swap-Helfer"));
                out.add(cat("BACKUPS", "Backups & Grenzen", "Server-Backup-Aufbewahrung & Download-Limits"));
                out.add(cat("RESTARTS", "Neustarts & Warteschlange", "Lokaler Neustart, Zeitplan, Zeitzone & Queue"));
                out.add(cat("CRAFTY", "Crafty-Integration", "Crafty-Steuerung (API-Token bleibt geschuetzt)"));
                out.add(cat("SECURITY", "Sicherheit & Hinweise", "Einmalcodes, Join-Hinweise & Protokoll"));
                out.add(cat("GUI", "GUI-Verhalten", "Aktualisierungsrate, Eingabemethode & Animationen"));
            }
            case UPDATES -> {
                out.add(boolOpt("Start-Check", "behavior.check-on-start", "Automatisch nach Updates pruefen beim Serverstart", false));
                out.add(intOpt("Check-Intervall (Min)", "behavior.check-interval-minutes", "0 = aus, sonst Minuten zwischen Auto-Checks (0..100000)", false));
                out.add(intOpt("Check-Cooldown (Sek)", "behavior.check-cooldown-seconds", "Wartezeit zwischen manuellen Checks (0..86400)", false));
                out.add(boolOpt("Parallele Checks erlauben", "behavior.allow-multiple-checks", "Ignoriert Cooldown zwischen manuellen Checks", false));
                out.add(enumOpt("Standard-Kanal", "behavior.default-channel", "Bevorzugter Release-Kanal", List.of("stable", "beta", "development"), false));
                out.add(boolOpt("MC-Match verlangen", "behavior.require-minecraft-match", "Nur Releases passend zur Minecraft-Version laden", false));
                out.add(boolOpt("Unbekannte Version als Update", "behavior.treat-unknown-version-order-as-update", "Vorsicht bei fehlendem Versionsvergleich", true));
                out.add(intOpt("Seitenlaenge (Chat)", "behavior.page-size", "Eintraege pro Chat-Seite (1..50)", false));
                out.add(intOpt("Parallele Downloads", "downloads.max-parallel", "Gleichzeitige Downloads (1..8)", false));
                out.add(boolOpt("Pruefsumme erzwingen", "downloads.require-checksum", "Lehnt Downloads ohne Hash ab", true));
                out.add(boolOpt("All-or-Nothing", "downloads.all-or-nothing", "Bei Einzelfehler kompletten Download abbrechen", true));
            }
            case PAPER -> {
                out.add(boolOpt("Serverupdates aktiv", "server-update.enabled", "Erlaubt vollstaendige Serverupdates (Paper + Plugins)", true));
                out.add(boolOpt("Bei Ungetestet warnen", "compat.warn-on-untested", "Warnt bei unterstuetzten, nicht getesteten Versionen", false));
                out.add(boolOpt("Downgrades erlauben", "server-update.allow-downgrade", "Erlaubt aeltere Zielversionen nach Bestaetigung", true));
                out.add(intOpt("Swap-Wartezeit (Sek)", "server-update.swap-wait-seconds", "Max. Wartezeit auf PID-Exit (10..600)", false));
                out.add(strOpt("Paper-JAR Pfad", "server-update.paper-jar", "Relativer Pfad im Server-Root (leer = automatisch)", true));
                out.add(strOpt("Startskript", "server-update.start-script", "Relatives Startskript fuer lokalen Swap-Neustart", true));
            }
            case BACKUPS -> {
                out.add(intOpt("Max. Server-Snapshots", "backup.max-server-snapshots", "Aufbewahrte Server-Backups (1..50)", false));
                out.add(intOpt("Max. Download (MB)", "downloads.max-size-mb", "Maximale Dateigroesse pro Download (1..2048)", false));
                out.add(intOpt("Download-Timeout (Sek)", "downloads.timeout-seconds", "Zeitlimit pro Download (5..3600)", false));
                out.add(intOpt("Protokoll-Tage", "history.retention-days", "Aufbewahrungsdauer history.jsonl (0..3650)", false));
                out.add(intOpt("Protokoll-Limit", "history.max-entries", "Max. Eintraege in history.jsonl (10..100000)", false));
            }
            case RESTARTS -> {
                out.add(boolOpt("Geplante Neustarts", "restarts.enabled", "Aktiviert Zeitplaene & Countdowns", false));
                out.add(strOpt("Zeitzone", "restarts.timezone", "IANA-Zeitzone (z. B. Europe/Berlin)", false));
                out.add(strOpt("Lokaler Restart-Befehl", "local-restart.command", "Befehl bei deaktiviertem Crafty (Standard: restart)", true));
                out.add(intOpt("Queue-Snooze (Min)", "queue.snooze-minutes", "Pausenzeit fuer 'Spaeter' (1..10080)", false));
                out.add(boolOpt("Queue-Hinweis beim Join", "queue.notify-on-join", "Benachrichtigt Admins bei Beitritt ueber Warteschlange", false));
            }
            case CRAFTY -> {
                out.add(boolOpt("Crafty aktiv", "crafty.enabled", "Schaltet Crafty Controller ein oder aus", true));
                out.add(strOpt("Crafty Base-URL", "crafty.connection.base-url", "HTTPS-Adresse der Crafty-Instanz", true));
                out.add(strOpt("Crafty Server-ID", "crafty.connection.server-id", "ID des Servers in Crafty", true));
                out.add(readonlyOpt("Crafty API-Token", "crafty.connection.api-token", "Aus Sicherheitsgruenden nur direkt in config.yml aenderbar"));
                out.add(intOpt("Crafty Timeout (ms)", "crafty.connection.timeout", "Verbindungstimeout in ms (1000..120000)", false));
                out.add(boolOpt("SSL pruefen", "crafty.connection.verify-ssl", "TLS-Zertifikat pruefen (empfohlen)", true));
                out.add(boolOpt("HTTP erlauben", "crafty.connection.allow-http", "Unsicheres http:// freigeben (nicht empfohlen)", true));
                out.add(boolOpt("Crafty-Neustarts erlauben", "crafty.restart.enabled", "Neustarts ueber Crafty freigeben", true));
                out.add(boolOpt("Nur mit Updates neu starten", "crafty.restart.require-pending-updates", "Neustart nur bei vorgemerkten Updates", false));
            }
            case SECURITY -> {
                out.add(boolOpt("Bestaetigungen aktiv", "confirmations.enabled", "Schuetzt kritische Aktionen per Einmalcode", true));
                out.add(enumOpt("Bestaetigungsmethode", "confirmations.method", "Amboss-Eingabe oder Chat-Token", List.of("anvil", "chat"), false));
                out.add(intOpt("Code-Laenge", "confirmations.code-length", "Zeichenlaenge des Einmalcodes (4..12)", false));
                out.add(intOpt("Code-Gueltigkeit (Sek)", "confirmations.timeout-seconds", "Ablaufzeit der Bestaetigung (5..600)", false));
                out.add(boolOpt("Join-Hinweise aktiv", "notifications.enabled", "Update-Hinweise fuer Admins beim Beitritt", false));
                out.add(enumOpt("Hinweis-Modus", "notifications.mode", "Wann Admins erneut informiert werden", List.of("once-per-update-set", "once-ever-until-reset"), false));
                out.add(intOpt("Erneut erinnern (Min)", "notifications.renotify-after-minutes", "0 = nicht wiederholen (0..525600)", false));
                out.add(boolOpt("Debug-Logging", "general.debug", "Erweiterte technische Diagnose-Ausgaben", false));
                out.add(readonlyOpt("GitHub Token", "sources.github.token", "Aus Sicherheitsgruenden nur direkt in config.yml aenderbar"));
            }
            case GUI -> {
                out.add(guiBoolOpt("GUI aktiv", "enabled", "Schaltet Inventar-Menues ein oder aus", true));
                out.add(guiBoolOpt("Animationen", "animations", "Animierte Fortschrittsanzeigen", false));
                out.add(guiEnumOpt("Eingabemethode", "input-method", "Amboss-Fenster oder Chat-Eingabe fuer Textprompts", List.of("anvil", "chat"), false));
                out.add(guiIntOpt("Refresh-Ticks", "refresh-ticks", "Aktualisierungsintervall offener Menues (2..200)", false));
                out.add(guiIntOpt("Klick-Cooldown (ms)", "click-cooldown-ms", "Schutz gegen Doppelklicks (0..2000)", false));
                out.add(guiIntOpt("Chat-Timeout (Sek)", "chat-input-timeout-seconds", "Zeitlimit fuer Chat-Eingaben (5..600)", false));
            }
        }
        return out;
    }

    private Option cat(String enumName, String label, String desc) {
        return new Option(label, enumName, Kind.CATEGORY, desc, List.of(), false, false);
    }
    private Option boolOpt(String l, String p, String d, boolean crit) { return new Option(l, p, Kind.BOOLEAN, d, List.of(), crit, false); }
    private Option intOpt(String l, String p, String d, boolean crit) { return new Option(l, p, Kind.INT, d, List.of(), crit, false); }
    private Option strOpt(String l, String p, String d, boolean crit) { return new Option(l, p, Kind.STRING, d, List.of(), crit, false); }
    private Option enumOpt(String l, String p, String d, List<String> vals, boolean crit) { return new Option(l, p, Kind.ENUM, d, vals, crit, false); }
    private Option readonlyOpt(String l, String p, String d) { return new Option(l, p, Kind.READONLY, d, List.of(), false, false); }
    private Option guiBoolOpt(String l, String p, String d, boolean crit) { return new Option(l, p, Kind.BOOLEAN, d, List.of(), crit, true); }
    private Option guiIntOpt(String l, String p, String d, boolean crit) { return new Option(l, p, Kind.INT, d, List.of(), crit, true); }
    private Option guiEnumOpt(String l, String p, String d, List<String> vals, boolean crit) { return new Option(l, p, Kind.ENUM, d, vals, crit, true); }

    @Override
    protected Button button(Option opt) {
        if (opt.kind() == Kind.CATEGORY) {
            Category next = Category.valueOf(opt.path());
            return Button.of(gui.item("settings-cat", Material.BOOK,
                    ph("category", opt.label()), ph("description", opt.description())).build(), Perm.CONFIG,
                    c -> new SettingsMenu(gui, viewer, next).open());
        }
        if (opt.kind() == Kind.READONLY) {
            return Button.of(gui.item("settings-readonly", Material.IRON_BARS,
                    ph("label", opt.label()), ph("path", opt.path()),
                    ph("value", "*** (geschuetzt)"), ph("description", opt.description())).build(), Perm.CONFIG,
                    c -> viewer.sendMessage(gui.plugin().messages().render("settings.protected")));
        }

        Object current = currentValue(opt);
        if (opt.kind() == Kind.BOOLEAN) {
            boolean state = Boolean.TRUE.equals(current);
            String key = state ? "settings-toggle-on" : "settings-toggle-off";
            Material mat = state ? Material.LIME_DYE : Material.GRAY_DYE;
            return Button.of(gui.item(key, mat, ph("label", opt.label()), ph("path", opt.path()),
                    ph("description", opt.description())).build(), Perm.CONFIG, c -> applyChange(opt, !state));
        }
        if (opt.kind() == Kind.ENUM) {
            String curStr = current == null ? opt.enumValues().get(0) : current.toString().toLowerCase(Locale.ROOT);
            int idx = opt.enumValues().indexOf(curStr);
            String nextVal = opt.enumValues().get((idx + 1) % opt.enumValues().size());
            return Button.of(gui.item("settings-enum", Material.REPEATER,
                    ph("label", opt.label()), ph("path", opt.path()), ph("value", curStr),
                    ph("description", opt.description())).build(), Perm.CONFIG, c -> applyChange(opt, nextVal));
        }
        String valText = current == null || current.toString().isBlank() ? "(leer)" : current.toString();
        return Button.of(gui.item("settings-value", Material.PAPER,
                ph("label", opt.label()), ph("path", opt.path()), ph("value", valText),
                ph("description", opt.description())).build(), Perm.CONFIG, c -> promptValue(opt, current));
    }

    private Object currentValue(Option opt) {
        if (opt.guiConfigKey()) {
            return switch (opt.path()) {
                case "enabled" -> gui.config().enabled();
                case "animations" -> gui.config().animations();
                case "input-method" -> gui.config().inputMethod();
                case "refresh-ticks" -> gui.config().refreshTicks();
                case "click-cooldown-ms" -> gui.config().clickCooldownMs();
                case "chat-input-timeout-seconds" -> gui.config().chatTimeoutSeconds();
                default -> "";
            };
        }
        return gui.plugin().config().raw(opt.path());
    }

    private void promptValue(Option opt, Object current) {
        String label = gui.plugin().messages().plain(gui.config().text("text.settings.value-prompt", ph("label", opt.label())));
        String initial = current == null ? "" : current.toString();
        gui.ask(viewer, gui.simplePrompt(label, initial,
                in -> {
                    if (opt.kind() == Kind.INT) {
                        try { Integer.parseInt(in == null ? "" : in.trim()); }
                        catch (NumberFormatException e) {
                            return Optional.of(gui.plugin().messages().render("settings.rejected", ph("reason", "Ganze Zahl erwartet")));
                        }
                    }
                    return Optional.empty();
                },
                in -> {
                    Object parsed = opt.kind() == Kind.INT ? Integer.parseInt(in.trim()) : (in == null ? "" : in.trim());
                    applyChange(opt, parsed);
                    if (!opt.critical()) open();
                },
                this::open));
    }

    private void applyChange(Option opt, Object newValue) {
        if (opt.critical()) {
            viewer.closeInventory();
            gui.plugin().command().confirmOrRunDirect(viewer, "settings-critical", Perm.CONFIG, "settings-critical",
                    new TagResolver[]{ph("setting", opt.path()), ph("value", String.valueOf(newValue))},
                    () -> commitSetting(opt, newValue));
            return;
        }
        commitSetting(opt, newValue);
        if (isViewing()) render();
    }

    private void commitSetting(Option opt, Object newValue) {
        ConfigManager.UpdateResult res = opt.guiConfigKey()
                ? gui.config().updateGeneralSetting(opt.path(), newValue)
                : gui.plugin().config().updateSetting(opt.path(), newValue);
        if (!res.ok()) {
            viewer.sendMessage(gui.plugin().messages().render("settings.rejected", ph("reason", String.join("; ", res.problems()))));
            gui.config().sound(viewer, "error");
            return;
        }
        if (!opt.guiConfigKey()) {
            gui.plugin().onConfigUpdated(opt.path());
        }
        viewer.sendMessage(gui.plugin().messages().render(res.restartRequired() ? "settings.saved-restart" : "settings.saved",
                ph("setting", opt.label()), ph("value", String.valueOf(newValue))));
        gui.config().sound(viewer, "success");
    }

    @Override protected Button emptyButton() { return Button.display(gui.item("lib-empty", Material.STRUCTURE_VOID).build()); }

    @Override
    protected void back() {
        if (category == Category.OVERVIEW) gui.openMain(viewer);
        else new SettingsMenu(gui, viewer, Category.OVERVIEW).open();
    }
}
