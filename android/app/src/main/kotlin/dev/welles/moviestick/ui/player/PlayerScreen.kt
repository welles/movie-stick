package dev.welles.moviestick.ui.player

import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import dev.welles.moviestick.data.stick.StickTitle
import dev.welles.moviestick.ui.clock
import kotlinx.coroutines.delay
import java.util.Locale

/** The player's screen: the picture, big controls, gestures (spec 6.2). */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(playback: Playback, onClose: () -> Unit) {
    var controls by remember { mutableStateOf(true) }
    // Counts touches: the controls stay as long as someone uses them.
    var touched by remember { mutableIntStateOf(0) }
    var trackDialog by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var feedbackCount by remember { mutableIntStateOf(0) }
    fun show(text: String) {
        feedback = text
        feedbackCount++
    }

    // The screen stays on while a title plays or the next one is about to; paused it may go off (battery away).
    val view = androidx.compose.ui.platform.LocalView.current
    val awake = playback.wantsToPlay || playback.countdown != null
    androidx.compose.runtime.DisposableEffect(awake) {
        view.keepScreenOn = awake
        onDispose { view.keepScreenOn = false }
    }

    if (playback.finished) LaunchedEffect(Unit) { onClose() }
    BackHandler { onClose() }

    LaunchedEffect(controls, playback.isPlaying, touched, trackDialog) {
        if (controls && playback.isPlaying && !trackDialog) {
            delay(4_000)
            controls = false
        }
    }
    LaunchedEffect(feedbackCount) {
        delay(800)
        feedback = null
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    useController = false
                    // Only a picture: keys (Back) go to the screen, not to the view.
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    player = playback.player
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Gestures(
            onTap = { controls = !controls; touched++ },
            onDoubleTap = { forward ->
                playback.seekBy(if (forward) 10 else -10)
                show(if (forward) "+10 s" else "−10 s")
            },
            onFeedback = ::show,
        )
        feedback?.let {
            Text(
                it,
                Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp)).padding(24.dp, 12.dp),
                color = Color.White,
                fontSize = 32.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        AnimatedVisibility(controls && playback.message == null && playback.countdown == null, enter = fadeIn(), exit = fadeOut()) {
            Controls(playback, onClose = onClose, onTracks = { trackDialog = true }, onTouch = { touched++ })
        }
        playback.countdown?.let { seconds ->
            playback.next?.let { Countdown(it, seconds, playback::playNext) { playback.cancelCountdown(); controls = true } }
        }
        playback.message?.let { Message(it, onClose) }
    }

    if (trackDialog) TrackDialog(playback) { trackDialog = false; touched++ }
}

/** Tap: controls on/off; double tap left/right: −/+10 s; swipe up/down left: brightness, right: volume. */
@Composable
private fun Gestures(onTap: () -> Unit, onDoubleTap: (forward: Boolean) -> Unit, onFeedback: (String) -> Unit) {
    val activity = LocalActivity.current
    val audio = LocalContext.current.getSystemService(AudioManager::class.java)
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { offset -> onDoubleTap(offset.x > size.width / 2) },
                )
            }
            .pointerInput(Unit) {
                var left = true
                var brightness = 0f
                var volume = 0f
                detectVerticalDragGestures(
                    onDragStart = { offset ->
                        left = offset.x < size.width / 2
                        val window = activity?.window
                        // Without its own setting yet the window follows the system: start from there.
                        brightness = window?.attributes?.screenBrightness?.takeIf { it >= 0 }
                            ?: (android.provider.Settings.System.getInt(activity?.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f).coerceIn(0.02f, 1f)
                        volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                    },
                ) { change, dragAmount ->
                    change.consume()
                    // A swipe over the whole height goes from darkest to brightest, from silent to loudest.
                    val share = -dragAmount / size.height
                    if (left) {
                        val window = activity?.window ?: return@detectVerticalDragGestures
                        brightness = (brightness + share).coerceIn(0.02f, 1f)
                        window.attributes = window.attributes.apply { screenBrightness = brightness }
                        onFeedback("Helligkeit ${(brightness * 100).toInt()} %")
                    } else {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        volume = (volume + share * max).coerceIn(0f, max.toFloat())
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume.toInt(), 0)
                        onFeedback("Lautstärke ${(volume / max * 100).toInt()} %")
                    }
                }
            },
    )
}

