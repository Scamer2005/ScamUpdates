# ScamUpdates

Update-Manager für Paper **1.20.x, 1.21.x und 26.x**: erkennt installierte Plugins, sucht Updates (Modrinth, Hangar, SpigotMC/Spiget, GitHub Releases, Jenkins, direkte Links), lädt sie geprüft nach `plugins/update/`, aktualisiert auf Wunsch Paper und Plugins gemeinsam über einen externen Java-17-Helfer, sichert vorab in `plugins/update-backup/` und `plugins/ScamUpdates/server-backups/`, bietet Rollback, Backup- und Einstellungs-GUIs und steuert Neustarts über **Crafty Controller** oder lokal.

> ## Status (bitte lesen)
> Die Schritte 1–4 sind vollständig implementiert. **Schritt 4** ergänzt das **vollständige Serverupdate** (Paper-Zielversion + Plugin-Kompatibilität + gemeinsame Transaktion), den sicheren externen **Paper-JAR-Austausch** (`PaperSwapHelper` mit Linux-/Windows-Startskript oder Crafty `stop_server`/`start_server`), atomare **Server-Backup-Snapshots** (`plugins/ScamUpdates/server-backups/<opId>/`), die **Backup-Übersichts-GUI**, die **Einstellungs-GUI** sowie **Post-Restart-Verifikation** und Recovery.
> **Ehrlicher Teststand:** Sämtliche Kernlogik, API-Parsing, Sicherheitsprüfungen, Snapshot-Backups, Einstellungsvalidierung sowie der externe Swap-Helfer (inkl. echter Kind-JVM mit Warten auf Prozessende, Skript-Relaunch und automatischem Rollback bei Manipulation unter Linux) sind per **JUnit 5** automatisiert getestet. Auf einem echten Live-Server mit realer Crafty-Instanz bzw. Windows-`.bat`-Host noch **nicht** praktisch getestet sind: Live-Menü-/Amboss-Rendering, Live-Crafty-`stop_server`/`start_server` und Live-Windows-Paper-Swap.

## Funktionsübersicht

| Bereich | Stand |
|---|---|
| Versionsbereich **1.20.x, 1.21.x, 26.x** (unbekannte zukünftige Hauptversionen blockiert) | gebaut & per JUnit 5 geprüft |
| Crafty **optional & isoliert** (`crafty.enabled: false` → lokal; Fehler deaktivieren nur Crafty) | umgesetzt & per JUnit 5 (Mock-Server) getestet |
| **Offline-Betrieb (`ACTIVE_OFFLINE`)**: lokale Befehle/Backups/Restore/Neustart/Warteschlange/Zeitpläne/Settings bleiben nutzbar | umgesetzt & per JUnit 5 getestet |
| **Vollständiges Serverupdate (`serverupdate`)**: Paper-Zielwahl, Upgrade/Downgrade-Check, Plugin-Kompatibilitätsprüfung, gemeinsame Transaktion | umgesetzt & per JUnit 5 (Mock-Server + echter Swap-Subprozess) getestet; Live-Server-Shutdown ungetestet |
| **Externer Paper-JAR-Austausch (`PaperSwapHelper`)**: isolierte Java-17-Hilfs-JAR, SHA-256-Prüfung, automatischer Rollback, Skript/Crafty-Neustart | umgesetzt & per Kind-JVM unter Linux getestet; Live-Windows-/Live-Crafty-Host ungetestet |
| **Server-Backup-Snapshots (`server-backups/<opId>/`)** + **Backup-Übersichts-GUI** | umgesetzt & per JUnit 5 getestet; Live-GUI-Optik ungetestet |
| **Einstellungs-GUI (`settings`)**: Kategorien, Toggles, Anvil/Chat-Eingabe, serverseitige Validierung, Secret-Schreibschutz | Validierung/Config-Speicherung per JUnit 5 getestet; Live-GUI-Interaktion ungetestet |
| **Update-Warteschlange (`queue.yml`, `QueueService`)**: Vormerken, Start-/Zyklus-Prüfung, Jetzt aktualisieren/Später/Nicht mehr erinnern | umgesetzt & per JUnit 5 getestet |
| **Einzelplugin-Verwaltung**: Plugin-Bibliothek, Detailansicht, `downloadSingle`, Kandidatenwahl, Ausschluss, Backup-Restore | umgesetzt & per JUnit 5 getestet (ohne Live-GUI) |
| **Geplante & einmalige Neustarts (`restarts.yml`, `RestartCoordinator`)**: `Europe/Berlin` (DST-sicher), Presets, Custom H/M/S, Wiederaufnahme | umgesetzt & per JUnit 5 getestet (ohne Live-GUI) |
| Kompakte `config.yml` (v3), `gui.yml`, Migration, `history.jsonl`, `operations.yml` | gebaut & per JUnit 5 getestet |

