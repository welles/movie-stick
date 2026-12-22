# Entscheidungen

Was sich während der Umsetzung entschieden hat und nicht schon in der [Spezifikation](spec.md) steht.

## Gerüst

- **Ein Server-Projekt** (`MovieStick.Server`) statt Modulen wie in notes-app: Der Dienst ist klein, eine Aufteilung lohnt sich erst, wenn sie gebraucht wird.
- **Android ohne Kotlin Multiplatform**: nur ein Modul `app` mit Jetpack Compose aus der AndroidX-BOM, kein Desktop-Client (Spec 11).
- **Compose BOM 2026.09.00** statt der neuesten (2026.12.00): Diese verlangt `compileSdk` 37.1, Dev-Shell und CI haben wie notes-app Plattform 37.0.
- **`minSdk` 30** (Android 11): dauerhafter Ordnerzugriff auf USB-Sticks über das Storage Access Framework funktioniert ab da verlässlich; Tablet (Android 14) und aktuelle Handys liegen weit darüber.
- **Server-Adresse als `BuildConfig.DEFAULT_SERVER_URL`** (`http://10.0.5.5:50230`), in den Einstellungen überschreibbar.

## Anmeldung und Katalog (Schritt 2)

- **Jellyfin-Client mit dem Token des Geräts**: Jede Abfrage läuft mit dem Jellyfin-Token, das bei der Anmeldung des Geräts entstanden ist; Werte im `MediaBrowser`-Header sind URL-kodiert (am echten Server geprüft: „Test Gerät“ kommt richtig an).
- **Erneute Anmeldung derselben Installation** ersetzt den Eintrag des Geräts samt Token; das alte Token gilt dann nicht mehr. Meldet sie sich mit einem anderen Konto an, beendet der Server die Jellyfin-Sitzung des alten Kontos und legt das Gerät neu an (nichts vom alten Konto geht über).
- **Quick-Connect-Anfragen nur im Speicher**, höchstens 10 Minuten; das Geheimnis von Jellyfin verlässt den Server nie. Nach einem Neustart fängt die App mit einem neuen Code an.
- **Fehlercodes für die App**: `not_logged_in`, `invalid_credentials`, `jellyfin_session_ended` (Gerät in Jellyfin gelöscht → hier abgemeldet); auch 403 von Jellyfin (Konto gesperrt) meldet das Gerät ab, `jellyfin_unavailable` (502), `quick_connect_disabled`, `too_many_attempts` (429), jeweils mit deutscher Meldung.
- **Katalog über Item-Typen statt Bibliotheken**: `IncludeItemTypes=Movie|Series|BoxSet` mit `Recursive=true` findet genau, was das Konto sieht, ohne die Bibliotheken zu kennen.
- **Sortierung**: `name` (Standard), `added` (zuletzt hinzugefügt), `year`; bei `added` und `year` gleichrangige Titel A–Z (eine Reihenfolge pro Sortierschlüssel, am Server geprüft). Seitenweise mit `start`/`limit` (höchstens 300).
- **Staffeln zählen nur vorhandene Folgen** (`IsMissing=false`); leere Staffeln entfallen.
- **Jede Bildanfrage fragt Jellyfin zuerst nach dem Eintrag** (mit dem Token des Geräts): Was das Konto nicht sieht, gibt es auch aus dem Cache nicht, und eine beendete Sitzung endet auch hier. Kostet eine schnelle Abfrage pro Bild im LAN.
- **Bilder** als JPEG in 100-px-Breitenstufen (100–1920). Auf Platte (`<Cache>/images`, Bild-Tag im Namen, `immutable`) kommt nur ein Bild, dessen Tag der aktuelle in Jellyfin ist; ohne oder mit veraltetem Tag liefert der Server das aktuelle Bild ungespeichert (eine Stunde Browser-Cache). So füllen erfundene Tags den Cache nicht, und ein geändertes Poster erscheint. Bilder brauchen das Geräte-Token wie alles andere.
- **Originalsprache**: Jellyfin 12.4 liefert `OriginalLanguage`; die Spec nutzt sie jetzt für „Original“ (4.2).
- **Relative Pfade** in der Konfiguration (lokale Entwicklung) werden beim Start absolut gemacht. Lokal immer mit dem Launch-Profil starten (`dotnet run --project MovieStick.Server`, Umgebung Development, Daten unter `dev-data/`); ohne es gelten die Pfade des Images (`/data`, `/cache`).

