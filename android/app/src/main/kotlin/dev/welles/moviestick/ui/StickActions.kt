package dev.welles.moviestick.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.welles.moviestick.data.stick.StickTitle
import dev.welles.moviestick.data.update.UpdateState
import dev.welles.moviestick.data.update.release
import dev.welles.moviestick.ui.player.displayName

/** What a confirmation deletes: [heading] names it ("Staffel 2 löschen?"). */
data class DeleteRequest(val heading: String, val titles: List<StickTitle>)

/** The confirmation before deleting (spec 3.4): what goes, and how much space that frees. */
@Composable
fun ConfirmDelete(request: DeleteRequest, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val bytes = request.titles.sumOf { it.sizeBytes }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(request.heading) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (request.titles.size > 1) {
                    request.titles.forEach { Text("• ${listName(it)}", style = MaterialTheme.typography.bodyLarge) }
                    Spacer(Modifier.padding(top = 4.dp))
                }
                Text(
                    "Gibt ${size(bytes)} auf dem Stick frei. Der Fortschritt bleibt gespeichert; zu Hause lässt sich alles wieder hinzufügen.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.heightIn(min = 56.dp),
            ) {
                Text(if (request.titles.size == 1) "Löschen" else "${request.titles.size} Titel löschen", fontSize = 18.sp)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen", fontSize = 18.sp) } },
    )
}

/** "Babylon Berlin · S01E02 · Name" or the movie's name. */
private fun listName(title: StickTitle): String =
    title.item.item.seriesName?.takeIf { title.isEpisode }?.let { "$it · ${displayName(title)}" } ?: displayName(title)

/** The update card (spec 3.6): on the stick page only when there is something to do, in the settings always. */
@Composable
fun UpdateCard(app: AppViewModel, modifier: Modifier = Modifier, always: Boolean = false) {
    val state by app.update.collectAsStateWithLifecycle()
    val transferring by app.transferring.collectAsStateWithLifecycle()
    val release = state.release
    if (!always && release == null) return
    val s = state
    Card(
        modifier.fillMaxWidth(),
        colors = if (release != null) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.SystemUpdate, contentDescription = null)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    when (s) {
                        UpdateState.Idle -> if (dev.welles.moviestick.BuildConfig.DEBUG) "Entwicklerversion: keine Updates" else "Updates kommen zu Hause vom Server"
                        UpdateState.Checking -> "Suche nach Updates …"
                        UpdateState.UpToDate -> "Die App ist aktuell"
                        is UpdateState.Failed -> if (release != null) "Update fehlgeschlagen" else s.message
                        is UpdateState.Ready -> "Neue Version ${release?.info?.versionName.orEmpty()} ist geladen"
                        else -> "Neue Version ${release?.info?.versionName.orEmpty()}"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                val detail = when {
                    s is UpdateState.Failed && release != null -> s.message
                    s is UpdateState.NeedsPermission -> "Bitte „Movie Stick“ das Installieren erlauben, dann geht es weiter."
                    s is UpdateState.Downloading -> "Wird geladen …"
                    s is UpdateState.Installing -> "Wird installiert. Die App schließt sich dabei, danach bitte neu öffnen."
                    // Loaded while the app was busy (a film, stick work): installs on this tap.
                    s is UpdateState.Ready && !transferring -> "Zum Installieren tippen. Die App schließt sich dabei, danach neu öffnen."
                    release != null && transferring -> "Nach der Übertragung auf den Stick"
                    release != null -> "${size(release.info.size)} · die App schließt sich dabei, danach neu öffnen"
                    else -> null
                }
                detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (s is UpdateState.Downloading) {
                    val progress = s.progress
                    if (progress != null) LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Spacer(Modifier.width(16.dp))
            when {
                release != null && s !is UpdateState.Downloading -> Button(
                    onClick = app::installUpdate,
                    // Installing restarts the app and would stop the transfer (spec 3.6).
                    enabled = !transferring || s is UpdateState.Installing,
                    modifier = Modifier.heightIn(min = 56.dp),
                ) {
                    Text(
                        when (s) {
                            is UpdateState.Installing -> "Fortsetzen"
                            is UpdateState.Ready -> "Jetzt installieren"
                            else -> "Aktualisieren"
                        },
                        fontSize = 18.sp,
                    )
                }
                always && release == null && s != UpdateState.Checking && !dev.welles.moviestick.BuildConfig.DEBUG ->
                    TextButton(onClick = app::checkUpdate) { Text("Suchen") }
            }
        }
    }
}
