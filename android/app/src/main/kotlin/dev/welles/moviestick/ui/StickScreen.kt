package dev.welles.moviestick.ui

import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.lazy.grid.LazyGridScope
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.stick.StickTitle
import java.util.Locale
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import dev.welles.moviestick.data.db.ProgressEntity
import dev.welles.moviestick.data.progress.ProgressRules
import dev.welles.moviestick.data.stick.StickContent
import dev.welles.moviestick.ui.player.PlayerActivity
import dev.welles.moviestick.ui.player.displayName

/** What is on the stick (spec 3.3): movies, series, collections; works without network. */
@Composable
fun StickScreen(app: AppViewModel, modifier: Modifier = Modifier) {
    val state by app.stick.collectAsStateWithLifecycle()
    Column(modifier.fillMaxSize()) {
        // A new app version (spec 3.6) on top, whatever the stick does.
        UpdateCard(app, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        val inner = Modifier.weight(1f)
        when (val stick = state) {
            StickState.NotChosen -> ChooseStick(app, inner)
            StickState.Reading -> Box(inner.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            StickState.Missing -> Message(inner, "Stick einstecken")
            StickState.NotWritable -> Message(inner, "Der Stick ist schreibgeschützt oder voll")
            StickState.Unreadable -> Message(inner, "Der Stick lässt sich nicht lesen")
            is StickState.Ready -> StickContentScreen(app, stick, inner)
        }
    }
}

/** The system's folder picker; the user picks the stick (spec 3.1). */
@Composable
fun ChooseStick(app: AppViewModel, modifier: Modifier = Modifier, label: String = "Stick auswählen") {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }?.let(app::stickChosen)
    }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Button(onClick = { picker.launch(app.stickChooser()) }) {
            Icon(Icons.Default.Usb, contentDescription = null)
            Spacer(Modifier.size(8.dp))
            Text(label)
        }
    }
}

@Composable
fun Message(modifier: Modifier, text: String) {
    Box(modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    }
}

private enum class Section(val label: String) { Movies("Filme"), Series("Serien"), Collections("Sammlungen") }

