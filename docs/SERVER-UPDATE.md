# Vollständiges Serverupdate, Server-Backups & Verwaltungs-GUIs

Dieses Dokument beschreibt die Funktionen aus **Schritt 4** von ScamUpdates:

* **Vollständiges Serverupdate** (Paper-JAR + kompatible Plugins gemeinsam aktualisieren)
* **Sicherer externer Paper-JAR-Austausch** (`PaperSwapHelper`, Linux/Windows & optional Crafty)
* **Vorgangsbezogene Server-Backups & Recovery** (`plugins/ScamUpdates/server-backups/`)
* **Backup-Übersichts-GUI** & **Einstellungs-GUI**

> **Wichtiger Praxishinweis:** Die Logik von Planung, Kompatibilitätsanalyse, Download- & SHA-256-Prüfung, Snapshot-Backups, Einstellungsvalidierung und dem externen Swap-Helfer (als echte Kind-JVM unter Linux inkl. Rollback bei Manipulation) wurde mit **JUnit 5** automatisiert getestet. Live-Tests auf einem laufenden Produktiv-Paper-Server (echtes GUI-Rendering, echter Server-Shutdown mit Startskript unter Windows/Linux sowie Live-Crafty-`stop_server`/`start_server`) stehen noch aus und müssen vor dem Produktiveinsatz mit einem Testserver geprüft werden.

---

## 1. Vollständiges Serverupdate (`/scamupdates serverupdate` & GUI)

Das vollständige Serverupdate kombiniert einen optionalen **Paper-Versionswechsel** (innerhalb derselben Minecraft-Version, Upgrade oder optionales Downgrade) mit kompatiblen **Plugin-Updates** in einem nachvollziehbaren Gesamtvorgang.

### Unterstützte Versionen & Zielauswahl

* Offizielle Datenquelle: PaperMC Downloads API **Fill v3** (`https://fill.papermc.io/v3/projects/paper`), ausschließlich **STABLE**-Builds.
* Unterstützte Familien: **Paper 1.20.x**, **1.21.x** und **26.x**.
* Unbekannte zukünftige Versionsfamilien (z. B. `1.22` oder `27.0`) werden **nie** automatisch als unterstützt eingestuft, sondern klar blockiert (`UNSUPPORTED_VERSION`).
* **Downgrades** (`target < current` bzw. älterer Build derselben MC-Version) sind standardmäßig durch `server-update.allow-downgrade: false` gesperrt und warnen auch bei Aktivierung ausdrücklich vor Welt-/Plugin-Schäden.

### Kompatibilitätsprüfung pro Plugin

Vor jeder Änderung analysiert `ServerUpdatePlanner` alle installierten Plugins gegen die gewählte Ziel-Minecraft-Version:

| Status | Bedeutung | Vorauswahl |
|---|---|---|
| `COMPATIBLE_UPDATE` | Quelle liefert passendes Release mit expliziten MC-Daten für die Zielversion | Ja |
| `COMPATIBLE_CURRENT` | Installiertes Plugin passt bereits zur Zielversion | Nein |
| `KNOWN_INCOMPATIBLE` | Quelle weist nur andere MC-Versionen aus | Nein (wird übersprungen) |
| `UNKNOWN_COMPATIBILITY` | Keine Quelle oder keine belastbaren `gameVersions`-Daten | Nein (**explizite Warnung**) |
| `NO_MATCHING_RELEASE` | Kein passendes Release für die Zielversion gefunden | Nein (dokumentiert) |
| `EXCLUDED` / `PENDING_RESTART` | Ausgeschlossen bzw. Neustart steht bereits aus | Nein |

**Grundsatz:** Fehlende Kompatibilitätsdaten werden **niemals** als bestätigte Kompatibilität dargestellt. Bei unbekannter Kompatibilität, Inkompatibilitäten, ungetesteter Zielversion (`compat.tested-versions`) oder Downgrade ist vor der Ausführung eine ausdrückliche Bestätigung (standardmäßig per **Einmalcode**) erforderlich.

Einzelne fehlerhafte Plugins brechen den Gesamtvorgang standardmäßig nicht unkontrolliert ab, sondern werden sauber als `SKIPPED_ERROR` in Vorgangsstatus und `history.jsonl` protokolliert (mit `downloads.all-or-nothing: true` führt jeder Plugin-Fehler zum sauberen Abbruch vor jedem Eingriff).

---

## 2. Externer Paper-JAR-Austausch (`PaperSwapHelper`)

