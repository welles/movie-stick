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
import dev.welles.moviestick.BuildConfig
import dev.welles.moviestick.data.stick.StickState

/** Account, stick, server address and version (spec 6.2). Quality and languages follow with the catalog (step 6). */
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
                OutlinedButton(onClick = app::logout) { Text("Abmelden") }
            } else {
                Text("Nicht angemeldet", style = MaterialTheme.typography.bodyLarge)
                OutlinedButton(onClick = { showLogin = true }) { Text("Anmelden") }
            }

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

            HorizontalDivider()
            Section("App")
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