Ausführliche Details zum Serverupdate und externen Paper-Swap stehen in [`docs/SERVER-UPDATE.md`](docs/SERVER-UPDATE.md).

## Bauen

Build über den mitgelieferten Gradle-Wrapper (`./gradlew clean test build` unter Linux/macOS bzw. `gradlew.bat clean test build` unter Windows) mit **JDK 25**. Ergebnis: `build/libs/ScamUpdates.jar` (Kopie in `dist/ScamUpdates.jar`). Bytecode-Ziel ist **Java 17** (`options.release = 17`), Abhängigkeit `paper-api:1.21.11-R0.1-SNAPSHOT` (`compileOnly`).

## Version, Java, Linux

* **Unterstützt:** Paper **1.20.x**, **1.21.x** und **26.x**. Ältere Versionen (< 1.20) und unbekannte zukünftige Hauptversionen (z. B. `1.22`, `27.x`) führen **nicht** zum Absturz, werden aber klar als nicht unterstützt markiert und für Serverupdates gesperrt.
* **„Getestet“** wird nur angezeigt, wenn du die Version unter `compat.tested-versions` einträgst. Der Code behauptet von sich aus keine getestete Unterstützung.
* **Versionsabhängiges** ist isoliert: Plugin-Metadaten (`PluginMeta` oder `PluginDescriptionFile`, nur eine Variante wird geladen), Item-Flags (per `valueOf`), Amboss-Text (Reflection auf `AnvilView`/`AnvilInventory`). Gemeinsamer Code greift nie auf `InventoryView` zu (Klasse/Interface-Wechsel in 1.21), sondern vergleicht nur Inventar-Instanzen. `plugin.yml` deklariert `api-version: '1.20'`.
* **Java-Kompatibilität:** Gebaut wird mit **JDK 25**, der erzeugte Bytecode hat jedoch **Java-17-Ziel** (`class file major version 61`), sodass Paper 1.20–1.20.4 (Java 17), Paper 1.20.5–1.21.x (Java 21) und Java-25-Server (`26.x`) gleichermaßen unterstützt werden.
* Linux / Windows: Für den lokalen Neustart und den externen Paper-JAR-Austausch wird ein Startskript (`server-update.start-script`, `spigot.yml` oder eindeutiges `start.sh`/`start.bat`) oder optional Crafty Controller benötigt.

## Crafty Controller optional

* `crafty.enabled: false`: **kein** Fehlerzustand, **keine** Crafty-Verbindung, **keine** API-Anfragen oder Authentifizierungsversuche und **keine** Crafty-Fehlermeldungen. Alle übrigen Plugin-Funktionen bleiben verfügbar; Neustarts (nach Updates und manuell) laufen über den lokalen Minecraft-Befehl `/restart` (`local-restart.command`), sofern korrekt eingerichtet.
* `crafty.enabled: true` (Standard): Verbindung, Server-ID und Token werden beim Start asynchron geprüft; Neustarts laufen über die Crafty-API. Einrichtung: [`docs/CRAFTY.md`](docs/CRAFTY.md).
* **Fehlerhafte Crafty-Konfiguration / Ausfall:** Sind URL, API-Token, Server-ID, Timeout, SSL oder Authentifizierung (`401`/`403`) fehlerhaft oder ist Crafty nicht erreichbar, wird **ausschließlich die Crafty-Integration deaktiviert**. Das Hauptplugin bleibt aktiv (`ACTIVE` bzw. `ACTIVE_OFFLINE`), alle lokalen und Online-Updatefunktionen bleiben nutzbar, und Admins (`scamupdates.notify`) erhalten eine klare Statusmeldung ohne Offenlegung von Zugangsdaten.
* **Wichtig zu `/restart`:** Der lokale Befehl startet nur neu, wenn in der `spigot.yml` unter `settings.restart-script` ein **vorhandenes Skript** steht; sonst fährt er den Server nur herunter. ScamUpdates prüft das beim Start und vor jedem Neustart. Fehlt der Mechanismus: Fehlermeldung in Konsole und an Admins (`scamupdates.notify`), und Updates gelten dann nur als **vorbereitet** (Warnung nach dem Download, Protokolleintrag `WARN`). Ein Neustart wird nie vorgetäuscht.
* `/restart` lädt die Paper-JAR beim neuen Start nur neu, ersetzt sie aber nicht. Für Paper-Versionswechsel braucht es einen Austausch-Mechanismus (Teil des späteren Serverupdate-Abschnitts).
* Internetprüfung und alle Sicherheitsprüfungen sind vollständig unabhängig von Crafty.

