# Movie Stick – Spezifikation

Status: **abgestimmt**, Grundlage der Umsetzung. Entscheidungen während der Umsetzung kommen nach `docs/decisions.md`; Geklärtes steht in [Abschnitt 14](#14-geklärt).

## 1. Ziel

Meine Eltern sollen im Urlaub auf ihrem Tablet (Xiaomi Redmi Pad Pro) Filme und Serien aus meiner Jellyfin-Bibliothek schauen können, ohne Internet. Die Filme liegen auf einem 256-GB-USB-C-Stick, der am Tablet steckt.

Die App ist nicht auf dieses eine Gerät festgelegt: Jedes Android-Gerät mit USB-C (Tablet oder Handy, z. B. mein eigenes Handy mit eigenem Stick) meldet sich mit einem Jellyfin-Konto an und hat seine eigene Auswahl. Das Tablet meiner Eltern ist der Hauptfall, nach dem Bedienung und Standardwerte ausgelegt sind.

- **Zu Hause** (im Heimnetz) suchen sie in der App Filme und Staffeln aus. Der Server transcodiert sie möglichst klein, die App lädt sie per WLAN auf den Stick.
- **Unterwegs** (alles außerhalb des Heimnetzes, ob mit Internet oder ohne) zeigt die App nur, was auf dem Stick ist, und spielt es ab.
- Die App wird vom Server ausgeliefert und aktualisiert sich aus der App heraus, wie die Apps von notes-app.
- Der Server ist nur im Heimnetz erreichbar.

## 2. Überblick

```
 Heimnetz                                                       
┌──────────────────────────────────────────────────────────────┐
│ Server (nico-schokoladenelch-nixos)                          │
│                                                              │
│  jellyfin_app ◄──── API (Konto des Geräts) ────┐             │
│  /mnt/tank/movies, /mnt/tank/shows (ro) ──┐    │             │
│                                           ▼    │             │
│  movie_stick (Docker, .NET 10 + ffmpeg/QSV)    │             │
│   - Katalog (aus Jellyfin)                     │             │
│   - Auswahl + Transcodier-Warteschlange        │             │
│   - Cache der fertigen Dateien (/mnt/tank/movie_stick)       │
│   - APK + Installationsseite                   │             │
│   - Fortschritt → Jellyfin ────────────────────┘             │
│        ▲ HTTP, nur LAN (Port 50230)                          │
└────────┼─────────────────────────────────────────────────────┘
         │ WLAN
┌────────┴──────────────────┐        ┌──────────────────────────┐
│ Tablet: App „Movie Stick“  │ USB-C  │ Stick (exFAT, 256 GB)     │
│  Katalog, Auswahl, Status ├───────►│ MovieStick/Filme/…        │
│  Download, Player         │        │ MovieStick/Serien/…       │
└───────────────────────────┘        └──────────────────────────┘
```

Zwei Teile in diesem Repository:

| Teil | Technik |
|---|---|
| Server (`server/`) | .NET 10, ASP.NET Core Minimal APIs, EF Core + SQLite, ffmpeg (jellyfin-ffmpeg) mit Intel Quick Sync (QSV) |
| Android-App (`android/`) | Kotlin, Jetpack Compose, Media3 (ExoPlayer), Room, Ktor-Client, WorkManager |

Dazu in `welles/nixos-config`: der Stack `movie_stick`, ZFS-Datasets und der Workflow, der das Image im Stack aktualisiert.

## 3. Abläufe

### 3.1 Ersteinrichtung (einmalig pro Gerät, im Heimnetz)

1. Auf dem Gerät im Heimnetz `http://10.0.5.5:50230` im Browser öffnen. Die Seite zeigt nur „Movie Stick installieren“ und lädt die APK. Installation aus unbekannter Quelle (Browser) einmalig erlauben.
2. App starten: Sie kennt die Server-Adresse aus dem Build (änderbar in den Einstellungen). Erster Schritt ist **Anmelden mit dem Jellyfin-Konto** (siehe 4.1), wahlweise
   - Benutzername und Passwort, oder
   - **Quick Connect**: Die App zeigt einen sechsstelligen Code, den man in einer schon angemeldeten Jellyfin-App oder im Browser (Profil › Quick Connect) desselben Kontos bestätigt. Praktisch für meine Eltern, die ihr Passwort nicht eintippen müssen, wenn sie am Fernseher angemeldet sind.
   Das gewählte Konto bestimmt, welche Bibliotheken das Gerät sieht und wohin der Fortschritt geht.
3. „Stick auswählen“: Der Systemdialog zur Ordnerwahl öffnet sich, man wählt den Stick (Wurzel). Die App merkt sich den Zugriff dauerhaft und legt dort `MovieStick/` an.
4. Berechtigung „Apps aktualisieren“ wird erst beim ersten Update erfragt (wie notes-app).

Ohne Anmeldung kann die App nichts vom Server holen; was auf einem Stick liegt, spielt sie aber auch ohne Anmeldung ab (z. B. nach Neuinstallation unterwegs).

### 3.2 Zu Hause: aussuchen und laden

1. App erkennt „zu Hause“ (Server antwortet, siehe 6.1).
2. Tab **Hinzufügen**: Filme, Serien und Sammlungen aus der Jellyfin-Bibliothek (nur, was das angemeldete Konto sieht) mit Postern, Suche, Sortierung (zuletzt hinzugefügt, A–Z). Kennzeichnung „gesehen“ aus Jellyfin und „schon auf dem Stick“.
3. Film antippen → Details (Poster, Jahr, Länge, Inhalt, geschätzte Größe in der eingestellten Qualität) → **Auf den Stick**.
   Serie antippen → Staffeln mit Folgenanzahl und geschätzter Größe → Staffel **Auf den Stick**.
   Sammlung antippen (z. B. „Harry Potter Filmreihe“) → enthaltene Filme in Erscheinungsreihenfolge, jeder einzeln auf den Stick, oder **Ganze Sammlung auf den Stick** mit Anzahl und geschätzter Gesamtgröße der Filme, die noch fehlen. Filme, die schon auf dem Stick oder in Arbeit sind, werden übersprungen.
4. Der Server legt pro Datei (Film bzw. jede Folge) einen Auftrag an und transcodiert der Reihe nach. Fertige Dateien lädt die App sofort im Hintergrund auf den Stick.
5. Status pro Titel in der App: *Wartet* → *Wird vorbereitet (x %)* → *Wird übertragen (x %)* → *Auf dem Stick*. Fehler mit „Erneut versuchen“.
6. Vor dem Anlegen prüft die App den freien Platz auf dem Stick gegen die geschätzte Größe aller offenen Aufträge und warnt, wenn es nicht reicht.
7. Geht das Tablet aus dem Heimnetz, pausieren Downloads und setzen beim nächsten Mal zu Hause fort (HTTP-Range). Transcodieren läuft auf dem Server unabhängig weiter.

### 3.3 Unterwegs: schauen

- Tab **Auf dem Stick** (Startseite) mit Filme / Serien / Sammlungen, große Poster-Kacheln, „Weiterschauen“-Reihe oben. Unter Sammlungen erscheinen alle Sammlungen mit mindestens einem Film auf dem Stick, mit „3 von 8 Filmen“; ein Film einer Sammlung steht zusätzlich normal unter Filme.
- Film antippen → Abspielen bzw. „Fortsetzen ab 0:42:10“ / „Von vorn“.
- Serie → Staffeln → Folgen, Fortschritt pro Folge; nach einer Folge automatisch die nächste (mit Abbrechen-Möglichkeit, Countdown).
- Steckt kein Stick, zeigt die App das statt der Liste: „Stick einstecken“.
- Tab **Hinzufügen** ist unterwegs ausgegraut (Wolke durchgestrichen, „Nur zu Hause“).

### 3.4 Löschen

- Auf dem Stick: Titel lange drücken bzw. in den Details **Vom Stick löschen** (Bestätigung). Staffel als Ganzes, Sammlung als Ganzes (löscht ihre Filme auf dem Stick). Geht auch unterwegs.
- „Gesehene löschen“ in den Einstellungen als Sammelaktion (mit Liste zur Bestätigung).
- Löschen auf dem Stick meldet die App dem Server beim nächsten Kontakt, damit er den Cache-Eintrag freigeben darf.

### 3.5 Fortschritt und „gesehen“

- Wiedergabeposition und „gesehen“ speichert die App lokal (Room), alle paar Sekunden und beim Pausieren/Beenden.
- Zu Hause gleicht die App mit Jellyfin ab (über den Server): pro Titel gewinnt der neuere Zeitstempel. Wer zu Hause am Fernseher weiterschaut, macht auf dem Tablet an der richtigen Stelle weiter und umgekehrt.
- Als gesehen gilt (wie in Jellyfin) ab 90 % Laufzeit: Dann setzt die App „gesehen“ und Position 0. Schaut man einen gesehenen Titel erneut, bleibt er gesehen und bekommt eine Position (wie in Jellyfin). „Nicht gesehen“ setzt die App nur, wenn jemand den Titel ausdrücklich als ungesehen markiert. Der Server übernimmt diesen Stand nach Jellyfin; „nicht gesehen“ lässt ein „gesehen“ in Jellyfin stehen, außer die App meldet ausdrücklich „als ungesehen markiert“ (`markedUnwatched`). Für nur geöffnete Titel ohne Fortschritt schickt die App nichts.

### 3.6 App-Update

Wie notes-app (`docs/decisions.md`, „Update aus der App“), vereinfacht auf eine App:

- Die APK steckt im Server-Image (`/app/android/movie-stick.apk` + `version.json`), App und Server stammen aus demselben Commit.
- Die App fragt zu Hause beim Wechsel in den Vordergrund (höchstens alle 5 min) `GET /api/app` ab. Ist `versionCode` größer, zeigt sie eine Update-Karte oben auf der Startseite und in den Einstellungen.
- „Aktualisieren“ lädt die APK, prüft Größe, SHA-256 und Paketname, installiert über eine `PackageInstaller`-Session (`USER_ACTION_NOT_REQUIRED` + `UPDATE_PACKAGES_WITHOUT_USER_ACTION`). Fehlende Berechtigung „Unbekannte Apps installieren“ → Systemeinstellung öffnen, danach automatisch fortsetzen.
- Während eines laufenden Downloads auf den Stick wird nicht installiert (Hinweis „Nach der Übertragung“).
- Nur Release-Builds aktualisieren sich selbst.

## 4. Server

### 4.1 Jellyfin-Anbindung und Anmeldung

- Zugriff über `http://host.docker.internal:50010` (`extra_hosts: host-gateway`), da Stacks keine gemeinsamen Netze haben. Traffic aus `10.10.0.0/16` ist in der Firewall vertraut.
- **Die Jellyfin-Anmeldung ist das Schloss.** Der Dienst hat keinen eigenen API-Schlüssel und kein Secret; er arbeitet für jedes Gerät mit dem Jellyfin-Zugangstoken, das bei dessen Anmeldung entsteht. Damit gelten Bibliotheksfreigaben und Altersfreigaben des Kontos von selbst.
- Anmeldung mit Passwort: `POST /api/auth/login {username, password, deviceName}` → der Server ruft `/Users/AuthenticateByName` mit dem Header `MediaBrowser Client="Movie Stick", Device="<Gerätename>", DeviceId="<Geräte-ID>", Version="<App-Version>"` auf. Das Passwort wird nur durchgereicht, nie gespeichert.
- Anmeldung mit Quick Connect: `POST /api/auth/quickconnect` → Server ruft `/QuickConnect/Initiate` auf und gibt der App den Code (das Geheimnis behält er); die App fragt `GET /api/auth/quickconnect/{id}` alle 2 s ab, der Server prüft `/QuickConnect/Connect` und meldet nach der Bestätigung mit `/Users/AuthenticateWithQuickConnect` an. Ein Code gilt wie in Jellyfin nur wenige Minuten. Quick Connect ist auf dem Server eingeschaltet.
- Nach der Anmeldung speichert der Server zum Gerät: Jellyfin-User-ID, Name, Jellyfin-Token. Die App bekommt ein eigenes, zufälliges **Geräte-Token** (256 Bit, auf dem Server nur als Hash) und schickt es als `Authorization: Bearer …`; sie speichert es verschlüsselt (Android Keystore).
- Das Gerät steht danach in Jellyfin unter *Geräte* als „Movie Stick – <Gerätename>“. Wird es dort gelöscht (oder das Konto deaktiviert/Passwort-Reset mit Abmeldung), antwortet Jellyfin mit 401; der Server meldet das Gerät ab und die App zeigt „Bitte neu anmelden“. „Abmelden“ in der App ruft `/Sessions/Logout` auf und löscht das Gerät auf dem Server.
- Fehlversuche: Jellyfins eigene Sperre nach zu vielen Fehlversuchen greift; zusätzlich höchstens 5 Anmeldeversuche pro Minute und Adresse.
- Ohne Geräte-Token erreichbar sind nur `/`, `/healthz`, `/api/meta`, `/api/app`, `/api/app/movie-stick.apk` und `/api/auth/*`.
- Gezeigt werden die Bibliotheken vom Typ `movies`, `tvshows` und `boxsets` (heute „Filme“, „Serien“ und „Sammlungen“). Die 60 Sammlungen enthalten heute nur Filme (174 Einträge); stünde eine Serie in einer Sammlung, wird sie dort angezeigt, aber von „Ganze Sammlung“ übersprungen (Staffeln wählt man bei der Serie).
- Genutzte Endpunkte (gegen die OpenAPI von Jellyfin 12.4.0 auf dem Server geprüft): `/Items` (Filme, Serien, Staffeln, Folgen inkl. `Path`, `MediaStreams`, `RunTimeTicks`, `UserData`), `/Items/{id}/Images/Primary`, `/Shows/{id}/Seasons`, `/Shows/{id}/Episodes`, `/UserItems/{id}/UserData` (GET/POST: `PlaybackPositionTicks`, `Played`, `LastPlayedDate`). Header `Authorization: MediaBrowser Token="…"`.
- Dateipfade: Der Container bindet `/mnt/tank/movies` und `/mnt/tank/shows` read-only unter denselben Pfaden ein wie Jellyfin (`/media/movies`, `/media/shows`), der `Path` aus Jellyfin ist also direkt lesbar.

### 4.2 Transcodieren

- Hardware (auf dem Server geprüft): Intel Core i7-14700 mit UHD 770, iHD-Treiber. HEVC 8/10 Bit encodiert sie in Hardware, AV1 decodiert sie nur (kein AV1-Encode), daher HEVC als Zielformat. `/dev/dri/renderD128` ist für alle les- und schreibbar, der Container braucht keine Zusatzgruppe.
- ffmpeg aus `jellyfin-ffmpeg` (bringt Intel-Media-Treiber und QSV mit), Decodieren und Skalieren ebenfalls auf der GPU (H.264, HEVC, AV1). Die iGPU teilt sich der Dienst mit Jellyfin und der Devbox-VM; daher **ein Auftrag gleichzeitig**, Prozess mit niedriger Priorität (`nice`).
- Fallback ohne GPU (Entwicklung, CI): `libx265` (langsam, nur zum Testen).
- Ausgabe: **MKV** mit
  - Video **HEVC** (Main, 8 Bit; 10-Bit-HDR-Quellen werden nach SDR tonemapped, in der Stichprobe gab es keine). **Auflösung immer die der Quelle, höchstens 1080p** (größere werden in 1920×1080 eingepasst, nie hochskaliert, Seitenverhältnis bleibt): Im Test mit Quick Sync war 1080p bei gleicher Dateigröße in jeder Stufe besser als 720p oder 576p (VMAF, siehe `docs/decisions.md`). Die Stufen unterscheiden sich nur in der Qualitätsvorgabe (QSV ICQ, `global_quality`). Liegt die mittlere Videobitrate des Ergebnisses über der Obergrenze der Stufe (sehr körnige Filme), encodiert der Server einmal neu mit fester Bitrate knapp unter der Obergrenze; so bleibt jede Datei unter „Obergrenze × Laufzeit“ plus Ton. Unverändert kopiert wird das Video nur, wenn **alles** zutrifft: Quelle ist HEVC 8 Bit, höchstens 1080p, und ihre mittlere Bitrate (aus Dateigröße und Laufzeit, nicht aus den Metadaten) liegt höchstens beim Erwartungswert der Stufe. Ein 1080p-Film mit 30 GB (≈ 33 Mbit/s bei 2 h) wird also immer neu encodiert.
  - Nur die Hauptvideospur; eingebettete Cover (`attached_pic`, in fast allen Dateien) entfallen.
  - Audio **AAC-LC Stereo** (Tablet-Lautsprecher/Kopfhörer; Downmix von 5.1/7.1 mit Dialoganhebung).
  - Untertitel: Text-Untertitel (SRT/ASS/WebVTT) werden als SRT eingebettet, Bild-Untertitel (PGS/VobSub) unverändert übernommen (ExoPlayer zeigt PGS und VobSub aus MKV an). In der Stichprobe hatten die meisten Filme PGS, Serien SRT.
  - Kapitel und Titel-Metadaten übernommen.
- Qualitätsstufen (in den App-Einstellungen wählbar; Zahlen sind Startwerte und werden mit echten Filmen auf dem Tablet getestet und angepasst):

  | Stufe | Qualität (ICQ) | erwartet Video | Obergrenze Video | Audio je Spur | ≈ Größe 2 h (eine Tonspur) |
  |---|---|---|---|---|---|
  | Klein | 32 | 0,7 Mbit/s | 1,2 Mbit/s | 96 kbit/s | 0,7 GB |
  | Mittel (Standard) | 29 | 1,0 Mbit/s | 2 Mbit/s | 128 kbit/s | 1,0 GB |
  | Hoch | 26 | 1,4 Mbit/s | 3 Mbit/s | 160 kbit/s | 1,4 GB |

  Die Größen gelten für eine Tonspur; jede weitere kostet die Audiobitrate × Laufzeit. Die Schätzung in der App rechnet mit den tatsächlich mitgenommenen Spuren.
  Die Stufen sind im Server definiert (`/api/meta` liefert sie der App), damit sie sich ohne App-Update anpassen lassen.
- Sprachen (in den App-Einstellungen wählbar):

  | Einstellung | Tonspuren | Untertitel |
  |---|---|---|
  | Deutsch, sonst Original (Standard) | alle deutschen; gibt es keine, alle der Originalsprache | alle deutschen |
  | Deutsch + Original | alle deutschen und alle der Originalsprache | alle deutschen und der Originalsprache |
  | Original | alle der Originalsprache | alle deutschen und der Originalsprache |

  **Je Sprache eine normale Tonspur, dazu alle Audiodeskriptionen und Kommentare**, und alle Untertitel der gewählten Sprachen. Mehrere normale Spuren einer Sprache sind fast immer dieselbe Fassung in verschiedenen Formaten (z. B. 7.1 TrueHD und 5.1 AC3), die als Stereo gleich wären; behalten wird die mit den meisten Kanälen. Jede weitere Stereo-Tonspur kostet die Audiobitrate der Stufe, bei „Mittel“ etwa 115 MB je 2 h Film; Untertitel sind vernachlässigbar.

  Spurauswahl und Markierung (abgeleitet aus einer Stichprobe der Bibliothek):
  - Sprache über die ISO-639-Tags (`ger`/`deu`/`de`); sie sind in der Bibliothek durchweg gesetzt.
  - „Original“ ist die Sprache aus `OriginalLanguage` in Jellyfin (ISO 639-1, z. B. `en`; Jellyfin 12.4 liefert sie mit). Fehlt sie oder hat die Datei keine Tonspur in dieser Sprache, gilt die Sprache der ersten Tonspur, die nicht Deutsch ist; gibt es keine, ist Deutsch das Original.
  - **Hauptspur** je Sprache: unter den Spuren ohne Audiodeskription oder Kommentar im Titel (`Audio Description`, `Audiodeskription`, `Hörfilm`, `Commentary`, `Kommentar`, `AD`) die mit den meisten Kanälen, bei Gleichstand die mit `default`-Markierung, sonst die erste. Die übrigen normalen Spuren der Sprache entfallen. Sie steht vorn und ist als Standard markiert (bei „Deutsch + Original“ die deutsche).
  - Audiodeskription und Kommentar stehen hinten, nie als Standard, und bekommen einen eindeutigen Titel („Deutsch – Audiodeskription“, „Englisch – Kommentar“). Die Hauptspur heißt nach der Sprache („Deutsch“).
  - Erzwungene Untertitel: `forced`-Markierung **oder** „forced“ im Titel (z. B. `[ForcedNarrative]`, `de--forced--`). Bei PGS ohne beides gilt eine Spur als erzwungen, wenn sie weniger als ein Viertel der Einblendungen der vollständigen Spur derselben Sprache hat (Pakete zählen mit ffprobe). Erkannte werden in der Datei als `forced` markiert und heißen „Deutsch (nur Fremdsprachiges)“; `[CC]`/SDH-Spuren heißen „Deutsch (für Hörgeschädigte)“.
- Eine fertige Datei heißt **Variante** und ist eindeutig durch (Jellyfin-Item, Qualitätsstufe, Spracheinstellung, Profilversion). Ändert sich eine Stufe im Server, steigt die Profilversion; vorhandene Dateien auf dem Stick bleiben gültig.
- Fortschritt aus `-progress` von ffmpeg, Restzeit geschätzt. Abbruch löscht die halbe Datei.
- Nach dem Transcodieren prüft der Server die Datei (ffprobe: Dauer ±2 s zur Quelle, Streams vorhanden) und berechnet SHA-256.

### 4.3 Aufträge und Cache

- SQLite unter `/data` (`/mnt/bucket/movie_stick/data`): Geräte, Auswahl, Aufträge, Varianten, Fortschritts-Abgleich.
- Ein **Gerät** ist eine angemeldete App-Installation (UUID, von der App erzeugt) mit genau einem Jellyfin-Konto. Aufträge gehören einem Gerät; beliebig viele Geräte und Konten nebeneinander (Tablet der Eltern, mein Handy). Mehrere Geräte können dasselbe Konto nutzen.
- Varianten im Cache gehören keinem Gerät: Wählen zwei Geräte denselben Film in derselben Stufe und Spracheinstellung, wird er nur einmal transcodiert. Ein Gerät lädt eine Variante nur, wenn sein Konto das Item in Jellyfin sehen darf.
- Die Warteschlange ist für alle Geräte gemeinsam und arbeitet reihum je Gerät, damit eine große Auswahl auf einem Gerät die anderen nicht tagelang blockiert.
- Zustände eines Auftrags: `queued` → `transcoding` → `ready` → `downloaded` (von der App bestätigt) bzw. `failed` / `cancelled`. Existiert die Variante schon im Cache, ist der Auftrag sofort `ready`.
- Reihenfolge: in der Reihenfolge der Auswahl, Staffeln in Folgenreihenfolge.
- Cache unter `/mnt/tank/movie_stick/cache` (eigenes Dataset ohne Snapshots), mit Obergrenze (Konfiguration, Standard 500 GB). Ist sie erreicht, werden zuerst Varianten gelöscht, die auf allen Geräten heruntergeladen oder gelöscht sind (am längsten nicht genutzt zuerst). Varianten offener Aufträge werden nie gelöscht.
- Ein Neustart des Containers setzt `transcoding` zurück auf `queued`.

### 4.4 HTTP-API

Der Dienst ist nur im Heimnetz erreichbar und verlangt zusätzlich das Geräte-Token aus der Jellyfin-Anmeldung (4.1). Die App schickt `Authorization: Bearer <Geräte-Token>` und `X-App-Version`.

| Methode und Pfad | Zweck |
|---|---|
| `POST /api/auth/login` | Anmeldung mit Benutzername und Passwort → Geräte-Token, Kontoname |
| `POST /api/auth/quickconnect` / `GET /api/auth/quickconnect/{id}` | Quick Connect starten (Code) / Stand abfragen (→ Geräte-Token) |
| `GET /api/auth/me` | angemeldetes Konto des Geräts |
| `POST /api/auth/logout` | abmelden, Gerät löschen |

Übrige Endpunkte (mit Geräte-Token, außer Installationsseite, Health-Check, Meta und Update-Kanal):

| Methode und Pfad | Zweck |
|---|---|
| `GET /` | Installationsseite (HTML, Version, Knopf „Installieren“) |
| `GET /healthz` | Health-Check |
| `GET /api/meta` | Server-Version, Qualitätsstufen, Spracheinstellungen, minimale App-Version |
| `GET /api/library/movies?search=&sort=&start=&limit=` | Filme (Titel, Jahr, Laufzeit, Bild-Tag, gesehen) |
| `GET /api/library/shows?…` | Serien |
| `GET /api/library/collections?…` | Sammlungen (Name, Anzahl Filme) |
| `GET /api/library/collections/{id}` | Filme einer Sammlung in Erscheinungsreihenfolge, geschätzte Gesamtgröße |
| `GET /api/library/shows/{id}/seasons` | Staffeln mit Folgenanzahl und Laufzeit |
| `GET /api/library/items/{id}` | Details inkl. geschätzter Größe je Stufe |
| `GET /api/library/items/{id}/image?type=Primary&maxWidth=` | Bild (Proxy zu Jellyfin, gecacht) |
| `POST /api/jobs` | `{itemId, quality, languages}`; Film → 1 Auftrag, Staffel → 1 je Folge, Sammlung → 1 je Film; schon vorhandene oder laufende werden übersprungen |
| `GET /api/jobs` | Aufträge des Geräts mit Zustand und Fortschritt |
| `DELETE /api/jobs/{id}` | Auftrag abbrechen |
| `POST /api/jobs/{id}/downloaded` | Übertragung bestätigt |
| `GET /api/variants/{id}/file` | Videodatei, mit `Range` |
| `GET /api/variants/{id}/item` | Metadaten für `item.json` auf dem Stick |
| `POST /api/stick/removed` | Titel wurden vom Stick gelöscht |
| `POST /api/progress` / `GET /api/progress?ids=` | Abgleich Position/gesehen mit Jellyfin |
| `GET /api/app` / `GET /api/app/movie-stick.apk` | Update-Kanal (`versionCode`, `versionName`, `size`, `sha256`) / APK |

### 4.5 Konfiguration (Umgebungsvariablen)

| Variable | Bedeutung |
|---|---|
| `MovieStick__Jellyfin__Url` | `http://host.docker.internal:50010` |
| `MovieStick__Cache__Path` / `__MaxGigabytes` | `/cache`, 500 |
| `MovieStick__Transcode__HardwareAcceleration` | `qsv` oder `none` |

## 5. Der Stick

- Dateisystem: was der Stick mitbringt (256-GB-Sticks: exFAT). Android 14 auf dem Redmi Pad Pro liest exFAT. Bei FAT32 gilt die 4-GB-Grenze pro Datei; die Stufen bleiben darunter, der Server lehnt sonst mit Fehler ab.
- Zugriff über das Storage Access Framework (Ordnerwahl, dauerhafte URI-Berechtigung). Wird der Stick mit einer anderen Kennung neu erkannt, fragt die App erneut.
- Aufbau, menschenlesbar (auch mit VLC o. ä. abspielbar):

  ```
  MovieStick/
    stick.json                         {formatVersion, stickId, createdAt}
    Filme/
      Das Boot (1981)/
        Das Boot (1981).mkv
        poster.jpg
        item.json
    Serien/
      Babylon Berlin/
        poster.jpg
        series.json
        Staffel 01/
          S01E01 - Folge 1.mkv
          S01E01 - Folge 1.json
          S01E01 - Folge 1.jpg             Bild der Folge (fehlt, wenn Jellyfin keins hat)
          poster.jpg
    Sammlungen/
      Indiana Jones Filmreihe/
        poster.jpg
        collection.json                {jellyfinId, name, overview, movieIds in Reihenfolge, Anzahl insgesamt}
  ```
- Filme einer Sammlung liegen nur einmal unter `Filme/`; `Sammlungen/` enthält nur Poster und Beschreibung. Wird der letzte Film einer Sammlung gelöscht, verschwindet auch ihr Ordner.
- `item.json` enthält alles, was die App offline anzeigt: Jellyfin-IDs, Typ, Titel, Originaltitel, Jahr, Inhalt, Laufzeit, Staffel/Folge, Sammlungen, Spuren (Sprache, Titel, Standard/erzwungen), Qualitätsstufe, Größe, SHA-256, Profilversion, Zeitpunkt.
- **Der Stick ist die Wahrheit** über seinen Inhalt. Die App hält einen Index in Room als Cache und gleicht ihn beim Einstecken/Start ab (Ordner durchsuchen, nur `*.json` lesen). Nach einer Neuinstallation der App genügt es, den Stick wieder auszuwählen. Fortschritt liegt dagegen in der App, je Konto (und in Jellyfin).
- **Ein Stick, mehrere Geräte und Konten**: Der Stick ist an kein Gerät und kein Konto gebunden. Jedes Gerät zeigt und spielt alles, was darauf liegt, auch Titel, die ein anderes Gerät geladen hat oder die das eigene Konto in Jellyfin nicht sieht (für die gleicht es nur keinen Fortschritt ab); alle Nutzer sehen dasselbe, ohne Sonderbehandlung nach Konto. Fortschritt, Einstellungen und die Auftragsliste auf dem Server bleiben je Gerät bzw. Konto.
- **Fehlende Titel melden**: Beim Abgleich meldet die App dem Server (`POST /api/stick/removed`, sobald sie zu Hause ist), welche ihrer heruntergeladenen Titel nicht mehr auf dem Stick liegen, etwa weil ein anderes Gerät sie gelöscht hat; so lassen sie sich wieder auswählen.
- Download: Datei erst als `.<name>.<Geräte-ID>.part` schreiben, nach vollständiger Übertragung und Größen-/Hash-Prüfung umbenennen, danach `item.json` schreiben. Was ohne `item.json` liegt, ist unvollständig: eigene halbe Dateien (eigene Geräte-ID im Namen) setzt die App fort oder löscht sie, fremde lässt sie 7 Tage liegen (ein anderes Gerät kann sie noch fortsetzen) und löscht sie erst danach.

## 6. Android-App

### 6.1 Zu Hause oder unterwegs

- „Zu Hause“ heißt: `GET /healthz` an die eingestellte Server-Adresse antwortet innerhalb von 3 s.
- Geprüft beim Start, bei Netzwechsel (`ConnectivityManager`-Callback) und, solange die App offen ist, jede Minute. Kein Schalter für die Eltern.
- Die Server-Adresse ist `http://10.0.5.5:50230` (Server-VLAN); das Tablet hängt im Familien-VLAN, das in der Firewall des Servers als vertrautes Netz eingetragen ist. Klartext-HTTP; die Netzwerksicherheitskonfiguration erlaubt Klartext allgemein (Android kann keine Adressbereiche, nur Hostnamen eintragen); die App spricht ohnehin nur mit diesem Server.

### 6.2 Bildschirme

- Vier Tabs: **Ansehen** (Auf dem Stick), **Aufträge**, **Hinzufügen**, **Einstellungen**. Das Symbol von Aufträge zeigt den Fortschritt des laufenden Auftrags als Ring und die Zahl der offenen als Abzeichen.
- **Auf dem Stick** (Start): großes „Weiterschauen“ für den zuletzt angefangenen Titel, weitere angefangene darunter, Filme / Serien / Sammlungen; Speicherbalken („87 von 233 GB frei“).
- **Aufträge** (nur zu Hause): der laufende Auftrag groß mit Poster, Fortschritt und Schritten (Vorbereiten › Auf den Stick übertragen › Fertig), darunter „Als Nächstes“ und „Zuletzt auf den Stick gekommen“; Abbrechen und Wiederholen.
- **Hinzufügen** (nur zu Hause): Filme / Serien / Sammlungen, Suche, Details, Staffelauswahl, „Ganze Sammlung“.
- **Statusleiste**: Läuft zu Hause etwas, steht unter „Auf dem Stick“ und „Hinzufügen“ eine Leiste mit dem laufenden Auftrag, seinem Fortschritt, „danach noch N“ und „Alle Aufträge“.
- **Player**: Vollbild, Querformat, große Bedienelemente, ±10 s per Doppeltipp, Ton- und Untertitelauswahl mit den Spurtiteln aus 4.2 (gut erreichbar, ein Tipp auf „Ton“), Helligkeit/Lautstärke per Wischen, Bildschirm bleibt an.
- **Anmelden**: Server-Adresse (vorausgefüllt), Benutzername + Passwort oder „Mit Quick Connect anmelden“ (großer Code, wartet auf Bestätigung).
- **Einstellungen**: Konto (Name, „Abmelden“ bzw. „Anderes Konto“), Qualität, Sprachen, Stick wechseln, „Gesehene löschen“, App-Version und Update, Server-Adresse (unter „Erweitert“). Qualität und Sprachen gelten pro Gerät.

Oberfläche auf Deutsch, große Schrift und Kacheln, keine Fachbegriffe (nicht „transcodieren“, sondern „wird vorbereitet“). **Tablet und Handy**: Layout passt sich der Fenstergröße an (Compose Window Size Classes): auf dem Tablet Poster-Raster und Details nebeneinander, auf dem Handy im Hochformat Listen bzw. schmalere Raster und Details als eigene Seite. Player immer im Querformat.

Als Ablageort taugt jeder Ordner, den die Systemauswahl anbietet: USB-Stick (Standard), SD-Karte oder notfalls der interne Speicher.

### 6.3 Downloads

- WorkManager-Job mit Vordergrund-Benachrichtigung („3 Filme werden übertragen“), WLAN-Sperre, läuft bei ausgeschaltetem Bildschirm weiter.
- Ein Download gleichzeitig, fortsetzbar über `Range`. Fragt den Server alle paar Sekunden nach fertigen Aufträgen, solange welche offen sind.
- Stick abgezogen → Pause mit Hinweis, weiter beim Einstecken.

### 6.4 Wiedergabe

- Media3 ExoPlayer über die SAF-`content://`-URI, HEVC in Hardware (Snapdragon 7s Gen 2).
- Start mit der als Standard markierten Tonspur (Hauptspur); Untertitel standardmäßig aus, erzwungene der laufenden Tonsprache an. Wählt man eine andere Tonspur, merkt sich die App das pro Titel (bei Serien pro Serie).
- Stick während der Wiedergabe abgezogen → Player stoppt mit Meldung, Position bleibt.

### 6.5 Technik

- `applicationId` `dev.welles.moviestick`, `minSdk` 30, `targetSdk` aktuell.
- Kotlin, Compose (Material 3), Koin, Room, Ktor-Client, kotlinx.serialization, Coil (Bilder, auch vom Stick), Media3.
- Selbst-Update-Code nach dem Vorbild von `clients/core/android` aus notes-app (übernommen und vereinfacht, kein gemeinsames Modul).
- Release-Build mit R8, signiert mit eigenem Schlüssel (GitHub-Secrets).

## 7. Versionen, CI und Release

Wie notes-app:

- Jeder Commit auf `main` ist ein Release namens `sha-<kurzer hash>`. Keine Tags.
- `versionCode` = Anzahl der Commits, die `android/` geändert haben; `versionName` = kurzer Hash.
- GitHub Actions:
  - `server.yml`: Tests, Image `ghcr.io/welles/movie-stick:sha-<hash>` mit signierter APK, nach grünem Lauf auf `main` Start von `update-movie-stick.yml` in nixos-config.
  - `android.yml`: Build, Lint, Unit-Tests (auch für Pull Requests, ohne Signatur).
- Image öffentlich (wie notes), es enthält keine Geheimnisse.

## 8. Deployment (welles/nixos-config)

- Stack-ID **23**: Netz `10.10.23.0/24`, App `10.10.23.10`, Port `50230`.
- `modules/stacks/movie_stick/docker-compose.yaml`:
  - Image gepinnt auf `sha-…`, Port `50230:8080/tcp` (alle Schnittstellen; von außen nicht erreichbar, weil der Router den Port weder per IPv4 weiterleitet noch per IPv6 hereinlässt).
  - `devices: /dev/dri/renderD128` (ohne `group_add`, das Gerät ist `0666`).
  - Volumes: `/mnt/bucket/movie_stick/data:/data:rw`, `/mnt/tank/movie_stick/cache:/cache:rw`, `/mnt/tank/movies:/media/movies:ro`, `/mnt/tank/shows:/media/shows:ro`.
  - `extra_hosts: host.docker.internal:host-gateway`. Kein `env_file`: der Dienst braucht kein Secret.
  - Pflichtfelder laut `RULES.md`, Health-Check über `--healthcheck` (wie notes).
- `modules/stacks/default.nix`: `movie_stick` mit `secrets = []`, **keine** `proxies` (kein Caddy, kein DDNS, kein Tunnel), `tmpfiles` für die Datenverzeichnisse (UID 1654).
- `disk-configuration.nix`: Dataset `bucket/movie_stick` (mit Snapshots) und `tank/movie_stick` (ohne Auto-Snapshots, nur Cache) deklarieren (auf dem Server schon angelegt).
- `.github/workflows/update-movie-stick.yml` nach Vorbild von `update-notes.yml`.

## 9. Repository-Struktur

```
server/
  MovieStick.Server/          Host, API, Jellyfin-Client, Aufträge, Transcoder, EF-Migrationen
  MovieStick.Server.Tests/    xUnit
android/                      Gradle-Projekt, ein Modul `app`
docs/spec.md                  diese Spezifikation
docs/decisions.md             Entscheidungslog (während der Umsetzung)
Dockerfile, flake.nix         Image, Dev-Shells (dotnet, Android-SDK, ffmpeg)
.github/workflows/
```

Commits: englische Conventional Commits ohne Scope, kurz und verständlich (`feat: add transcode queue`).

## 10. Tests

- Server: Unit-Tests für Anmeldung und Token-Prüfung (inkl. 401 von Jellyfin → abgemeldet), Spurauswahl, Größenschätzung, Auftragszustände, Cache-Bereinigung; Integrationstest mit einer kleinen generierten Testdatei und `libx265` (ffmpeg in der Dev-Shell/CI); Jellyfin-Client gegen aufgezeichnete Antworten.
- App: Unit-Tests für Stick-Index-Abgleich, Fortschritts-Merge, Update-Zustände; Build + Lint in CI. Auf echtem Gerät prüfe ich nicht (kein Gerät hier); das Testen auf Tablet und Handy machst du.
- Ende-zu-Ende vor dem Urlaub: Anmeldung per Passwort und Quick Connect, Film, Staffel und Sammlung in allen drei Stufen laden, offline abspielen, Fortschritt zu Hause zurück in Jellyfin.

## 11. Nicht-Ziele

- Streaming über das Internet oder Zugriff von außen.
- Musik, Hörbücher, andere Jellyfin-Bibliotheken außer Filme und Serien.
- Einzelne Folgen auswählen (nur ganze Staffeln).
- Chromecast/Fernseher-Ausgabe, mehrere Konten gleichzeitig auf einem Gerät, Play Store.
- Desktop- oder iOS-Client.

## 12. Umsetzungsschritte

1. Gerüst: Repo-Struktur, Flake, README, CI-Grundgerüst.
2. Server: Jellyfin-Client, Anmeldung (Passwort, Quick Connect, Geräte-Token), Katalog-API, Bilder-Proxy.
3. Server: Aufträge, Transcoder (QSV + Fallback), Cache, Datei-Download.
4. Server: Installationsseite, Update-Kanal, Fortschritts-Abgleich, Image.
5. App: Gerüst, zu Hause/unterwegs, Anmeldung, Stick-Auswahl und Index, Layout für Tablet und Handy.
6. App: Katalog, Auswahl, Auftragsstatus, Downloads.
7. App: Player, Fortschritt, Weiterschauen, nächste Folge.
8. App: Einstellungen, Löschen, Selbst-Update.
9. CI/Release, Signatur, nixos-config-Stack und Deploy-Workflow.
10. Test mit echten Filmen, Qualitätsstufen abstimmen.

## 13. Offene Fragen

Keine. Was erst beim Testen entschieden werden kann, steht als Startwert in der Spec (Qualitätsstufen, Erkennung erzwungener PGS-Untertitel).

## 14. Geklärt

- Der Stick steckt am Tablet und wird per WLAN im Heimnetz befüllt; ausgesucht wird in der App.
- Qualität und Sprachen sind in den App-Einstellungen wählbar; die Stufen werden mit echten Filmen abgestimmt.
- Jedes Gerät meldet sich mit einem Jellyfin-Konto an (Passwort oder Quick Connect); das ist zugleich das Schloss des Dienstes und bestimmt Sichtbarkeit und Fortschritt. Kein QR-Koppeln, kein API-Schlüssel, kein Secret.
- Nicht auf die Eltern festgelegt: auch mein Handy mit eigenem Stick; Oberfläche für Tablet und Handy.
- Serien nur als ganze Staffeln. Sammlungen zum Durchsehen und als Ganzes einreihbar, auch offline auf dem Stick sichtbar.
- Je Sprache eine normale Tonspur (die mit den meisten Kanälen; doppelte Fassungen in anderen Formaten entfallen), dazu alle Audiodeskriptionen und Kommentare (klar benannt, nie Standard) und alle Untertitel der gewählten Sprachen.
- Kein Kopieren großer Quellen: Video wird nur kopiert, wenn es schon HEVC und höchstens so groß und so hoch komprimiert wie die Stufe ist.
- Stack wie notes-app (.NET 10, Kotlin/Compose, Image mit APK, Update aus der App).
- Tablet: Xiaomi Redmi Pad Pro (Android 14, HEVC in Hardware).
- Nur LAN plus Jellyfin-Anmeldung. Bild-Untertitel bleiben als Bild-Untertitel erhalten. App-Name „Movie Stick“. Server-Cache 500 GB.
- Tablet im Familien-VLAN, Server unter `10.0.5.5` im Server-VLAN. Meine Eltern melden sich mit ihrem vorhandenen Jellyfin-Konto an.
- Die ZFS-Datasets sind auf dem Server angelegt.