## Quick Sync und Qualitätsstufen (Test vor Schritt 3)

Getestet auf dem Server (i7-14700, UHD 770) mit dem `jellyfin-ffmpeg` des Jellyfin-Containers an „The Fall Guy“ (42-GB-Remux, 1080p H.264) und „John Wick 4“ (1080p AV1), je eine Minute; Qualität mit VMAF gegen eine praktisch verlustfreie Referenz, auf 1080p hochskaliert.

| Variante | Fall Guy | John Wick |
|---|---|---|
| 576p, ICQ 24 | 0,81 Mbit/s · 79 | 0,83 · 80 |
| 720p, ICQ 26 | 0,72 · 79 | 0,78 · 80 |
| 720p, ICQ 22 | 1,27 · 84 | 1,27 · 86 |
| 1080p, ICQ 32 | 0,66 · 83 | 0,68 · 84 |
| 1080p, ICQ 29 | 0,98 · 87 | 0,92 · 89 |
| 1080p, ICQ 26 | 1,46 · 91 | 1,29 · 94 |

- **1080p schlägt die kleineren Auflösungen bei gleicher Größe** in jedem Bereich; die Stufen unterscheiden sich daher nur in der Qualität (Spec 4.2).
- **Tempo**: 1080p 6–8-fache Echtzeit (2-h-Film ≈ 15–20 min), komplett auf der GPU (Decodieren, Skalieren, Encodieren).
- **Rate Control**: `-global_quality` allein ergibt ICQ. Mit `-maxrate` ohne `-b:v` fällt `hevc_qsv` still auf CQP mit festem QP zurück; deshalb keine Obergrenze im ersten Durchlauf, sondern Prüfung danach und notfalls ein zweiter Durchlauf mit fester Bitrate (VBR).
- **Springen mit `-ss` vor der Eingabe** landet bei QSV-Decodierung an anderer Stelle als bei Software; für ganze Dateien egal, für Tests aus einer exakt geschnittenen Referenz encodieren.
- Nicht getestet: Animation, sehr körnige alte Filme, HDR (keine in der Stichprobe).

## Aufträge und Transcodieren (Schritt 3)

