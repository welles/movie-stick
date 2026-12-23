package dev.welles.moviestick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.jobs.JobLines

/** Posters and cards: rounded, lifted off the dark background. */
val PosterShape: Shape = RoundedCornerShape(14.dp)

fun Modifier.posterFrame(elevation: Dp = 10.dp, shape: Shape = PosterShape): Modifier =
    shadow(elevation, shape, clip = false).clip(shape)

/** Filme / Serien / Sammlungen as large pills (the chosen one in gold). */
@Composable
fun <T> SectionPills(entries: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, modifier: Modifier = Modifier, horizontalPadding: Dp = 24.dp) {
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(horizontal = horizontalPadding, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        entries.forEach { entry ->
            val on = entry == selected
            Surface(
                onClick = { onSelect(entry) },
                shape = CircleShape,
                color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Box(Modifier.padding(horizontal = 22.dp, vertical = 12.dp), contentAlignment = Alignment.Center) {
                    Text(label(entry), style = MaterialTheme.typography.titleMedium, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}

/** The navigation's "Aufträge" icon: a ring with the progress of what happens right now around the download arrow. */
@Composable
fun JobsIcon(fraction: Float?, active: Boolean) {
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        if (active) {
            if (fraction != null) {
                CircularProgressIndicator(
                    progress = { fraction.coerceIn(0.02f, 1f) },
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.5.dp,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    gapSize = 0.dp,
                )
            } else {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp, trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
            }
        }
        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(if (active) 13.dp else 24.dp))
    }
}

/** A job's picture: the chosen title's poster (a season's for an episode), from the server. */
@Composable
fun JobPoster(job: JobInfo, imageUrl: (String) -> String, token: String?, width: Dp) {
    Box(Modifier.width(width).aspectRatio(2f / 3f).posterFrame(4.dp, RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        ServerImage(imageUrl(job.sourceItemId), token, "", Modifier.fillMaxSize())
    }
}

/** "Läuft gerade" at the bottom of the stick and catalog pages (while something is open): what happens, how far,
 *  and the way to all jobs. */
@Composable
fun JobsStatusBar(
    current: JobLines.Line,
    pending: Int,
    imageUrl: (String) -> String,
    token: String?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 12.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            JobPoster(current.job, imageUrl, token, 40.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(JobLines.title(current.job), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val more = pending - 1
                Text(
                    current.text + if (more > 0) " · danach noch $more" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (current.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                current.fraction?.let {
                    LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().padding(top = 3.dp), gapSize = 0.dp, drawStopIndicator = {})
                }
            }
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                Text(
                    if (pending > 0) "Alle Aufträge ($pending)" else "Alle Aufträge",
                    Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