## Offline-Betrieb (`ACTIVE_OFFLINE`)

* Fehlende Internetverbindung beim Start oder während des Betriebs deaktiviert ScamUpdates **nicht** pauschal, sondern versetzt es in den Zustand `ACTIVE_OFFLINE`.
* **Offline weiter nutzbar:** `status`, `list` (letzter bekannter Snapshot), `history`, `backup list`, `backup delete` (mit Einmalcode), `restore` (mit Einmalcode), `restart` (lokal oder über lokales Crafty-Ziel), `config reload`, `sources`, `exclude`, `include`, `match`, `pick`, `confirm`/`cancel`/`later` sowie Hauptmenü und Protokoll-GUI.
* **Offline eingeschränkt:** ausschließlich internetabhängige Funktionen (`check`, `download`, Abfrage externer Updatequellen, Online-Prüfung von Paper-Builds).
* **Automatische Erholung:** Ein temporärer Verbindungsausfall beschädigt den Plugin-Zustand nicht dauerhaft. Sobald beim periodischen Takt, beim manuellen `check`/`download` oder bei `/scamupdates config reload` wieder Internet erreichbar ist, wechselt ScamUpdates selbstständig zurück nach `ACTIVE`.

## Menü (GUI)

`/scamupdates` oder `/update` ohne Argumente öffnet das Hauptmenü (nur für Spieler; die Konsole bekommt die Hilfe). Aufbau: Statusleiste (Minecraft-Version mit Kompatibilitätsstatus, Paper-Build und neuester stabiler Build, Pluginanzahl, Updates, Serversteuerung mit Klick „Verbindung prüfen“, Neustart-/Warteschlangen-Status mit aktivem Countdown und nächstem Zeitplan), darunter die 9 Funktionsbereiche:

* **Update-Check:** Schnellprüfung oder detaillierte Prüfung mit Fortschrittsbalken, Abbruch per Barrier-Button und filterbarer Ergebnisliste.
* **Vollständiges Serverupdate (`serverupdate`):** Paper-Zielversion wählen (inkl. Downgrade-/Versionswarnungen), Kompatibilität aller Plugins zur Zielversion prüfen (unbekannte Kompatibilität wird explizit gewarnt), ausgewählte Plugins & neue Paper-JAR gemeinsam laden/stagen und über `PaperSwapHelper` sicher austauschen.
* **Backups (`Backup-Übersichts-GUI`):** Getrennte Ansicht von vorgangsbezogenen **Server-Snapshots** und **Einzelplugin-Backups** mit Größe, Datum, Vorgangs-ID, SHA-256-Integritätsstatus, Filter/Sortierung sowie Detailansicht für Wiederherstellung und Löschen.
* **Einzelplugin-Verwaltung (`Plugin-Bibliothek` & `Detailansicht`):** Alle installierten Plugins mit Version, letzter bekannter Version, Quelle, Status, Kompatibilität und Backup-Info; Seitenwechsel, Amboss-Suche, Statusfilter, Sortierung; pro Plugin Einzelprüfung, Einzeldownload (`downloadSingle`), Kandidatenauswahl (inkl. **Keins davon**), Warteschlangen-Steuerung, Ausschluss/Wiederaufnahme und Backup-Wiederherstellung.
* **Einstellungen (`settings`):** Kategorisierte Bearbeitung der `config.yml`- und `gui.yml`-Optionen per Klick-Toggle oder Amboss-/Chat-Eingabe mit serverseitiger Validierung und Schreibschutz für Geheimnisse/Tokens.
* **Update-Warteschlange:** Dauerhaft vorgemerkte Plugins (`queue.yml`), automatische Prüfung beim Start und bei Update-Checks, Admin-Aktionen **Jetzt aktualisieren**, **Später** (`queue.snooze-minutes`) und **Nicht mehr erinnern**, Mehrdeutigkeits-Auswahl mit **Keins davon**.
* **Geplante Neustarts & Editor:** Wiederkehrende Pläne (`HOURLY`, `DAILY`, `WEEKLY`, `MULTI_DAY`) in `Europe/Berlin` (DST-sicher), Wochentags-Auswahl, Konflikt- und Duplikatprüfung, Aktivieren/Deaktivieren/Löschen.
* **Einmaliger Neustart:** 7 Presets (**Sofort** ohne Warnphase, 10s, 1m, 5m, 10m, 30m, 1h), benutzerdefinierte Eingabe (Stunden/Minuten/Sekunden + Grund) per Amboss mit Live-Vorschau von Dauer und Zielzeit, Abbruch-Button und Bereitschaftsanzeige.
* **Protokoll:** Alle Updates, Serverupdates, Rollbacks, Backup-Löschungen, Warteschlangen-Aktionen, Zeitpläne und Neustarts, sortierbar (neueste, älteste, Probleme zuerst).
* Alle Klicks werden serverseitig auf Pluginzustand, Berechtigung und `click-cooldown-ms` geprüft. Items sind nicht entnehmbar; Drag, Shift-Klick und Zahlentasten sind gesperrt.
* **Items und Köpfe:** Standardmäßig werden Materialien verwendet (Farbstoffe als Statusfarben). Custom-Köpfe sind pro Item über `texture` in der `gui.yml` möglich (Base64 oder `textures.minecraft.net`-URL; andere Hosts werden abgelehnt). Es werden **keine erfundenen Texturwerte** mitgeliefert. Plugin-Icons als Köpfe sind technisch nicht möglich.
* Die Optik wurde nicht gesehen; Anpassungen laufen über `gui.yml` (Titel, Materialien, Namen, Lores, Sounds, Design).

## Einmalcode-Bestätigung

Kritische Aktionen (Downloads/Updates inkl. Einzelupdates und Warteschlangen-Downloads, Wiederherstellung, Backup-Löschung, direkter `/scamupdates restart`-Befehl, Ausschließen/Aufnehmen) brauchen einen zufälligen Code, der an **Spieler und Aktion** gebunden, **einmalig** und zeitlich begrenzt ist (`confirmations.*`). Nicht erforderlich: Update-Check sowie Anlegen, Bearbeiten, Abbrechen oder Sofort-/Countdown-Auslösen von **geplanten und einmaligen Neustarts**.

* `confirmations.method: anvil`: Es öffnet sich ein Amboss-Fenster, der Code steht im Chat und im Papier-Tooltip. Code in das Textfeld tippen, dann auf das **Papier** (linkes Feld oder Ergebnisfeld) klicken. Das Klicken statt „Ergebnis entnehmen“ ist Absicht: sonst bräuchten Spieler im Überlebensmodus Erfahrungslevel. Fenster schließen = abbrechen. Nach `max-attempts` falschen Eingaben wird die Aktion abgebrochen.
* Konsole oder `method: chat`: klickbarer Chat-Token (`/scamupdates confirm <Code>`).
* Fällt das Amboss-Fenster aus (`openAnvil` nicht verfügbar) oder ist `gui.yml: input-method: chat`, wird per Chat eingegeben (Eingabe oder `abbrechen`).
* Der Amboss-Weg nutzt Paper-API-Aufrufe (`HumanEntity#openAnvil`, `PrepareAnvilEvent`), die ich nicht gegen 1.20–1.21.11 verifiziert habe; ob Bedrock-Clients (Geyser) das Fenster bedienen können, ist ungeklärt.
* Abschalten nur über die Config (`confirmations.enabled: false` oder je Aktion).