Eine laufende Paper-JAR kann im laufenden Serverprozess nicht sicher durch das Plugin selbst ersetzt werden; ein normales `/restart` startet außerdem nur dieselbe JAR neu. Deshalb verwendet ScamUpdates eine isolierte, reine Java-17-Hilfs-JAR (`plugins/ScamUpdates/swap-helper/<opId>/swap-helper.jar`).

### Start-Voraussetzungen

Vor jedem Plan mit Paper-Wechsel prüft `SwapLauncher.checkReadiness(...)` streng:

1. **Laufende Paper-JAR eindeutig identifizierbar** (innerhalb des Serververzeichnisses; ohne `..`-Ausbruch):
   * optional explizit via `server-update.paper-jar` (z. B. `"paper.jar"`),
   * sonst aus den Argumenten des Startskripts (`-jar <datei>`),
   * sonst über die Server-CodeSource (`Bukkit.getServer().getClass()...`) oder eine eindeutige `paper*.jar` im Server-Root.
2. **Eindeutiger Neustart-Mechanismus:**
   * **Ohne Crafty (`crafty.enabled: false`):**
     * `server-update.start-script` (inkl. optionaler Argumente), sonst `spigot.yml -> settings.restart-script`, sonst eindeutige Standarddatei im Serververzeichnis:
       * **Linux:** `start.sh` oder `run.sh` (muss ausführbar / `chmod +x` sein).
       * **Windows:** `start.bat`, `start.cmd`, `run.bat` oder `run.cmd`.
     * Liegen mehrere Standard-Skripte vor oder existiert kein Skript, bricht die Vorprüfung kontrolliert mit Fehlermeldung ab.
   * **Mit Crafty (`crafty.enabled: true`):**
     * `crafty.restart.enabled: true`, vollständige Crafty-Konfiguration und aktive Crafty-Verbindung nötig.
     * Der Crafty-Token wird ausschließlich über **stdin** an den externen Helfer übergeben — niemals als CLI-Argument, Umgebungsvariable, Log-Eintrag oder Datei auf Festplatte.

> **Kein Vortäuschen:** Kann entweder die laufende Paper-JAR oder der Startmechanismus nicht sicher bestimmt werden, verweigert ScamUpdates den Swap-Vorgang vor jeder Dateiänderung.

### Ablauf von Download, Swap und Rollback

1. **Server-Backup-Snapshot** anlegen (siehe Abschnitt 3) und SHA-256 verifizieren.
2. Neue Paper-JAR herunterladen und mit `PaperJarValidator` prüfen:
   * Magic Bytes (`PK`), gültiges ZIP/JAR ohne Zip-Slip-Pfade,
   * echte Paper-/Paperclip-Struktur (lehnt HTML-Fehlerseiten und normale Plugin-JARs ab),
   * exakte **SHA-256-Prüfsumme** gegen die Paper-API-Antwort.
3. Ausgewählte Plugins nach `plugins/update/` stagen + Einzel-Backups anlegen.
4. `server-update.yml` persistent im Status `SWAPPING` sichern und `swap-helper.jar` starten.
5. Server kontrolliert herunterfahren (`CraftyClient.stopServer()` bzw. `Bukkit.shutdown()`).
6. Der externe Helfer wartet über Java `ProcessHandle` bis zur eingestellten Frist (`server-update.swap-wait-seconds`, Standard `120` Sekunden) auf das **vollständige Beenden** der Server-PID.
   * Verstreicht das Timeout und der Server läuft noch: sauberer Abbruch (`PID_TIMEOUT`), aktive Paper-JAR bleibt **unverändert**.
7. Helfer prüft SHA-256 der neuen Paper-JAR erneut, sichert/prüft die alte Paper-JAR, ersetzt die Ziel-JAR atomar und prüft die neue SHA-256 nach dem Ersetzen.
   * **Bei Fehler:** automatisches Zurückkopieren der gesicherten alten Paper-JAR (`SWAP_FAILED_ROLLED_BACK`) vor dem Neustart.
8. Neustart über das geprüfte Startskript (Linux/Windows) bzw. `CraftyClient.startServer()`.
9. Ergebnisprotokoll in `plugins/ScamUpdates/swap-result-<opId>.properties` und Log in `plugins/ScamUpdates/logs/swap-helper-<opId>.log`.

### Prüfung nach dem Neustart

Beim Hochfahren prüft `PostRestartVerifier.verifyServerUpdate(...)` automatisch:

* Ergebnisdatei des Swap-Helfers (`SUCCESS`, `SWAP_FAILED_ROLLED_BACK`, `PID_TIMEOUT`, `FAILED`),
* tatsächliche Minecraft-Version & Paper-Build gegen die Zielvorgabe,
* Plugin-Transaktionen (`APPLIED` / `NOT_APPLIED` / `MISMATCH`).