@Composable
private fun Controls(playback: Playback, onClose: () -> Unit, onTracks: () -> Unit, onTouch: () -> Unit) {
    val title = playback.title
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, modifier = Modifier.size(56.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Zurück", tint = Color.White, modifier = Modifier.size(32.dp))
            }
            Text(
                title?.let(::displayName) ?: "",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(48.dp)) {
            BigButton(Icons.Default.Replay10, "10 Sekunden zurück", 64) { playback.seekBy(-10); onTouch() }
            BigButton(if (playback.wantsToPlay) Icons.Default.Pause else Icons.Default.PlayArrow, if (playback.wantsToPlay) "Pause" else "Abspielen", 96) {
                playback.togglePlay(); onTouch()
            }
            BigButton(Icons.Default.Forward10, "10 Sekunden vor", 64) { playback.seekBy(10); onTouch() }
        }

        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
            var dragging by remember { mutableStateOf<Float?>(null) }
            val duration = playback.durationMillis.coerceAtLeast(1)
            Slider(
                value = dragging ?: (playback.positionMillis.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = { dragging = it; onTouch() },
                onValueChangeFinished = {
                    dragging?.let { playback.seekTo((it * duration).toLong()) }
                    dragging = null
                },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val shown = dragging?.let { (it * duration).toLong() } ?: playback.positionMillis
                Text("${clock(shown / 1000)} / ${clock(playback.durationMillis / 1000)}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                // One tap on "Ton" (spec 6.2): sound and subtitles in one place.
                FilledTonalButton(onClick = onTracks, modifier = Modifier.heightIn(min = 56.dp)) {
                    Icon(Icons.Default.Subtitles, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Ton und Untertitel", fontSize = 18.sp)
                }
                if (playback.upcoming() != null) {
                    Spacer(Modifier.width(12.dp))
                    FilledTonalButton(onClick = { playback.skipToNext() }, modifier = Modifier.heightIn(min = 56.dp)) {
                        Icon(Icons.Default.SkipNext, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Nächste Folge", fontSize = 18.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun BigButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, size: Int, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size((size + 24).dp)) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(size.dp))
    }
}

/** "Nächste Folge in 7 s" with "Jetzt abspielen" and "Abbrechen" (spec 3.3). */
@Composable
private fun Countdown(next: StickTitle, seconds: Int, onPlay: () -> Unit, onCancel: () -> Unit) {
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp), contentAlignment = Alignment.BottomEnd) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(24.dp).width(420.dp)) {
                Text("Nächste Folge in $seconds s", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.size(4.dp))
                Text(displayName(next), style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.size(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onPlay, modifier = Modifier.heightIn(min = 56.dp)) { Text("Jetzt abspielen", fontSize = 18.sp) }
                    OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 56.dp)) { Text("Abbrechen", fontSize = 18.sp) }
                }
            }
        }
    }
}

@Composable
private fun Message(text: String, onClose: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.8f)).padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = Color.White, style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.size(24.dp))
            Button(onClick = onClose, modifier = Modifier.heightIn(min = 56.dp)) { Text("Schließen", fontSize = 18.sp) }
        }
    }
}

/** Sound and subtitles side by side, with the tracks' titles from the file (spec 4.2). */
@Composable
private fun TrackDialog(playback: Playback, onDismiss: () -> Unit) {
    val groups = playback.tracks.groups
    val audio = groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { g -> (0 until g.length).filter(g::isTrackSupported).map { g to it } }
    val text = groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).filter(g::isTrackSupported).map { g to it } }
    val textOff = text.none { (g, i) -> g.isTrackSelected(i) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.padding(24.dp).fillMaxWidth(0.9f)) {
            Column(Modifier.padding(24.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    TrackColumn("Ton", Modifier.weight(1f)) {
                        items(audio) { (group, index) ->
                            TrackRow(trackName(group, index, audio.indexOf(group to index)), group.isTrackSelected(index)) {
                                playback.chooseAudio(group, index)
                            }
                        }
                    }
                    TrackColumn("Untertitel", Modifier.weight(1f)) {
                        item { TrackRow("Aus", textOff) { playback.chooseSubtitle(null, 0) } }
                        items(text) { (group, index) ->
                            TrackRow(trackName(group, index, text.indexOf(group to index)), group.isTrackSelected(index)) {
                                playback.chooseSubtitle(group, index)
                            }
                        }
                    }
                }
                Spacer(Modifier.size(16.dp))
                Button(onClick = onDismiss, modifier = Modifier.align(Alignment.End).heightIn(min = 56.dp)) { Text("Fertig", fontSize = 18.sp) }
            }
        }
    }
}

@Composable
private fun TrackColumn(label: String, modifier: Modifier, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.size(8.dp))
        LazyColumn(Modifier.heightIn(max = 320.dp), content = content)
    }
}

@Composable
private fun TrackRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** The track's title from the file ("Deutsch 5.1"), else its language, else a number. */
private fun trackName(group: Tracks.Group, index: Int, position: Int): String {
    val format = group.getTrackFormat(index)
    format.label?.takeIf { it.isNotBlank() }?.let { return it }
    val language = format.language?.takeIf { it.isNotBlank() && it != "und" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.GERMAN) }
    return language?.takeIf { it.isNotBlank() } ?: "Spur ${position + 1}"
}

/** "Das Boot" or "S01E02 · Folgentitel". */
fun displayName(title: StickTitle): String {
    val item = title.item.item
    if (!title.isEpisode) return item.name
    return "S%02dE%02d · %s".format(Locale.ROOT, item.seasonNumber ?: 0, item.episodeNumber ?: 0, item.name)
}
