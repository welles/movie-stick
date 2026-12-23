package dev.welles.moviestick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.download.DownloadStatus
import dev.welles.moviestick.data.jobs.JobLines
import dev.welles.moviestick.data.jobs.JobLines.Step
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The jobs as the shell, the "Aufträge" tab and the status bar see them. */
class JobsViewModel(private val container: AppContainer) : ViewModel() {
    val jobs: StateFlow<List<JobInfo>> = container.jobs.jobs
    val downloads: StateFlow<DownloadStatus> = container.downloads.status
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    val token: String? get() = container.session.token
    fun poster(itemId: String): String = container.api.imageUrl(itemId, null, 200)

    suspend fun refresh() = container.jobs.refresh()

    fun cancel(job: JobInfo) = act { container.jobs.cancel(job) }

    // A transfer failed here needs no server: tried again also while the place is still being checked.
    fun retry(job: JobInfo) {
        if (container.jobs.failedHere(job)) viewModelScope.launch { container.jobs.retry(job) } else act { container.jobs.retry(job) }
    }

    private fun act(block: suspend () -> Unit) {
        if (!container.jobs.online) {
            _messages.tryEmit("Einen Moment, die Verbindung wird noch geprüft")
            return
        }
        viewModelScope.launch {
            try {
                block()
            } catch (e: ApiException) {
                _messages.tryEmit(e.message)
            }
        }
    }
}

/** "Aufträge" (spec 6.2): on top what happens right now, then what comes next, then what reached the stick lately. */
@Composable
fun JobsScreen(vm: JobsViewModel, modifier: Modifier = Modifier) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val status by vm.downloads.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm) { vm.messages.collect { snackbar.showSnackbar(it) } }

    val current = JobLines.current(jobs, status)
    val next = JobLines.open(jobs).filter { it.id != current?.job?.id }
    val done = JobLines.done(jobs)

    Box(modifier.fillMaxSize()) {
        if (current == null && done.isEmpty()) {
            Message(Modifier, "Gerade läuft nichts.\nTitel wählt man unter „Hinzufügen“.")
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                status.paused?.takeIf { JobLines.open(jobs).any { it.state == "ready" } }?.let { reason ->
                    item {
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(reason, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                current?.let { item(key = "now") { NowCard(vm, it) } }
                if (next.isNotEmpty()) {
                    item { Heading("Als Nächstes") }
                    items(next, key = { it.id }) { job -> JobCard(vm, JobLines.line(job, status)) }
                }
                if (done.isNotEmpty()) {
                    item { Heading("Zuletzt auf den Stick gekommen") }
                    items(done, key = { it.id }) { job -> JobCard(vm, JobLines.line(job, status)) }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp),
    )
}

/** The big card for what happens right now, with the way to the stick in three steps. */
@Composable
private fun NowCard(vm: JobsViewModel, line: JobLines.Line) {
    val warm = MaterialTheme.colorScheme.secondaryContainer
    Box(
        Modifier.fillMaxWidth().posterFrame(8.dp, RoundedCornerShape(22.dp))
            .background(Brush.horizontalGradient(listOf(warm.copy(alpha = 0.55f), warm))),
    ) {
        Row(Modifier.padding(18.dp), horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
            JobPoster(line.job, vm::poster, vm.token, 84.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(JobLines.title(line.job), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(line.text, style = MaterialTheme.typography.titleMedium, color = if (line.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer)
                line.fraction?.let {
                    LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().height(8.dp), gapSize = 0.dp, drawStopIndicator = {})
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Steps(line.step, Modifier.weight(1f))
                    size(line.job)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            Actions(vm, line)
        }
    }
}

/** "1 Vorbereiten › 2 Auf den Stick übertragen › 3 Fertig", the current step stressed. */
@Composable
private fun Steps(step: Step, modifier: Modifier = Modifier) {
    val now = when (step) {
        Step.Waiting, Step.Preparing -> 0
        Step.Prepared, Step.Transferring -> 1
        Step.OnStick -> 2
        Step.Failed -> -1
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Vorbereiten", "Auf den Stick übertragen", "Fertig").forEachIndexed { index, label ->
            if (index > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "${index + 1} $label",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (index == now) FontWeight.Bold else FontWeight.Normal,
                color = if (index == now) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun JobCard(vm: JobsViewModel, line: JobLines.Line) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            JobPoster(line.job, vm::poster, vm.token, 44.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(JobLines.title(line.job), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(line.text.takeIf { line.step != Step.OnStick }, size(line.job)).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (line.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                line.fraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth(), gapSize = 0.dp, drawStopIndicator = {}) }
            }
            if (line.step == Step.OnStick) {
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer, shape = CircleShape) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Auf dem Stick", style = MaterialTheme.typography.labelLarge)
                    }
                }
            } else {
                Actions(vm, line)
            }
        }
    }
}

@Composable
private fun Actions(vm: JobsViewModel, line: JobLines.Line) {
    if (line.step == Step.OnStick) return
    Row {
        if (line.failed) IconButton(onClick = { vm.retry(line.job) }, modifier = Modifier.size(52.dp)) { Icon(Icons.Default.Refresh, contentDescription = "Erneut versuchen") }
        IconButton(onClick = { vm.cancel(line.job) }, modifier = Modifier.size(52.dp)) {
            Icon(Icons.Default.Close, contentDescription = "Abbrechen", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "ca. 250 MB" while it is an estimate, the size once known. */
private fun size(job: JobInfo): String? =
    job.bytes.takeIf { it > 0 }?.let { (if (job.bytesAreEstimate && job.state != "downloaded") "ca. " else "") + size(it) }