## Commands

Alle Befehle beginnen mit `/scamupdates` (Alias `/scamu`) oder `/update`; beide verhalten sich identisch.

| Command | Berechtigung | Beschreibung |
|---|---|---|
| (ohne Argument) | `scamupdates.check` | Hauptmenü (Spieler) bzw. Hilfe (Konsole) |
| `help`, `status`, `list [updates\|all] [Seite]`, `match [Plugin]` | `scamupdates.check` | Hilfe, Status, Listen, offene Zuordnungen |
| `check` | `scamupdates.check` | Updates suchen (ohne Bestätigung, mit Wartezeit gegen API-Limits) |
| `download` | `scamupdates.download` | Gefundene Updates laden und vormerken (Einmalcode) |
| `restore <Plugin\|all>` / `restore server <opId> [plugins\|full]` | `scamupdates.restore` | Rollback von Einzelplugins oder Server-Snapshots (Einmalcode) |
| `backup list [Seite]` / `backup delete <Plugin\|all>` / `backup server [list\|delete <opId\|all>]` | `scamupdates.backup` / `scamupdates.backup.delete` | Plugin-Backups und Server-Snapshots anzeigen / löschen (Einmalcode) |
| `restart` | `scamupdates.restart` | Neustart über Crafty oder `/restart`, mit Vorprüfung |
| `serverupdate [plan <MC> [Build]\|start <MC> [Build]]` | `scamupdates.update.server` | Vollständiges Serverupdate-Menü öffnen, planen oder bestätigen & starten |
| `single [check\|update <Plugin>]` | `scamupdates.update.single` | Plugin-Bibliothek öffnen oder einzelnes Plugin prüfen/updaten (Einmalcode bei Download) |
| `queue [list\|add\|remove\|later\|dismiss\|update\|check\|download]` | `scamupdates.queue` | Update-Warteschlange öffnen, verwalten, zurückstellen, entfernen oder laden |
| `schedule [list\|add\|toggle\|remove\|onetime\|cancel]` | `scamupdates.schedule` | Wiederkehrende Pläne & einmalige Neustarts verwalten (ohne Einmalcode) |
| `history` | `scamupdates.history` | Protokoll (Menü bzw. letzte 10 Einträge im Chat) |
| `settings` | `scamupdates.config` | Einstellungs-GUI öffnen |
| `config reload` | `scamupdates.config` | Config und `gui.yml` neu laden, Startprüfungen wiederholen |
| `sources`, `exclude`/`include <Plugin>`, `pick <Plugin> <Nr>` | `scamupdates.sources` | Quellen, Ausschlüsse, Zuordnung |
| `confirm <Code>`, `cancel [Code]`, `later` | – (code-gebunden) | Bestätigen, abbrechen, später |

Berechtigungen im Detail: `scamupdates.check`, `scamupdates.download`, `scamupdates.update.plugins`, `scamupdates.update.single`, `scamupdates.update.server`, `scamupdates.queue`, `scamupdates.schedule`, `scamupdates.restore`, `scamupdates.backup`, `scamupdates.backup.delete`, `scamupdates.restart`, `scamupdates.history`, `scamupdates.config`, `scamupdates.sources`. `scamupdates.admin` (Standard: OP) enthält alle; `scamupdates.notify` steuert Join- und Warteschlangen-Benachrichtigungen sowie Status-/Warnmeldungen (inkl. Hinweise zu fehlgeschlagenen Serverupdates/Rollbacks). Befehle und Menü verwenden dieselben Prüfungen; die Berechtigung wird beim Klick und bei der Einlösung des Codes erneut geprüft. Nur Spieler und die Konsole dürfen Befehle ausführen.

**Alias-Kollision `/update`:** Belegt ein anderes Plugin `/update`, behält dieses den Namen; ScamUpdates warnt im Log, der Alias ist dann als `/scamupdates:update` erreichbar.

## Konfiguration