Bei Fehlern oder einem automatischen Rollback wird ein `FAILED`/`WARN`-Eintrag in `history.jsonl` geschrieben, die Konsole gewarnt und jeder Online-Admin (`scamupdates.notify`) beim Start sowie beim Join informiert.

---

## 3. Vollständige Server-Backups & Wiederherstellung

Vor jedem Serverupdate legt `ServerBackupManager` einen atomaren Snapshot in folgendem Ordner an:

```
plugins/ScamUpdates/server-backups/<opId>/
├── manifest.yml      # op-id, Zeitpunkt, Akteur, von/nach MC+Build, Dateiliste, SHA-256-Hashes
├── paper/
│   └── paper.jar     # gesicherte Paper-JAR
└── plugins/
    └── *.jar         # Kopien aller zum Zeitpunkt installierten Plugin-JARs
```

* **Plugin-Konfigurationsordner** (`plugins/<Plugin>/...`) werden **niemals** überschrieben oder gelöscht.
* Aufbewahrung über `backup.max-server-snapshots` (Standard `5`).
* Einzelplugin-Backups unter `plugins/update-backup/` bleiben parallel für schnelle Einzel-Rollbacks erhalten.

### Wiederherstellung

* **Im Plugin (GUI oder CLI):**
  * GUI: **Hauptmenü -> Backups** -> Server-Snapshot öffnen -> **Nur Plugins wiederherstellen** oder **Paper + Plugins wiederherstellen** (mit Einmalcode-Bestätigung).
  * CLI: `/scamupdates restore server <opId> [plugins|full]`
* **Manuelles Notfall-Recovery (falls der Server nach einem fehlgeschlagenen Update nicht mehr startet):**
  1. Serverprozess vollständig stoppen.
  2. Den gewünschten Snapshot unter `plugins/ScamUpdates/server-backups/<opId>/` wählen und `manifest.yml` prüfen.
  3. `paper/<paper-jar>` aus dem Snapshot zurück in das Server-Hauptverzeichnis kopieren (als aktuelle Paper-JAR ersetzen).
  4. Bei Bedarf die JARs aus `plugins/*.jar` des Snapshots nach `plugins/` kopieren (Plugin-Datenordner nicht löschen!) und eventuelle Reste in `plugins/update/` leeren.
  5. Server normal starten.

---

## 4. Backup-Übersichts-GUI & Einstellungs-GUI

### Backup-Übersichts-GUI (`scamupdates.backup` / `scamupdates.restore` / `scamupdates.backup.delete`)

* Öffnen über **Hauptmenü -> Backups**.
* Trennt Server-Snapshots (`ENDER_CHEST`) und Einzelplugin-Backups (`CHEST`) übersichtlich.
* Filterbar (**Alle**, **Server-Snapshots**, **Plugin-Backups**) und sortierbar (**Neueste**, **Name**, **Größe**).
* Zeigt Vorgangs-ID / Pluginname, Zeitpunkt, Dateigröße und Integritätsstatus (`OK (SHA-256 verifiziert)` bzw. Fehler).
* Detailansicht mit geschütztem **Wiederherstellen** (`Perm.RESTORE`) und **Löschen** (`Perm.BACKUP_DELETE` + Einmalcode).

### Einstellungs-GUI (`scamupdates.config`, `/scamupdates settings`)

* Kategorien: **Allgemein & GUI**, **Update-Verhalten**, **Sicherheit & Backups**, **Neustarts & Warteschlange**, **Crafty & Serverupdate**.
* Boolean- und Enum-Werte werden per Klick umgeschaltet; Zahlen- und String-Werte nutzen die Amboss- oder Chat-Eingabe.
* Jede Änderung wird serverseitig validiert (`ConfigManager.updateSetting` / `GuiConfig.updateGeneralSetting`) und atomar gespeichert; ungültige Bereiche oder Pfad-Traversal werden mit Begründung abgewiesen.
* Kritische Schalter (z. B. `confirmations.enabled`, `downloads.allow-http`, `server-update.allow-downgrade`, `crafty.connection.verify-ssl`, `behavior.default-channel`) verlangen standardmäßig eine Einmalcode-Bestätigung (`confirmations.actions.settings-critical`).
* **Geheimnisschutz:** `crafty.connection.api-token`, `sources.github.token`, SSL-Zertifikatspfade und manuelle `plugins:`-Zuordnungen sind im GUI schreibgeschützt bzw. maskiert und lassen sich ausschließlich direkt in der `config.yml` pflegen.
