# Movie Stick

Filme, Serien und Sammlungen aus Jellyfin auf einen USB-Stick am Android-Gerät laden und unterwegs ohne Internet schauen. Zu Hause sucht man in der App aus, der Server im Heimnetz macht die Dateien klein, die App lädt sie per WLAN auf den Stick.

Die vollständige Beschreibung steht in [`docs/spec.md`](docs/spec.md), Entscheidungen während der Umsetzung in [`docs/decisions.md`](docs/decisions.md).

| Teil | Technik | Ordner |
|---|---|---|
| Server | .NET 10, ASP.NET Core, SQLite, ffmpeg (Intel QSV) | `server/` |
| Android-App | Kotlin, Jetpack Compose, Media3 | `android/` |

Läuft als Stack `movie_stick` in [welles/nixos-config](https://github.com/welles/nixos-config), nur im Heimnetz.

## Lokal entwickeln

Voraussetzung: Nix mit Flakes.

Server (Port 5230):

```bash
nix develop
cd server
dotnet test
dotnet run --project MovieStick.Server
curl http://localhost:5230/healthz
```

Android-App (Dev-Shell mit Android-SDK, einmalig ~1 GB):

```bash
nix develop .#android
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

Image:

```bash
docker build -t movie-stick:dev .
```

## Commits

Englische Conventional Commits ohne Scope, kurz und verständlich, z. B. `feat: add transcode queue`.
