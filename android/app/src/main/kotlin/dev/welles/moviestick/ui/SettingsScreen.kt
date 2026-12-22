package dev.welles.moviestick.ui

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import dev.welles.moviestick.BuildConfig
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.progress.ProgressRules

/** Account, quality, languages, stick, app version with its update, server address (spec 6.2). */
@Composable
fun SettingsScreen(app: AppViewModel, modifier: Modifier = Modifier) {
    val account by app.account.collectAsStateWithLifecycle()
    val accountLoaded by app.accountLoaded.collectAsStateWithLifecycle()
    val stick by app.stick.collectAsStateWithLifecycle()
    val serverUrl by app.serverUrl.collectAsStateWithLifecycle()
    var advanced by rememberSaveable { mutableStateOf(false) }
    var editedUrl by rememberSaveable(serverUrl) { mutableStateOf(serverUrl) }
    var showLogin by rememberSaveable { mutableStateOf(false) }
    var urlInvalid by rememberSaveable { mutableStateOf(false) }
    var confirmWatched by rememberSaveable { mutableStateOf(false) }
    val progress by app.progress.collectAsStateWithLifecycle()
    val deleting by app.deleting.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }?.let(app::stickChosen)
    }

    if (showLogin && account == null) {
        LoginScreen(modifier, onCancel = { showLogin = false })
        return
    }
    showLogin = false

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp)) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Section("Konto")
            val current = account
            if (!accountLoaded) {
                Text("…", style = MaterialTheme.typography.bodyLarge)
            } else if (current != null) {
                Text(current.userName, style = MaterialTheme.typography.bodyLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = app::logout) { Text("Abmelden") }
                    // Logs out and goes straight to the login (spec 6.2).
                    OutlinedButton(onClick = { app.logout(); showLogin = true }) { Text("Anderes Konto") }
                }
            } else {
                Text("Nicht angemeldet", style = MaterialTheme.typography.bodyLarge)
                OutlinedButton(onClick = { showLogin = true }) { Text("Anmelden") }
            }

            Choices(app)

            HorizontalDivider()
            Section("Stick")
            Text(
                when (val s = stick) {
                    StickState.NotChosen -> "Kein Stick ausgewählt"
                    StickState.Reading -> "Stick wird gelesen …"
                    StickState.Missing -> "Stick nicht eingesteckt"
                    StickState.NotWritable -> "Stick schreibgeschützt oder voll"
                    StickState.Unreadable -> "Stick lässt sich nicht lesen"
                    is StickState.Ready -> "${s.content.titles.size} Titel" +
                        (s.freeBytes?.let { " · ${gigabytes(it)} GB frei" } ?: "")
                },
                style = MaterialTheme.typography.bodyLarge,
            )
            OutlinedButton(onClick = { picker.launch(app.stickChooser()) }) {
                Text(if (stick == StickState.NotChosen) "Stick auswählen" else "Stick wechseln")
            }
            (stick as? StickState.Ready)?.let { ready ->
                val watched = remember(ready.content, progress) { ProgressRules.watchedOnStick(ready.content, progress) }
                OutlinedButton(onClick = { confirmWatched = true }, enabled = watched.isNotEmpty() && !deleting) {
                    Text(if (watched.isEmpty()) "Gesehene löschen" else "Gesehene löschen (${watched.size})")
                }
                if (confirmWatched && watched.isNotEmpty()) {
                    ConfirmDelete(
                        DeleteRequest("Gesehene vom Stick löschen?", watched),
                        onConfirm = { confirmWatched = false; app.delete(watched.map { it.id }.toSet()) },
                        onDismiss = { confirmWatched = false },
                    )
                }
            }

            HorizontalDivider()
            Section("App")
            UpdateCard(app, always = true)
            Text("Version ${BuildConfig.VERSION_NAME} · ${app.deviceName}", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Weniger" else "Erweitert") }
            if (advanced) {
                OutlinedTextField(
                    value = editedUrl,
                    onValueChange = { editedUrl = it },
                    label = { Text("Server-Adresse") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (urlInvalid) Text("Bitte eine Adresse wie http://10.0.5.5:50230 eingeben.", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { urlInvalid = !app.setServerUrl(editedUrl) }, enabled = editedUrl.isNotBlank() && editedUrl != serverUrl) {
                    Text("Übernehmen")
                }
                if (account != null) {
                    Text("Eine andere Adresse meldet ab.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
}

/** Quality and languages for new titles (spec 6.2), as the server offers them; per device. */
@Composable
private fun Choices(app: AppViewModel) {
    val meta by app.meta.collectAsStateWithLifecycle()
    val quality by app.quality.collectAsStateWithLifecycle()
    val languages by app.languages.collectAsStateWithLifecycle()
    val offered = meta ?: return
    HorizontalDivider()
    Section("Qualität")
    Text("Gilt für Titel, die neu ausgewählt werden. Höher sieht besser aus und braucht mehr Platz.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val currentQuality = remember(quality, offered) { app.effectiveQuality() }
    offered.qualities.forEach { q ->
        // Video and sound together, per hour of film.
        val perHour = (q.expectedVideoKbps + q.audioKbps) * 3600L * 1000 / 8
        Choice(q.name, "etwa ${size(perHour)} pro Stunde", q.key == currentQuality) { app.setQuality(q.key) }
    }
    HorizontalDivider()
    Section("Sprachen")
    val currentLanguages = remember(languages, offered) { app.effectiveLanguages() }
    offered.languages.forEach { l -> Choice(l.name, null, l.key == currentLanguages) { app.setLanguages(l.key) } }
}

@Composable
private fun Choice(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