@Composable
private fun StickContentScreen(app: AppViewModel, stick: StickState.Ready, modifier: Modifier) {
    var section by rememberSaveable { mutableStateOf(Section.Movies) }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    var openCollection by rememberSaveable { mutableStateOf<String?>(null) }
    var resume by remember { mutableStateOf<StickTitle?>(null) }
    var actions by remember { mutableStateOf<StickTitle?>(null) }
    var deleteRequest by remember { mutableStateOf<DeleteRequest?>(null) }
    var seasonChoice by remember { mutableStateOf<String?>(null) }
    val progress by app.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val content = stick.content

    fun start(title: StickTitle, fromStart: Boolean) = context.startActivity(PlayerActivity.intent(context, title.id, fromStart))

    // "Fortsetzen ab 0:42:10" / "Von vorn" for a started title, else it plays at once (spec 3.3). Not "from the
    // start": before the progress is loaded, the player still finds a stored position itself.
    fun open(title: StickTitle) {
        if (ProgressRules.inProgress(progress[title.id])) resume = title else start(title, fromStart = false)
    }

    fun tile(title: StickTitle, label: String, image: String?, subtitle: String? = null) = Tile(
        key = title.id,
        title = label,
        image = image,
        subtitle = subtitle,
        progress = progress[title.id]?.takeIf(ProgressRules::inProgress)?.let { p ->
            (p.positionSeconds / title.item.item.runtimeSeconds.coerceAtLeast(1.0)).toFloat().coerceIn(0.02f, 1f)
        },
        watched = progress[title.id]?.played == true,
        onLongClick = { actions = title },
        onClick = { open(title) },
    )

    fun movieTile(movie: StickTitle) = tile(movie, movie.item.item.name, movie.posterUri, movie.item.item.year?.toString())

    // Deleted (here or by another device): back to the list.
    LaunchedEffect(content, stick.refreshing, openSeries, openCollection) {
        if (stick.refreshing) return@LaunchedEffect
        if (openSeries != null && content.series.none { it.info.jellyfinId == openSeries }) openSeries = null
        if (openCollection != null && content.collections.none { it.info.jellyfinId == openCollection }) openCollection = null
    }

    BackHandler(openSeries != null || openCollection != null) {
        openSeries = null
        openCollection = null
    }

    Column(modifier.fillMaxSize()) {
        SpaceBar(stick)
        if (stick.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth())
        val empty = if (stick.refreshing) "Der Stick wird gelesen …" else null
        when {
            openSeries != null -> {
                val series = content.series.firstOrNull { it.info.jellyfinId == openSeries }
                DetailHeader(series?.info?.name ?: "", onBack = { openSeries = null }, onDelete = { seasonChoice = openSeries })
                val episodes = content.episodes(openSeries!!)
                val seasons = episodes.map { it.item.item.seasonNumber ?: 0 }.distinct()
                // Series → seasons → episodes (spec 3.3); the season of the last watched episode first.
                val latest = episodes.filter { progress[it.id].let { p -> ProgressRules.inProgress(p) || p?.played == true } }
                    .maxByOrNull { progress[it.id]!!.updatedAt }
                var season by rememberSaveable(openSeries) {
                    mutableStateOf(latest?.let { it.item.item.seasonNumber ?: 0 } ?: seasons.firstOrNull { it != 0 } ?: seasons.firstOrNull() ?: 0)
                }
                // The chosen season was deleted: the first one left.
                if (season !in seasons) seasons.firstOrNull { it != 0 }?.let { season = it } ?: seasons.firstOrNull()?.let { season = it }
                if (seasons.size > 1) {
                    PrimaryScrollableTabRow(selectedTabIndex = seasons.indexOf(season).coerceAtLeast(0), edgePadding = 16.dp) {
                        seasons.forEach { number ->
                            Tab(selected = season == number, onClick = { season = number }, text = { Text(seasonLabel(number), fontSize = 18.sp) })
                        }
                    }
                }
                PosterGrid(
                    episodes.filter { (it.item.item.seasonNumber ?: 0) == season || season !in seasons }.map { episode ->
                        val meta = episode.item.item
                        tile(
                            episode,
                            "${meta.episodeNumber ?: 0}. ${meta.name}",
                            episode.posterUri ?: meta.seasonNumber?.let { series?.seasonPosters?.get(it) } ?: series?.posterUri,
                            subtitle = episodeSubtitle(meta.runtimeSeconds, progress[episode.id]),
                        )
                    },
                    wide = true,
                )
            }
            openCollection != null -> {
                val collection = content.collections.firstOrNull { it.info.jellyfinId == openCollection }
                DetailHeader(collection?.info?.name ?: "", onBack = { openCollection = null }, onDelete = {
                    collection?.let { deleteRequest = DeleteRequest("Sammlung „${it.info.name}“ vom Stick löschen?", content.collectionMovies(it.info.jellyfinId)) }
                })
                val ids = collection?.info?.movieIds.orEmpty()
                PosterGrid(ids.mapNotNull { id -> content.movies.firstOrNull { it.id == id } }.map(::movieTile))
            }
            else -> {
                val continueWatching = remember(content, progress) { ProgressRules.continueWatching(content, progress) }
                // Scrolls as one: the stage, what else was started, the sections and their posters.
                val header: LazyGridScope.() -> Unit = {
                    continueWatching.firstOrNull()?.let { first ->
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            ContinueHero(first, progress[first.id], content, onResume = { start(first, fromStart = false) }, onFromStart = { start(first, fromStart = true) })
                        }
                    }
                    if (continueWatching.size > 1) item(span = { GridItemSpan(maxLineSpan) }) {
                        Column { ContinueRow(continueWatching.drop(1), progress, content) { start(it, fromStart = false) } }
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SectionPills(Section.entries, section, { it.label }, { section = it }, Modifier.padding(top = 4.dp), horizontalPadding = 0.dp)
                    }
                }
                val emptyText = when (section) {
                    Section.Movies -> "Noch keine Filme auf dem Stick".takeIf { content.movies.isEmpty() }
                    Section.Series -> "Noch keine Serien auf dem Stick".takeIf { content.series.isEmpty() }
                    Section.Collections -> "Noch keine Sammlungen auf dem Stick".takeIf { content.collections.isEmpty() }
                }?.let { empty ?: it }
                // One grid for all sections: switching keeps the place (the pills stay where they were tapped).
                val tiles = if (emptyText != null) emptyList() else when (section) {
                    Section.Movies -> content.movies.map(::movieTile)
                    Section.Series -> content.series.map { s ->
                        val episodes = content.episodes(s.info.jellyfinId)
                        val count = episodes.size
                        Tile(
                            s.info.jellyfinId,
                            s.info.name,
                            s.posterUri,
                            subtitle = if (count == 1) "1 Folge" else "$count Folgen",
                            watched = episodes.isNotEmpty() && episodes.all { progress[it.id]?.played == true },
                            onLongClick = { deleteRequest = DeleteRequest("„${s.info.name}“ ganz vom Stick löschen?", episodes) },
                        ) { openSeries = s.info.jellyfinId }
                    }
                    Section.Collections -> content.collections.map { c ->
                        val here = c.info.movieIds.count { id -> content.titles.any { it.id == id } }
                        Tile(c.info.jellyfinId, c.info.name, c.posterUri, subtitle = "$here von ${maxOf(c.info.total, here)} Filmen", onLongClick = {
                            deleteRequest = DeleteRequest("Sammlung „${c.info.name}“ vom Stick löschen?", content.collectionMovies(c.info.jellyfinId))
                        }) {
                            openCollection = c.info.jellyfinId
                        }
                    }
                }
                PosterGrid(tiles, header = header, emptyText = emptyText)
            }
        }
    }

    resume?.let { title ->
        val position = progress[title.id]?.positionSeconds ?: 0
        AlertDialog(
            onDismissRequest = { resume = null },
            title = { Text(displayName(title)) },
            text = null,
            confirmButton = {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { resume = null; start(title, fromStart = false) }, modifier = Modifier.heightIn(min = 56.dp)) {
                        Text("Fortsetzen ab ${clock(position)}", fontSize = 18.sp)
                    }
                    OutlinedButton(onClick = { resume = null; start(title, fromStart = true) }, modifier = Modifier.heightIn(min = 56.dp)) {
                        Text("Von vorn", fontSize = 18.sp)
                    }
                }
            },
        )
    }

    actions?.let { title ->
        val watched = progress[title.id]?.played == true
        AlertDialog(
            onDismissRequest = { actions = null },
            title = { Text(displayName(title)) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { actions = null; app.mark(title.id, !watched) }, modifier = Modifier.heightIn(min = 56.dp)) {
                        Text(if (watched) "Als ungesehen markieren" else "Als gesehen markieren", fontSize = 18.sp)
                    }
                    OutlinedButton(
                        onClick = { actions = null; deleteRequest = DeleteRequest("„${displayName(title)}“ vom Stick löschen?", listOf(title)) },
                        modifier = Modifier.heightIn(min = 56.dp),
                    ) { Text("Vom Stick löschen", fontSize = 18.sp) }
                }
            },
            dismissButton = { TextButton(onClick = { actions = null }) { Text("Abbrechen", fontSize = 18.sp) } },
        )
    }

    // In a series: a season as a whole, or the whole series (spec 3.4).
    seasonChoice?.let { seriesId ->
        val series = content.series.firstOrNull { it.info.jellyfinId == seriesId }
        val seasons = content.episodes(seriesId).map { it.item.item.seasonNumber ?: 0 }.distinct()
        AlertDialog(
            onDismissRequest = { seasonChoice = null },
            title = { Text("Was soll vom Stick?") },
            // In the scrolling text slot: a series may have many seasons.
            text = {
                Column(
                    Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (seasons.size > 1) seasons.forEach { number ->
                        OutlinedButton(
                            onClick = {
                                seasonChoice = null
                                deleteRequest = DeleteRequest("${seasonLabel(number)} von „${series?.info?.name.orEmpty()}“ löschen?", content.season(seriesId, number))
                            },
                            modifier = Modifier.heightIn(min = 56.dp),
                        ) { Text(seasonLabel(number), fontSize = 18.sp) }
                    }
                    OutlinedButton(
                        onClick = {
                            seasonChoice = null
                            deleteRequest = DeleteRequest("„${series?.info?.name.orEmpty()}“ ganz vom Stick löschen?", content.episodes(seriesId))
                        },
                        modifier = Modifier.heightIn(min = 56.dp),
                    ) { Text("Ganze Serie", fontSize = 18.sp) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { seasonChoice = null }) { Text("Abbrechen", fontSize = 18.sp) } },
        )
    }

    deleteRequest?.let { request ->
        ConfirmDelete(request, onConfirm = {
            deleteRequest = null
            app.delete(request.titles.map { it.id }.toSet())
        }, onDismiss = { deleteRequest = null })
    }
}