- **Variante = Datei** (Item, Stufe, Sprachen, Profilversion), von allen Geräten geteilt; **Auftrag = Wunsch eines Geräts**. Ein Item, das ein Gerät schon hat oder erwartet (in irgendeiner Stufe), wird beim erneuten Auswählen übersprungen; `POST /api/stick/removed` gibt es wieder frei.
- **Abbrechen** löscht den Auftrag; wartet niemand mehr auf eine unfertige Datei, wird sie verworfen (laufendes ffmpeg wird beendet). Fertige Dateien bleiben im Cache.
- **Warteschlange reihum**: Das Gerät, das am längsten nicht dran war, kommt zuerst, jedes Gerät in der Reihenfolge seiner Auswahl. Der Stand liegt nur im Speicher; nach einem Neustart beginnt die Reihe neu.
- **Cache-Grenze** (`MovieStick__Cache__MaxGigabytes`, 500): Nach jeder fertigen Datei werden Dateien entfernt, auf die kein offener Auftrag mehr wartet, am längsten unbenutzte zuerst. Die Variante bleibt dabei ohne Datei stehen (Name und Angaben für die Auftragsliste); wählt sie jemand wieder, wird sie neu gemacht. Ebenso, wenn eine Datei aus dem Cache verschwunden ist (Start, Download, erneute Auswahl). Beim Start werden Dateien ohne Variante gelöscht.
- **Zweiter Durchlauf mit fester Bitrate** (VBR, 90 % der Obergrenze, `maxrate` = Obergrenze), wenn das Video im ersten Durchlauf darüber lag; siehe CQP-Falle oben.
- **Downmix**: 5.1 und 7.1 nach Kanalposition ohne LFE, Mitte (Dialog) am stärksten: 0,45 / Front 0,32 / Surround 0,23 bzw. 0,42 / 0,30 / 2 × 0,14. Je Seite Summe 1, damit nichts übersteuert. Muss noch angehört werden.
- **Interlaced** (DVD, TV-Aufnahmen, `field_order`): auf der GPU mit `vpp_qsv=deinterlace=2` (zusammen mit Skalieren/Tone-Mapping), in Software `bwdif`; nie unverändert kopiert.
- **Decodieren auf der GPU** nur, was die iGPU kann (8 Bit 4:2:0; 10 Bit 4:2:0 bei HEVC, AV1, VP9); sonst (10-Bit-H.264, 4:4:4) in Software und hochladen (`hwupload`).
- **Ein Auftrag je Gerät und Item** (eindeutiger Index); Auswahlen werden nacheinander angelegt, damit Doppeltipp und zwei Geräte mit derselben Sammlung nicht kollidieren.
- **Vor jedem Transcodieren** holt die Warteschlange Pfad und Angaben frisch aus Jellyfin (mit der Sitzung eines wartenden Geräts): ersetzte oder umbenannte Dateien klappen so auch bei „Erneut versuchen“ und erneutem Download. Ohne Antwort von Jellyfin bleibt der gespeicherte Stand.
- **Fehlertexte für die App** sind kurz und deutsch („Die Quelldatei ist nicht lesbar.“, „Das Umwandeln ist fehlgeschlagen.“, „Das Ergebnis war fehlerhaft.“); Pfade und ffmpeg-Ausgabe stehen nur im Log.
- **Unerwartete Fehler** (ffmpeg fehlt, Datei nicht lesbar, …) lassen die Datei „fehlgeschlagen“ zurück statt hängen; „Erneut versuchen“ geht.
- **Erzwungene Bild-Untertitel** anhand der Statistik-Tags von mkvmerge (`NUMBER_OF_FRAMES`); kein Durchlesen der Datei. Verglichen wird nur innerhalb von Text- oder Bild-Untertiteln (PGS hat etwa zwei Pakete je Einblendung). Am echten „The Fall Guy“ geprüft: Deutsch 82 Einblendungen (erzwungen) gegen 4173 und 6067.
- **Länge prüfen** an der Videospur (Matroska-Tag `DURATION`), nicht an der längsten Spur der Quelle.
- **Sammlungen in `item.json`**: nur die Sammlung, über die der Film ausgewählt wurde. Wer einen Film einzeln wählt, sieht ihn auf dem Stick nicht unter der Sammlung (Jellyfin hat keine schnelle Abfrage „Sammlungen eines Films“).
- **Größenschätzung** schon beim Auswählen aus Jellyfins Spurliste (dieselben Regeln), ohne die Datei zu lesen; genaue Größe nach dem Transcodieren.
- **GPU-Gerät**: `-init_hw_device vaapi=va:<Render-Knoten> -init_hw_device qsv=hw@va` (wie Jellyfin), so gilt `MovieStick__Transcode__QsvDevice` wirklich; bei `qsv=hw:<Pfad>` liest ffmpeg den Pfad als Implementierung und wählt selbst. Auf dem Server geprüft (falscher Knoten scheitert sofort).
- **Image**: `jellyfin-ffmpeg7` (7.1.4, Ubuntu noble) aus Jellyfins Paketquelle; bringt den Intel-Treiber `iHD` selbst mit, braucht keine Gruppe für `/dev/dri/renderD128`.
- **`--plan`** gibt die ffmpeg-Argumente für eine ffprobe-JSON aus, ohne etwas zu starten (zum Ausprobieren auf dem Server).
- **Erprobt auf dem Server** (Argumente aus `--plan`, ausgeführt mit Jellyfins ffmpeg): „The Crown“ S03E06 (56 min, 1,95 GB) in 9,5 min zu 239 MB, Spuren und Markierungen wie geplant. „The Fall Guy“ (2 h 26 min, 42-GB-Remux, 7.1 TrueHD, PGS) in 26,6 min zu 1,26 GB (Video ≈ 0,9 Mbit/s), PGS übernommen, erzwungene Spur erkannt und markiert.
- **Doppelte Tonfassungen** (z. B. Deutsch 7.1 TrueHD und 5.1 AC3): nur die mit den meisten Kanälen (Entscheidung vom 22.12.2026); spart bei „Mittel“ gut 140 MB je Film.

