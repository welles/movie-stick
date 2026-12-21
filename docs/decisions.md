# Entscheidungen

Was sich während der Umsetzung entschieden hat und nicht schon in der [Spezifikation](spec.md) steht.

## Gerüst

- **Ein Server-Projekt** (`MovieStick.Server`) statt Modulen wie in notes-app: Der Dienst ist klein, eine Aufteilung lohnt sich erst, wenn sie gebraucht wird.
- **Android ohne Kotlin Multiplatform**: nur ein Modul `app` mit Jetpack Compose aus der AndroidX-BOM, kein Desktop-Client (Spec 11).
- **Compose BOM 2026.09.00** statt der neuesten (2026.12.00): Diese verlangt `compileSdk` 37.1, Dev-Shell und CI haben wie notes-app Plattform 37.0.
- **`minSdk` 30** (Android 11): dauerhafter Ordnerzugriff auf USB-Sticks über das Storage Access Framework funktioniert ab da verlässlich; Tablet (Android 14) und aktuelle Handys liegen weit darüber.
- **Server-Adresse als `BuildConfig.DEFAULT_SERVER_URL`** (`http://10.0.5.5:50230`), in den Einstellungen überschreibbar.
