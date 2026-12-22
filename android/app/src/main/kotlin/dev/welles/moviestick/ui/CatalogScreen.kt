package dev.welles.moviestick.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.welles.moviestick.data.api.Estimate
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.api.LibraryItem
import dev.welles.moviestick.data.download.DownloadPlan
import dev.welles.moviestick.data.download.DownloadStatus
import dev.welles.moviestick.data.stick.StickState
import kotlinx.coroutines.delay
import java.util.Locale

/** The "Hinzufügen" tab at home (spec 3.2, 6.2): lists, details beside them on a tablet or on their own on a phone. */
@Composable
fun CatalogScreen(online: Boolean, modifier: Modifier = Modifier) {
    val vm = containerViewModel { CatalogViewModel(it) }
    // Also loads what is missing once the home check answered.
    LaunchedEffect(online) { if (online) vm.wentOnline() }
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    val warning by vm.spaceWarning.collectAsStateWithLifecycle()

    // Search as one types, after a short pause.
    LaunchedEffect(vm.search) {
        if (vm.search.trim() == vm.searched) return@LaunchedEffect
        delay(400)
        if (vm.section != CatalogViewModel.Section.Jobs) vm.reload()
    }
    // The jobs' state, every few seconds while the screen is visible.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.refreshJobs()
                delay(3_000)
            }
        }
    }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.messageShown()
        }
    }
    BackHandler(vm.stack.isNotEmpty()) { vm.back() }

    warning?.let { w ->
        AlertDialog(
            onDismissRequest = vm::dismissSpaceWarning,
            title = { Text("Nicht genug Platz") },
            text = { Text("Zusammen mit dem, was schon unterwegs ist, braucht das etwa ${size(w.neededBytes)}. Auf dem Stick sind noch ${size(w.freeBytes)} frei.") },
            confirmButton = { TextButton(onClick = { vm.choose(w.itemId, null, force = true) }) { Text("Trotzdem") } },
            dismissButton = { TextButton(onClick = vm::dismissSpaceWarning) { Text("Abbrechen") } },
        )
    }

    Box(modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 840.dp
            val detail = vm.stack.lastOrNull()
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    Lists(vm, Modifier.weight(1f))
                    if (detail != null) {
                        VerticalDivider()
                        DetailPane(vm, detail, Modifier.width(460.dp).fillMaxHeight())
                    }
                }
            } else if (detail != null) {
                DetailPane(vm, detail, Modifier.fillMaxSize())
            } else {
                Lists(vm, Modifier.fillMaxSize())
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun Lists(vm: CatalogViewModel, modifier: Modifier) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val open = jobs.count { it.isOpen }
    Column(modifier) {
        SecondaryScrollableTabRow(selectedTabIndex = vm.section.ordinal, edgePadding = 8.dp) {
            CatalogViewModel.Section.entries.forEach { entry ->
                val label = if (entry == CatalogViewModel.Section.Jobs && open > 0) "${entry.label} ($open)" else entry.label
                Tab(selected = vm.section == entry, onClick = { vm.select(entry) }, text = { Text(label) })
            }
        }
        if (vm.section == CatalogViewModel.Section.Jobs) {
            JobList(vm, Modifier.fillMaxSize())
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = vm.search,
                    onValueChange = { vm.search = it },
                    placeholder = { Text("Suchen") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = { if (vm.search.isNotEmpty()) IconButton(onClick = { vm.search = "" }) { Icon(Icons.Default.Close, contentDescription = "Leeren") } },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                CatalogViewModel.Sort.entries.forEach { sort ->
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = vm.sort == sort, onClick = { vm.sortBy(sort) }, label = { Text(sort.label) })
                }
            }
            CatalogGrid(vm, jobs)
        }
    }
}