* `config.yml` (Verhalten, Sicherheit, Quellen, Nachrichten), `gui.yml` (Oberfläche). Kurze Kommentare; ausführliche Erklärungen stehen in dieser README und in `docs/`.
* **Migration:** fehlende Schlüssel werden ergänzt, vorhandene Werte nie verändert. Bei einem Versionswechsel werden die **Kommentare** bestehender Schlüssel durch die neuen, kompakten ersetzt (eigene Kommentare gehen dabei verloren; die Sicherung `config.yml.bak-v<alt>` enthält sie). Eine defekte `gui.yml` führt nicht zum Fehlerzustand, sondern zu Standardwerten plus Logeintrag.
* Schlüssel `yes`/`no` müssen in YAML in Anführungszeichen stehen (sonst Boolean); die `gui.yml` tut das bereits.

## Update-Protokoll und Vorgänge

* `history.jsonl`: Zeit, Aktion, Ergebnis (`OK`/`WARN`/`FAILED`/`INFO`), Auslöser, Minecraft-Ziel, Meldung, Plugin-Details (alt → neu, Status). Geheimnisse (Crafty-Token) werden vor dem Schreiben geschwärzt. Aufbewahrung: `history.retention-days`, `history.max-entries`; Bereinigung beim Start und täglich.
* `operations.yml`: jeder Vorgang hat eine ID und einen Status. Gleicher Typ + Schlüssel kann nicht doppelt laufen. Nach einem Serverneustart werden laufende Vorgänge als `INTERRUPTED` markiert und **nie** fortgesetzt oder doppelt ausgeführt.

## Sicherheit

* **Downloads:** nur HTTPS (`downloads.allow-http: false`), Größen- und Zeitlimit, Temp-Datei außerhalb von `plugins/update`, danach Prüfsummen (SHA-1/256/512 der Quelle; manuell `sha256`) und JAR-Validierung (Magic Bytes, Zip-Slip, `plugin.yml`/`paper-plugin.yml`, Hauptklasse, **Pluginname muss passen**, `api-version` nicht neuer als der Server). Erst danach wird verschoben. Dateinamen werden gegen Path Traversal geprüft; Dateien werden nie ausgeführt oder entpackt. Schlägt ein Schritt fehl, bleiben installierte JAR **und** Backup unverändert.
* **Crafty-Token:** nur im `Authorization`-Header, nie in Logs, Protokoll, `toString()` oder Chat; Crafty-Anfragen folgen keinen Weiterleitungen; SSL-Prüfung standardmäßig an.
* Kein `/reload`, keine Hot-Reloads, keine Konsolenfilter, keine Änderung fremder Plugin-Configs.
* Netzwerk, Downloads und Dateizugriffe laufen nicht auf dem Hauptthread; Bukkit-Aufrufe nur auf dem Hauptthread.

## Update-Vorgang

Bestätigter Download → parallel laden und validieren (`downloads.max-parallel`) → pro Plugin: Backup-Kopie vorbereiten und prüfen → validierte Datei nach `plugins/update/<Dateiname der installierten JAR>` verschieben → Backup ersetzen → Eintrag in `transactions.yml`. Paper/Bukkit übernimmt Dateien aus dem Update-Ordner nur bei **gleichem Dateinamen**; ScamUpdates übernimmt ihn von der installierten Datei. Nach dem Neustart vergleicht eine Prüfung den SHA-256 der installierten JAR mit der vorgemerkten Datei (`APPLIED`/`NOT_APPLIED`/`MISMATCH`, in Log, Protokoll und `status`).

## Backup und Rollback

* `plugins/update-backup/`: pro Plugin **höchstens eine** alte JAR (Originaldateiname), Zuordnung lesbar in `scamupdates-backups.yml`. Config-Ordner werden nie angefasst; gelöscht werden nur verzeichnete Backup-JARs.
* `restore <Plugin>`: validiert die Backup-JAR und legt sie als Update ab; die aktuelle JAR wird zum **neuen Backup** (Tausch, also umkehrbar). `restore all` fragt ebenfalls nach. Ein Plugin mit vorgemerkter Änderung wird gesperrt, bis der Neustart die Änderung übernommen hat.
* **Manuell, falls ScamUpdates nicht lädt:** Server stoppen, JAR aus `plugins/update-backup/` zurück nach `plugins/` kopieren (gleicher Name, ersetzen), starten.

