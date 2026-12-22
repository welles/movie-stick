package dev.welles.moviestick.ui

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

/** What is on the stick (spec 3.3): movies, series, collections; works without network. */
@Composable
fun StickScreen(app: AppViewModel, modifier: Modifier = Modifier) {
    val state by app.stick.collectAsStateWithLifecycle()
    when (val stick = state) {
        StickState.NotChosen -> ChooseStick(app, modifier)
        StickState.Reading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        StickState.Missing -> Message(modifier, "Stick einstecken")
        StickState.NotWritable -> Message(modifier, "Der Stick ist schreibgeschützt oder voll")
        StickState.Unreadable -> Message(modifier, "Der Stick lässt sich nicht lesen")
        is StickState.Ready -> StickContentScreen(stick, modifier)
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
private fun StickContentScreen(stick: StickState.Ready, modifier: Modifier) {
    var section by rememberSaveable { mutableStateOf(Section.Movies) }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    var openCollection by rememberSaveable { mutableStateOf<String?>(null) }
    val content = stick.content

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
                DetailHeader(series?.info?.name ?: "", onBack = { openSeries = null })
                PosterGrid(
                    content.episodes(openSeries!!).map { episode ->
                        val meta = episode.item.item
                        val number = "S%02dE%02d".format(Locale.ROOT, meta.seasonNumber ?: 0, meta.episodeNumber ?: 0)
                        Tile(episode.id, "$number · ${meta.name}", meta.seasonNumber?.let { series?.seasonPosters?.get(it) } ?: series?.posterUri) {}
                    },
                    wide = true,
                )
            }
            openCollection != null -> {
                val collection = content.collections.firstOrNull { it.info.jellyfinId == openCollection }
                DetailHeader(collection?.info?.name ?: "", onBack = { openCollection = null })
                val ids = collection?.info?.movieIds.orEmpty()
                PosterGrid(ids.mapNotNull { id -> content.movies.firstOrNull { it.id == id } }.map { movieTile(it) {} })
            }
            else -> {
                SecondaryTabRow(selectedTabIndex = section.ordinal) {
                    Section.entries.forEach { entry ->
                        Tab(selected = section == entry, onClick = { section = entry }, text = { Text(entry.label) })
                    }
                }
                when (section) {
                    Section.Movies -> if (content.movies.isEmpty()) Message(Modifier, empty ?: "Noch keine Filme auf dem Stick")
                    else PosterGrid(content.movies.map { movieTile(it) {} })
                    Section.Series -> if (content.series.isEmpty()) Message(Modifier, empty ?: "Noch keine Serien auf dem Stick")
                    else PosterGrid(content.series.map { s ->
                        val count = content.episodes(s.info.jellyfinId).size
                        Tile(s.info.jellyfinId, s.info.name, s.posterUri, subtitle = if (count == 1) "1 Folge" else "$count Folgen") {
                            openSeries = s.info.jellyfinId
                        }
                    })
                    Section.Collections -> if (content.collections.isEmpty()) Message(Modifier, empty ?: "Noch keine Sammlungen auf dem Stick")
                    else PosterGrid(content.collections.map { c ->
                        val here = c.info.movieIds.count { id -> content.titles.any { it.id == id } }
                        Tile(c.info.jellyfinId, c.info.name, c.posterUri, subtitle = "$here von ${maxOf(c.info.total, here)} Filmen") {
                            openCollection = c.info.jellyfinId
                        }
                    })
                }
            }
        }
    }
}

private fun movieTile(movie: StickTitle, onClick: () -> Unit) =
    Tile(movie.id, movie.item.item.name, movie.posterUri, subtitle = movie.item.item.year?.toString(), onClick = onClick)

private data class Tile(val key: String, val title: String, val image: String?, val subtitle: String? = null, val onClick: () -> Unit)

/** Large poster tiles; as many columns as fit (two on a phone, more on a tablet). */
@Composable
private fun PosterGrid(tiles: List<Tile>, wide: Boolean = false) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (wide) 260.dp else 150.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(tiles, key = { it.key }) { tile ->
            Column(Modifier.clickable(onClick = tile.onClick)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(if (wide) 16f / 9f else 2f / 3f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (tile.image != null) {
                        AsyncImage(model = tile.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    } else {
                        Text(tile.title, Modifier.padding(12.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(tile.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                tile.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun DetailHeader(title: String, onBack: () -> Unit) {
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Zurück") }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    }
}

/** "87 von 233 GB frei" (spec 6.2). */
@Composable
private fun SpaceBar(stick: StickState.Ready) {
    val free = stick.freeBytes ?: return
    val capacity = stick.capacityBytes?.takeIf { it > 0 } ?: return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        LinearProgressIndicator(progress = { 1f - free.toFloat() / capacity }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(4.dp))
        Text(
            "${gigabytes(free)} von ${gigabytes(capacity)} GB frei",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

fun gigabytes(bytes: Long): String = String.format(Locale.GERMANY, "%.0f", bytes / 1e9)