## Installation, Update-Kanal und Fortschritt (Schritt 4)

- **Ohne Login**: `/` (Installationsseite), `/api/meta`, `/api/app`, `/api/app/movie-stick.apk`. Die Seite zeigt nur den Knopf „App installieren“ und die Version.
- **`/api/meta`**: Server-Version, `apiVersion` (1), `minAppVersionCode` (`MovieStick__MinAppVersionCode`, Standard 0), Profilversion, die drei Stufen (Mittel als Standard) und die drei Spracheinstellungen mit deutschen Namen, dazu die angebotene App-Version. Die App liest Stufen und Sprachen von hier, damit sie sich ohne App-Update ändern lassen.
- **Update-Kanal** wie notes-app (`versionCode`, `versionName`, Größe, SHA-256; `no-store`), eine App, Dateien unter `/app/android/` im Image.
- **Fortschritt in einem Aufruf**: `POST /api/progress` mit dem Stand der App und dessen Zeitpunkt; der Server vergleicht mit `LastPlayedDate` in Jellyfin, schreibt den neueren dorthin und antwortet pro Titel mit dem geltenden Stand (`app`, `jellyfin`, `same`). Der Stand der App geht nach Jellyfin (Spec 3.5: die App setzt am Ende „gesehen“ und Position 0, behält „gesehen“ beim Wiederanschauen und setzt „nicht gesehen“ nur auf ausdrücklichen Wunsch, mit Position 0); „nicht gesehen“ lässt ein „gesehen“ in Jellyfin stehen (die App kann es nicht gewusst haben, etwa beim Wiederanschauen offline), außer die App schickt `markedUnwatched` (jemand hat den Titel seit dem letzten Ende in der App als ungesehen markiert). Für nur geöffnete Titel ohne Fortschritt schickt die App keinen Stand. Titel, die das Konto nicht sieht, werden übersprungen.
- **Was neu ist**: Der Server merkt sich pro Jellyfin-Konto, App-Installation (Geräte-ID, bleibt über neue Anmeldungen) und Titel den neuesten Zeitpunkt, den die App geschickt hat (`synced_progress`, so wie das Gerät ihn angibt). Ein Stand zählt nur, wenn er jünger ist; ein alter Stand, den die App wieder schickt, macht so „als ungesehen markieren“ in Jellyfin (das Jellyfins Datum löscht) nicht rückgängig. Pro Installation, damit eine falsche Uhr nur das eigene Gerät betrifft. Gemerkt werden zwei Zeiten: die rohe des Geräts (derselbe Stand erneut geschickt zählt nicht) und die auf den Eingang gekappte (neu ist, was danach liegt; eine korrigierte Uhr verliert so keinen Fortschritt). Übernimmt die App einen Stand aus Jellyfin (Antwort „jellyfin“/„same“ oder `GET /api/progress`), gilt Jellyfins Zeitpunkt als bekannt; die App speichert den Stand mit genau diesem `updatedAt`, und schickt sie ihn zurück, ist er keine Neuigkeit. Titel mit Zeiten vor 2020 (zurückgesetzte Uhr) bleiben beim Abgleich außen vor, die übrigen gehen durch. Alle Zeiten zählen auf Millisekunden genau (eingehend und ausgegeben), damit sie die Speicherung in der App unverändert überstehen. Neu ist ein Stand mit 5 min Toleranz gegenüber dem Merker (nach einer gekappten Zeit kann die korrigierte Uhr etwas nachgehen). Zeiten in der Zukunft gelten gegenüber Jellyfin als „jetzt“ (kein Ablehnen: ein alter Eintrag mit falscher Uhr darf nicht jeden Abgleich scheitern lassen); fehlende Zeiten und Positionen über eine Woche werden abgelehnt.
- **Gemerkt** werden je Titel die eigene letzte Zeit der App und Jellyfins Zeit des zuletzt übergebenen Stands; beide gelten zurückgeschickt als bekannt. Gespeichert wird pro Titel gleich nach dem Abgleich; Abgleiche eines Geräts laufen nacheinander.
- **Update-Kanal noch leer**: Die APK und `version.json` legt erst die Release-Einrichtung (Schritt 9) nach `android-dist/`; bis dahin antworten `/api/app` mit 404 und die Installationsseite mit „Noch keine App verfügbar“.
- **Grenze**: Ein zweites Gerät, das einen Titel zum ersten Mal meldet, kann ein „als ungesehen markieren“ ohne Jellyfin-Datum noch überschreiben.
- **Profilversion bleibt 1** trotz geänderter Spurauswahl: Der Server war noch nicht im Einsatz, im Cache liegt nichts nach alter Regel. Ab dem ersten Deploy erhöht jede Änderung an Stufen oder Spurauswahl die Version.
- **Doppelte Tonfassungen** nur bei bekannter Sprache: Spuren ohne Sprachangabe können verschiedene Sprachen sein und bleiben alle („Original“, „Original 2“).
- **Nicht gegen das echte Jellyfin geschrieben** (würde den Wiedergabestand eines echten Kontos ändern); geprüft gegen die OpenAPI von 12.4 und das nachgebaute Jellyfin. Der erste echte Abgleich kommt beim Test mit dem Tablet.