## Updatequellen und Grenzen

Zuordnung: manuelle Config, gespeicherte Zuordnung/Ausschluss, Links in Website/Beschreibung der `plugin.yml`, Namenssuche (Modrinth, Hangar, Spiget; exakter normalisierter Name). **Mehrere Treffer werden nie automatisch gewählt**; Auswahl über `match`/`pick`, inklusive „Keins davon“ (dauerhaft gespeichert, nur eine manuelle Zuordnung in der Config überschreibt das).

* **Modrinth, Hangar:** offizielle APIs (Hangar nur PAPER). **SpigotMC:** über die Community-API Spiget; kostenpflichtige/externe Ressourcen ohne Direktdownload. **GitHub:** Releases (genau ein passendes `.jar`-Asset), Suche nur mit Token. **Jenkins** und **direkter Link:** nur manuell (`direct` braucht `sha256` oder `version`). **GitHub Actions: nicht implementiert** (Artefakt-Downloads verlangen Authentifizierung).
* Es kann nicht jedes Plugin erkannt werden; unbekannte Versionsformate können falsche „kein Update“-Ergebnisse liefern; Abhängigkeiten anderer Plugins werden nicht geprüft.
* **Fremde Update-Meldungen (Abschnitt 4 der Ursprungsvorgabe) werden nicht unterdrückt:** es gibt keine einheitliche Schnittstelle, und jede Integration bräuchte die echten Config-Schlüssel des jeweiligen Plugins.

## Dateien in `plugins/ScamUpdates/`

`config.yml`, `gui.yml`, `matches.yml`, `transactions.yml`, `server-update.yml`, `operations.yml`, `queue.yml`, `restarts.yml`, `history.jsonl`, `notified.yml`, `server-backups/<opId>/`, `swap-helper/<opId>/`, `swap-result-<opId>.properties`, `logs/scamupdates.log`, `logs/swap-helper-<opId>.log`, `tmp/` (wird beim Start geleert).

## Tests

JUnit 5 (`./gradlew test`): Versionsvergleich und Minecraft-Matching, JAR- und Paper-JAR-Validierung (`PaperJarValidator`), Download-Pipeline, Einzelplugin-Update (`checkSingle`, `downloadSingle`, Fehlerschutz, `OperationLock`), vollständiges Serverupdate (`ServerUpdatePlanner`, `ServerUpdateService`, Zielversionen, Kompatibilitätswarnung, Partial-/All-or-nothing-Fehlerbehandlung, Snapshot-Restore), externer `PaperSwapHelper` (als echte Kind-JVM mit Warten auf PID-Ende, Skript-Relaunch, PID-Timeout-Abbruch, manipulierter JAR-Rollback und Crafty-`stdin`-Übergabe ohne Token-Leak), `ServerBackupManager` (atomare Snapshots, Manifest, Integritätsprüfung, Bereinigung, Traversal-Schutz), `PostRestartVerifier` (Plugin- und Serverupdate-Verifikation inkl. Rollback-/Fehlererkennung), Update-Warteschlange, Backup/Staging, Rollback, Bestätigungen, Permissions und Online-/Offline-Befehlstrennung (`CommandPolicy`), `ConnectivityGuard`, `CraftyClient` (inkl. `stop_server`/`start_server`) & `CraftyCoordinator`, Config-Migration (`v1`–`v3`) & Einstellungsvalidierung (`ConfigManager.updateSetting`), Plugin-Index, Zuordnung, Neustart-Vorprüfung, Zeitpläne & DST (`RestartScheduleStore` in `Europe/Berlin`, Konflikte, Presets, benutzerdefinierte H/M/S-Zeit, Warnzeiten & Wiederaufnahme in `RestartCoordinator`), Kompatibilitätsstatus (`1.20.x`, `1.21.x`, `26.x`, Ablehnung unbekannter Hauptversionen), Protokoll, Vorgangsverwaltung, Paper-API-Parsing, lokaler Neustart und GUI-/Config-Ressourcen. Nicht testbar ohne echten Paper-Server bzw. Live-Host: Live-Menü-Rendering, Amboss-Eingabe/Fenster, Live-Crafty-Stopp/Start und Live-Windows-`.bat`-Swap.