private fun seasonLabel(number: Int) = if (number == 0) "Extras" else "Staffel $number"

/** "45 min" or "noch 12 min" (spec 3.3: progress per episode). */
private fun episodeSubtitle(runtimeSeconds: Double, progress: ProgressEntity?): String {
    val total = (runtimeSeconds / 60).toLong()
    if (ProgressRules.inProgress(progress)) {
        val left = ((runtimeSeconds - progress!!.positionSeconds) / 60).toLong().coerceAtLeast(1)
        return "noch $left min"
    }
    return if (total > 0) "$total min" else ""
}

/** "Weiterschauen" (spec 3.3): one tap goes on where it stopped. */
@Composable
private fun ContinueRow(titles: List<StickTitle>, progress: Map<String, ProgressEntity>, content: StickContent, onClick: (StickTitle) -> Unit) {
    Text(
        "Außerdem angefangen",
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
    )
    LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        items(titles, key = { it.id }) { title ->
            val meta = title.item.item
            val series = meta.seriesId?.let { id -> content.series.firstOrNull { it.info.jellyfinId == id } }
            val image = if (title.isEpisode) title.posterUri ?: meta.seasonNumber?.let { series?.seasonPosters?.get(it) } ?: series?.posterUri else title.posterUri
            val state = progress[title.id]
            Column(Modifier.width(220.dp).clickable { onClick(title) }) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (image != null) AsyncImage(model = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    Icon(
                        Icons.Default.PlayCircle,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(56.dp).background(Color.Black.copy(alpha = 0.35f), CircleShape),
                    )
                    if (ProgressRules.inProgress(state)) ProgressStrip(state!!.positionSeconds / meta.runtimeSeconds.coerceAtLeast(1.0), Modifier.align(Alignment.BottomCenter))
                }
                Spacer(Modifier.height(6.dp))
                Text(series?.info?.name ?: meta.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (title.isEpisode) displayName(title) else if (ProgressRules.inProgress(state)) "ab ${clock(state!!.positionSeconds)}" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun ProgressStrip(fraction: Double, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { fraction.toFloat().coerceIn(0.02f, 1f) },
        modifier = modifier.fillMaxWidth().height(6.dp),
        drawStopIndicator = {},
        gapSize = 0.dp,
    )
}

private data class Tile(
    val key: String,
    val title: String,
    val image: String?,
    val subtitle: String? = null,
    /** How far it was watched, for a bar on the picture. */
    val progress: Float? = null,
    val watched: Boolean = false,
    val onLongClick: (() -> Unit)? = null,
    val onClick: () -> Unit,
)

/** Large poster tiles; as many columns as fit (two on a phone, more on a tablet). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PosterGrid(
    tiles: List<Tile>,
    wide: Boolean = false,
    header: (LazyGridScope.() -> Unit)? = null,
    emptyText: String? = null,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (wide) 260.dp else 150.dp),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        header?.invoke(this)
        emptyText?.let { text ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                )
            }
        }
        items(tiles, key = { it.key }) { tile ->
            Column(Modifier.combinedClickable(onLongClick = tile.onLongClick, onClick = tile.onClick)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(if (wide) 16f / 9f else 2f / 3f)
                        .posterFrame()
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (tile.image != null) {
                        AsyncImage(model = tile.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    } else {
                        Text(tile.title, Modifier.padding(12.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                    }
                    if (tile.watched) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = "Gesehen",
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(30.dp)
                                .background(MaterialTheme.colorScheme.tertiaryContainer, CircleShape),
                        )
                    }
                    tile.progress?.let { ProgressStrip(it.toDouble(), Modifier.align(Alignment.BottomCenter)) }
                }
                Spacer(Modifier.height(8.dp))
                Text(tile.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                tile.subtitle?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun DetailHeader(title: String, onBack: () -> Unit, onDelete: (() -> Unit)? = null) {
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Zurück") }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        onDelete?.let { IconButton(onClick = it) { Icon(Icons.Default.Delete, contentDescription = "Vom Stick löschen") } }
    }
}

/** "87 von 233 GB frei" (spec 6.2). */
@Composable
private fun SpaceBar(stick: StickState.Ready) {
    val free = stick.freeBytes ?: return
    val capacity = stick.capacityBytes?.takeIf { it > 0 } ?: return
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
    ) {
        Text(
            "${gigabytes(free)} von ${gigabytes(capacity)} GB frei",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { 1f - free.toFloat() / capacity },
            modifier = Modifier.width(140.dp).height(6.dp),
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
    }
}

/** The stage for the title watched last (spec 3.3): big, with its picture behind, "Fortsetzen" and "Von vorn". */
@Composable
private fun ContinueHero(title: StickTitle, state: ProgressEntity?, content: StickContent, onResume: () -> Unit, onFromStart: () -> Unit) {
    val meta = title.item.item
    val series = meta.seriesId?.let { id -> content.series.firstOrNull { it.info.jellyfinId == id } }
    val image = if (title.isEpisode) meta.seasonNumber?.let { series?.seasonPosters?.get(it) } ?: series?.posterUri else title.posterUri
    val position = state?.positionSeconds ?: 0
    val left = ((meta.runtimeSeconds - position) / 60).toLong().coerceAtLeast(1)
    val fraction = (position / meta.runtimeSeconds.coerceAtLeast(1.0)).toFloat().coerceIn(0.02f, 1f)
    val warm = MaterialTheme.colorScheme.secondaryContainer
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = 230.dp).posterFrame(12.dp, MaterialTheme.shapes.large)
            .background(Brush.horizontalGradient(listOf(Color(0xFF2A1D12), warm, Color(0xFF7A4A1E)))),
    ) {
        // On a phone the text and buttons need the width: no poster there, and the buttons may wrap.
        val narrow = maxWidth < 520.dp
        // The poster, blurred and wide, as the background (Android 12+ blurs; before, it shows dimmed).
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize().blur(28.dp),
                alpha = 0.55f,
            )
        }
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Black.copy(alpha = 0.15f)))))
        androidx.compose.foundation.layout.Row(
            Modifier.fillMaxWidth().heightIn(min = 230.dp).padding(22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            if (!narrow) Box(Modifier.height(186.dp).aspectRatio(2f / 3f).posterFrame(8.dp, RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer)) {
                if (image != null) AsyncImage(model = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("WEITERSCHAUEN", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Text(series?.info?.name ?: meta.name, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(if (title.isEpisode) displayName(title) else null, "noch $left Min.").joinToString(" · "),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onResume, modifier = Modifier.heightIn(min = 56.dp)) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Fortsetzen", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                    FilledTonalButton(
                        onClick = onFromStart,
                        modifier = Modifier.heightIn(min = 56.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = Color.White.copy(alpha = 0.14f), contentColor = Color.White),
                    ) { Text("Von vorn", fontSize = 18.sp) }
                }
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(5.dp),
                    trackColor = Color.White.copy(alpha = 0.2f),
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
    }
}

fun gigabytes(bytes: Long): String = String.format(Locale.GERMANY, "%.0f", bytes / 1e9)