## Android-App: Gerüst (Schritt 5)

- **Kein DI-Framework**: ein `AppContainer` mit den wenigen langlebigen Objekten (Sitzung, API, Erkennung „zu Hause“, Datenbank, Stick), ViewModels bekommen ihn per Fabrik.
- **Klartext-HTTP allgemein erlaubt** (`network_security_config`): Android kann Klartext nur pro Hostname freigeben, nicht für Adressbereiche; der Server ist eine private IP. Die App spricht nur mit diesem Server.
- **Geräte-Token** mit Tink (AES-GCM, Schlüssel im Android Keystore) in SharedPreferences; die Geräte-ID (UUID) bleibt für die Lebensdauer der Installation, auch über Abmelden und neues Konto, weil der Server den Fortschrittsabgleich daran festmacht.
- **„Zu Hause“** prüft die App nur im Vordergrund (`ProcessLifecycleOwner`): beim Start, bei jedem Netzwechsel und jede Minute (`/healthz`, 3 s).
- **Stick über das Storage Access Framework** direkt mit `DocumentsContract` (eine Abfrage pro Ordner mit Name, Typ, Größe, Datum) statt `DocumentFile` (fragt pro Datei). Freier Platz per `StatFs` auf dem Ordner des Speichervolumens (Volume-UUID = Wurzel-ID des Ordners, im Emulator geprüft), sonst aus den Wurzeln des Providers (`COLUMN_AVAILABLE_BYTES`), die Apps oft nicht lesen dürfen. Ein- und Ausstecken über `StorageVolumeCallback`.
- **Index in Room** als ein JSON-Eintrag pro Stick: beim Start sofort sichtbar, danach neu eingelesen. Kaputte `item.json` überspringt das Einlesen, statt den Rest zu verstecken; Videos ohne json und `.part`-Dateien gelten als unvollständig (mit Geräte-ID des Besitzers, Spec 5).
- **Ohne Anmeldung** zeigt und spielt die App, was auf dem Stick liegt; „Hinzufügen“ fragt nach der Anmeldung. Die Auswahl selbst sowie Qualität und Sprachen folgen in Schritt 6.
- **Navigation** mit `NavigationSuiteScaffold`: unten eine Leiste auf dem Handy, seitlich eine Schiene auf dem Tablet; Poster-Raster mit so vielen Spalten wie passen.
- **Coil 3.6.3** statt 3.7: 3.7 verlangt `compileSdk` 37.1 wie die neueste Compose BOM.