@Composable
private fun CatalogGrid(vm: CatalogViewModel, jobs: List<JobInfo>) {
    val list by vm.list.collectAsStateWithLifecycle()
    val stick by vm.stick.collectAsStateWithLifecycle()
    val onStick = remember(stick) {
        val content = (stick as? StickState.Ready)?.content
        (content?.titles?.map { it.id }.orEmpty() + content?.series?.map { it.info.jellyfinId }.orEmpty()).toSet()
    }
    val chosen = remember(jobs) { jobs.filter { it.isOpen }.flatMap { listOf(it.itemId, it.sourceItemId) }.toSet() }

    when {
        list.items.isEmpty() && list.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        list.items.isEmpty() && list.error != null -> Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(list.error!!, Modifier.padding(horizontal = 24.dp), textAlign = TextAlign.Center)
            TextButton(onClick = vm::reload) { Text("Erneut versuchen") }
        }
        list.items.isEmpty() -> Message(Modifier, if (vm.search.isBlank()) "Hier ist nichts" else "Nichts gefunden")
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            modifier = Modifier.fillMaxSize(),
            state = vm.gridState,
        ) {
            itemsIndexed(list.items, key = { _, item -> item.id }) { index, item ->
                if (index >= list.items.size - 12) LaunchedEffect(list.items.size) { vm.loadMore(auto = true) }
                val badge = when {
                    item.id in onStick -> "Auf dem Stick"
                    item.id in chosen -> "Kommt auf den Stick"
                    else -> null
                }
                CatalogTile(vm, item, badge) { vm.open(item) }
            }
            // A later page failed: say so, with a way to try again.
            if (list.error != null && !list.loading) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(list.error!!, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { vm.loadMore() }) { Text("Erneut versuchen") }
                }
            }
            if (list.loading) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun CatalogTile(vm: CatalogViewModel, item: LibraryItem, badge: String?, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp))) {
            ServerImage(vm.imageUrl(item.id, item.imageTag, 300), vm.token, item.name, Modifier.fillMaxSize())
            if (item.played) {
                Icon(
                    Icons.Default.CheckCircle, contentDescription = "Gesehen",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(50)),
                )
            }
            if (badge != null) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.align(Alignment.BottomStart).padding(6.dp), shape = RoundedCornerShape(8.dp)) {
                    Text(badge, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val subtitle = when (item.type) {
            "series" -> item.childCount?.let { if (it == 1) "1 Folge" else "$it Folgen" }
            "collection" -> item.childCount?.let { if (it == 1) "1 Film" else "$it Filme" }
            else -> item.year?.toString()
        }
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun DetailPane(vm: CatalogViewModel, detail: CatalogViewModel.Detail, modifier: Modifier) {
    val askNotifications = notificationPermission()
    val choose: (String, Estimate?) -> Unit = { id, estimate ->
        askNotifications()
        vm.choose(id, estimate)
    }
    val item = detail.item
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 32.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Zurück") }
                Text(item.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp)) {
                ServerImage(
                    vm.imageUrl(item.id, item.imageTag, 400), vm.token, item.name,
                    Modifier.width(140.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(12.dp)),
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val details = detail.details
                    listOfNotNull(
                        details?.year?.toString(),
                        details?.runtimeSeconds?.takeIf { item.type == "movie" }?.let { duration(it) },
                        details?.officialRating,
                    ).takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · "), style = MaterialTheme.typography.bodyLarge) }
                    if (details?.genres?.isNotEmpty() == true) Text(details.genres.take(3).joinToString(", "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (item.played) Text("Gesehen", color = MaterialTheme.colorScheme.primary)
                    if (item.type == "movie") ChooseButton(detail.estimate, "Auf den Stick") { choose(item.id, detail.estimate) }
                }
            }
        }
        detail.details?.overview?.let { overview ->
            item { Text(overview, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge) }
        }
        if (detail.loading) item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        detail.error?.let { item { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) } }

        if (item.type == "series") {
            items(detail.seasons, key = { it.id }) { season ->
                val estimate = detail.seasonEstimates[season.id]
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(season.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            listOfNotNull(
                                if (season.episodeCount == 1) "1 Folge" else "${season.episodeCount} Folgen",
                                estimate?.takeIf { it.alreadyOnDevice in 1..<it.count }?.let { "${it.alreadyOnDevice} schon ausgewählt" },
                                estimate?.takeIf { it.alreadyOnDevice < it.count }?.let { "ca. ${size(it.estimatedBytes)}" },
                                if (season.played) "gesehen" else null,
                            ).joinToString(" · "),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ChooseButton(estimate, "Auf den Stick", compact = true) { choose(season.id, estimate) }
                }
            }
        }

        if (item.type == "collection") {
            item {
                val estimate = detail.estimate
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    val missing = estimate?.let { it.count - it.alreadyOnDevice }
                    ChooseButton(
                        estimate,
                        if (missing != null && missing > 0) "Ganze Sammlung auf den Stick ($missing ${if (missing == 1) "Film" else "Filme"}, ca. ${size(estimate.estimatedBytes)})"
                        else "Ganze Sammlung auf den Stick",
                    ) { choose(item.id, estimate) }
                }
            }
            items(detail.movies, key = { it.id }) { movie ->
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().clickable { vm.open(movie, nested = true) }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ServerImage(
                        vm.imageUrl(movie.id, movie.imageTag, 200), vm.token, movie.name,
                        Modifier.width(56.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(movie.name, style = MaterialTheme.typography.titleMedium)
                        Text(listOfNotNull(movie.year?.toString(), if (movie.played) "gesehen" else null).joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** "Auf den Stick", or what is already the case. */
@Composable
private fun ChooseButton(estimate: Estimate?, label: String, compact: Boolean = false, onClick: () -> Unit) {
    when {
        estimate == null -> Unit
        estimate.count == 0 -> Text("Keine Datei vorhanden", color = MaterialTheme.colorScheme.onSurfaceVariant)
        estimate.alreadyOnDevice >= estimate.count -> Text("Ausgewählt", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
        compact -> OutlinedButton(onClick = onClick) { Text(label) }
        else -> Column {
            Button(onClick = onClick) { Text(label) }
            if (estimate.alreadyOnDevice == 0 && estimate.count == 1) {
                Text("ca. ${size(estimate.estimatedBytes)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The transfers' notification needs the permission on Android 13+; asked once, when the first title is chosen. */
@Composable
private fun notificationPermission(): () -> Unit {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return {}
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun JobList(vm: CatalogViewModel, modifier: Modifier) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val status by vm.downloads.collectAsStateWithLifecycle()
    // Known states only: a cancelled job (or a newer state) is neither open nor on the stick.
    val open = jobs.filter { it.state in setOf("queued", "transcoding", "ready", "failed") }
    val done = jobs.filter { it.state == "downloaded" }.takeLast(30).reversed()
    if (open.isEmpty() && done.isEmpty()) return Message(modifier, "Noch nichts ausgewählt")
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 32.dp)) {
        status.paused?.takeIf { open.any { it.state == "ready" } }?.let { reason ->
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Text(reason, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        items(open, key = { it.id }) { job -> JobRow(vm, job, status) }
        if (done.isNotEmpty()) {
            item { Text("Auf dem Stick", Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary) }
            items(done, key = { it.id }) { job -> JobRow(vm, job, status) }
        }
    }
}

@Composable
private fun JobRow(vm: CatalogViewModel, job: JobInfo, status: DownloadStatus) {
    val transfer = status.transfer?.takeIf { it.jobId == job.id }
    val localError = status.failed[job.id]
    val (text, progress) = when {
        transfer != null -> "Wird übertragen (${percent(transfer.done, transfer.total)} %)" to fraction(transfer.done, transfer.total)
        localError != null -> "Übertragung fehlgeschlagen: $localError" to null
        job.state == "queued" -> "Wartet" to null
        job.state == "transcoding" -> "Wird vorbereitet (${((job.progress ?: 0.0) * 100).toInt()} %)" to (job.progress ?: 0.0).toFloat()
        job.state == "ready" -> "Fertig vorbereitet, wartet auf Übertragung" to null
        job.state == "failed" -> "Konnte nicht vorbereitet werden" to null
        else -> "Auf dem Stick" to null
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(DownloadPlan.title(job), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(text, job.bytes.takeIf { it > 0 && job.state != "downloaded" }?.let { (if (job.bytesAreEstimate) "ca. " else "") + size(it) }).joinToString(" · "),
                color = if (localError != null || job.state == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        }
        if (localError != null || job.state == "failed") {
            IconButton(onClick = { vm.retry(job) }) { Icon(Icons.Default.Refresh, contentDescription = "Erneut versuchen") }
        }
        if (job.state != "downloaded") {
            IconButton(onClick = { vm.cancel(job) }, modifier = Modifier.size(48.dp)) { Icon(Icons.Default.Close, contentDescription = "Abbrechen") }
        }
    }
}

private fun fraction(done: Long, total: Long): Float = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
private fun percent(done: Long, total: Long): Int = (fraction(done, total) * 100).toInt()

/** "1,3 GB" or "650 MB". */
fun size(bytes: Long): String =
    if (bytes >= 1_000_000_000) String.format(Locale.GERMANY, "%.1f GB", bytes / 1e9)
    else String.format(Locale.GERMANY, "%d MB", (bytes / 1_000_000).coerceAtLeast(1))

/** "1 Std. 52 Min." */
private fun duration(seconds: Long): String {
    val minutes = (seconds + 30) / 60
    return if (minutes >= 60) "${minutes / 60} Std. ${minutes % 60} Min." else "$minutes Min."
}
