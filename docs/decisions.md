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