## Android-App: Auswahl und Downloads (Schritt 6)

- **„Hinzufügen“** hat vier Reiter: Filme, Serien, Sammlungen und Aufträge (Status). Suche beim Tippen, Sortierung „Neueste“ oder „A–Z“, Nachladen beim Scrollen. Details stehen auf dem Tablet (ab 840 dp Breite) neben der Liste, auf dem Handy als eigene Seite; ein Titel aus der Liste ersetzt die offenen Details, ein Film aus einer Sammlung öffnet sich darüber, „Zurück“ führt zur Sammlung.
- **Geschätzte Größe** kommt von `GET /api/jobs/estimate` in der eingestellten Qualität und Sprache, auch „schon ausgewählt“ (Staffel und Sammlung zählen nur, was fehlt). Vor dem Anlegen vergleicht die App freien Platz mit Schätzung plus offenen Aufträgen und fragt bei zu wenig Platz nach („Trotzdem“).
- **Downloads mit WorkManager**: ein `DownloadWorker` je Lauf, immer nur einer zugleich. Ein Lauf meldet zuerst fehlende Titel (`/api/stick/removed`; nur nach erfolgreichem Lesen des Sticks, gemessen am Stick in Gebrauch: nach einem Stickwechsel oder Formatieren lassen sich die Titel so wieder auswählen; liegen sie noch auf dem alten Stick, zeigt die App sie von dort, und eine neue Auswahl bestätigt sie nur), räumt Reste auf (`.part`-Dateien nach 7 Tagen, eigene nur, wenn kein Auftrag mehr offen ist, da sie einer anderen Anmeldung auf dem Gerät gehören können; ein Abbrechen löscht seine sofort; Videos ohne lesbare json nie automatisch, weil die json nur beschädigt oder neuer sein kann) und überträgt dann die fertigen Dateien der Reihe nach. Gestartet wird ein Lauf zu Hause mit Anmeldung und Stick (auch beim Einstecken und nach einer Auswahl), und während Dateien noch vorbereitet werden alle 30 s; die offene Auftragsliste stößt höchstens einmal pro Minute einen Lauf an, wenn Dateien fertig sind. Unterwegs sucht ein Lauf den Server nur alle 15 Minuten wieder, wenn noch Aufträge offen sind; sonst startet die Heimprüfung den nächsten. „Stick voll“, „schreibgeschützt“ oder „Stick fehlt“ halten die Anstöße der Auftragsliste 5 Minuten zurück, dann wird es wieder versucht (Platz kann am Computer frei geworden sein).
- **Vordergrunddienst ab der Auswahl**: Einen Vordergrunddienst darf die App nur starten, solange sie sichtbar ist, und Arbeit ohne ihn endet nach etwa 10 Minuten und ruht bei ausgeschaltetem Bildschirm. Darum wird ein Lauf, der bei sichtbarer App startet (Auswahl, App geöffnet), zum Vordergrunddienst, sobald er etwas überträgt oder auf Dateien wartet, und bleibt es: Er fragt alle 30 s selbst nach, bis nichts mehr vorbereitet wird (wird er gestoppt, startet WorkManager ihn von selbst neu); kurze Aussetzer des Servers oder WLANs überbrückt er (bis zu 10 Fehlversuche in Folge) (Benachrichtigung „Wartet auf den Server“, dann mit Fortschritt). So geht es nach „auswählen, Tablet weglegen“ mit ausgeschaltetem Bildschirm weiter. Das Warten endet nach 4 Stunden, weil Android 15 Datensync-Dienste auf 6 Stunden am Tag begrenzt; danach und bei Läufen, die im Hintergrund starten, geht es ohne Dienst weiter, und ein abgebrochener Download wird im nächsten Lauf fortgesetzt.
- **Keine WLAN-Sperre**: `WIFI_MODE_FULL_HIGH_PERF` wirkt ab Android 14 nicht mehr, `LOW_LATENCY` nur bei eingeschaltetem Bildschirm; der Vordergrunddienst hält die Verbindung.
- **Platz** prüft die App vor jeder Datei gegen den Rest, der noch fehlt (der `.part`-Teil belegt seinen Platz schon), plus 64 MB Reserve, und zwar bevor der vorhandene Teil zur Prüfung gelesen wird (bei vollem Stick sonst bei jedem Lauf Gigabytes Lesen umsonst). Passt eine Datei nicht, kommen kleinere danach trotzdem dran. Ein Schreibfehler bei einem Titel, während der Stick noch da ist, gilt als Fehler dieses Titels, die anderen laufen weiter.
- **Abbrechen** während der Übertragung stoppt sie und löscht die `.part`-Datei; die `.part`-Datei eines früher unterbrochenen Auftrags löscht das Abbrechen gleich mit.
- **`item.json` direkt nach dem Umbenennen**, Poster, `series.json` und Sammlungen danach (die fehlen höchstens und kommen mit dem nächsten Titel). Liegt trotzdem ein Video in voller Größe ohne json da, prüft die App seine Prüfsumme und übernimmt es, statt es neu zu laden.
- **fsync beim Schließen** jeder Datei auf dem Stick, damit nach „fertig“ nichts mehr nur im Zwischenspeicher liegt, wenn der Stick gezogen wird. Ordner werden ohne Rücksicht auf Groß- und Kleinschreibung gefunden (FAT/exFAT).
- **Prüfsumme über die Datei auf dem Stick**: Beim Fortsetzen liest die App den vorhandenen Teil vom Stick noch einmal in den SHA-256 ein, statt einem gespeicherten Zwischenstand zu trauen. Stimmen Größe oder Prüfsumme nicht, wird die Datei gelöscht und einmal neu geladen; danach gilt der Auftrag auf diesem Gerät als fehlgeschlagen („Erneut versuchen“).
- **Ordnernamen** gültig für FAT/exFAT (ohne `\/:*?"<>|`, ohne Punkt am Anfang oder Ende, höchstens 150 Bytes in UTF-8, damit auch der Name der `.part`-Datei unter 255 bleibt). Gehört ein Ordner gleichen Namens einem anderen Titel, bekommt der neue den Anfang seiner ID dazu („Das Boot (1981) [abcd1234]“); ebenso eine Folge, deren Name in der Staffel schon einer anderen gehört, und ein Ordner, dessen json sich nicht lesen lässt, gilt als fremd. Die `.part`-Datei entsteht als Binärdatei, damit der Provider ihr keine Endung anhängt; Umbenennen und Anlegen prüfen den tatsächlichen Namen.
- **`collection.json`** enthält alle Filme der Sammlung in Erscheinungsreihenfolge (vom Server, bei jedem Download der Sammlung neu), damit „3 von 8 Filmen“ auch offline stimmt.
- **Qualität und Sprachen** stehen in den Einstellungen, wie der Server sie in `/api/meta` anbietet (gespeichert, damit sie unterwegs sichtbar bleiben). Gilt nur für neu ausgewählte Titel.
- **Test im Emulator**: Debug-Builds haben einen Empfänger `DevLoginReceiver`, der ein von Hand auf einem lokalen Dev-Server angelegtes Geräte-Token speichert (kein Jellyfin-Passwort nötig); senden darf ihn nur adb (Recht `DUMP`), keine andere App. Release-Builds enthalten ihn nicht.
