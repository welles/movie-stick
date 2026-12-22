package dev.welles.moviestick.ui.player

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.data.progress.AudioChoice
import dev.welles.moviestick.data.progress.ProgressRules
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.data.stick.StickTitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One playback session of the player screen (spec 6.4): the ExoPlayer, what it plays, and saving the progress.
 *  Lives as long as the player activity; [scope] is the activity's. */
class Playback(context: Context, private val container: AppContainer, private val scope: CoroutineScope) {
    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .setSeekBackIncrementMs(SEEK_MILLIS)
        .setSeekForwardIncrementMs(SEEK_MILLIS)
        .build()

    var title by mutableStateOf<StickTitle?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    /** Playing or about to (buffering): what the play/pause button shows. */
    var wantsToPlay by mutableStateOf(false)
        private set
    var positionMillis by mutableLongStateOf(0)
        private set
    var durationMillis by mutableLongStateOf(0)
        private set
    var tracks by mutableStateOf(Tracks.EMPTY)
        private set

    /** Playback stopped for good with this message (stick pulled, unreadable file). */
    var message by mutableStateOf<String?>(null)
        private set

    /** The next episode and the seconds until it starts (spec 3.3); null without a countdown. */
    var next by mutableStateOf<StickTitle?>(null)
        private set
    var countdown by mutableStateOf<Int?>(null)
        private set

    /** Nothing more to play: the screen closes. */
    var finished by mutableStateOf(false)
        private set

    /** The screen is on show: only then a title starts by itself (not a next episode after Home was pressed). */
    var visible = true

    /** Loaded while the screen was not on show: it starts once it is again. */
    private var startWhenShown = false

    fun shown() {
        visible = true
        if (startWhenShown && message == null) player.play()
        startWhenShown = false
    }

    private val accountId = container.session.account.value?.userId ?: ""
    private var choiceApplied = false
    private var lastSave = 0L
    /** Where a jump into the last tenth landed (null: none): the end of a title only counts as watched once it
     *  played on a minute from there, or reached the end. */
    private var jumpedTo: Long? = null
    private var countdownJob: Job? = null
    private var nextJob: Job? = null

    init {
        // Subtitles off unless forced ones in the audio's language (spec 6.4): the "default" flag of a subtitle does
        // not turn it on.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                // Not while buffering after a seek: a slider dragged past 90 % on the way back is no "watched".
                if (!playing && player.playbackState != Player.STATE_BUFFERING) save()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                wantsToPlay = playWhenReady && player.playbackState != Player.STATE_ENDED
            }

            override fun onPlaybackStateChanged(state: Int) {
                wantsToPlay = player.playWhenReady && state != Player.STATE_ENDED
                updateTimes()
                if (state == Player.STATE_ENDED) ended()
            }

            override fun onTracksChanged(changed: Tracks) {
                tracks = changed
                applyAudioChoice(changed)
            }

            override fun onPlayerError(error: PlaybackException) = failed(error)
        })
        scope.launch {
            while (isActive) {
                updateTimes()
                if (player.isPlaying && System.currentTimeMillis() - lastSave >= SAVE_EVERY_MILLIS) save()
                delay(500)
            }
        }
        // Stick pulled while playing (spec 6.4): stop with a message, the position stays.
        scope.launch {
            container.stick.state.collect { state ->
                if (title != null && message == null && state !is StickState.Ready && state !is StickState.Reading) stickGone()
            }
        }
    }

    /** Starts [title] where it was left, or from the start. */
    fun start(title: StickTitle, fromStart: Boolean) {
        scope.launch {
            val saved = if (fromStart) null else container.progress.get(accountId, title.id)
            load(title, saved?.takeIf(ProgressRules::inProgress)?.positionSeconds ?: 0)
        }
    }

    private fun load(title: StickTitle, startSeconds: Long) {
        cancelCountdown()
        this.title = title
        jumpedTo = null
        choiceApplied = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        player.setMediaItem(MediaItem.fromUri(title.videoUri), startSeconds * 1000)
        player.prepare()
        player.playWhenReady = visible
        startWhenShown = !visible
    }

    fun togglePlay() {
        if (message != null) return
        cancelCountdown()
        if (player.playbackState == Player.STATE_ENDED) {
            jumpedTo = null
            player.seekTo(0)
            player.play()
            return
        }
        // By the intent, not isPlaying: while buffering (after a jump, a slow stick) a tap still pauses.
        if (player.playWhenReady) player.pause() else player.play()
    }

    fun seekBy(seconds: Int) = seekTo(player.currentPosition + seconds * 1000L)

    /** A jump into the last tenth arms the rule; a jump back before it ends it. */
    private fun noteSeek(targetMillis: Long) {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        jumpedTo = ProgressRules.jumpedTo(player.currentPosition, targetMillis, duration, jumpedTo)
    }

    /** A jump never ends a title by itself (that would count as watched): it stops a few seconds before the end,
     *  or where playback already is. */
    fun seekTo(millis: Long) {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        val target = ProgressRules.seekTarget(millis, player.currentPosition, duration)
        // Forward at the end (also under the countdown): nothing to move to.
        if (millis > player.currentPosition && target <= player.currentPosition) return
        noteSeek(target)
        // Watching the end again: the next episode does not cut it off.
        cancelCountdown()
        player.seekTo(target)
        updateTimes()
    }

    fun playNext() {
        val upcoming = next ?: return
        nextJob?.cancel()
        nextJob = scope.launch {
            val saved = container.progress.get(accountId, upcoming.id)
            load(upcoming, saved?.takeIf(ProgressRules::inProgress)?.positionSeconds ?: 0)
        }
    }

    fun cancelCountdown() {
        // Also a next episode about to load: "Abbrechen" or leaving wins against it.
        nextJob?.cancel()
        nextJob = null
        countdownJob?.cancel()
        countdownJob = null
        countdown = null
        next = null
    }

    /** The episode after this one on the stick, for the "Nächste Folge" button. */
    fun upcoming(): StickTitle? {
        val current = title ?: return null
        val content = (container.stick.state.value as? StickState.Ready)?.content ?: return null
        return ProgressRules.nextEpisode(content, current)
    }

    fun skipToNext() {
        val upcoming = upcoming() ?: return
        save()
        next = upcoming
        playNext()
    }

    /** Audio choice of the title, for series of the series (spec 6.4). */
    private fun choiceKey(title: StickTitle) = title.item.item.seriesId ?: title.id

    fun chooseAudio(group: Tracks.Group, index: Int) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
        val format = group.getTrackFormat(index)
        title?.let { container.trackChoices.setAudio(choiceKey(it), AudioChoice(format.language, format.label)) }
    }

    /** A subtitle track, or none (null). */
    fun chooseSubtitle(group: Tracks.Group?, index: Int) {
        val builder = player.trackSelectionParameters.buildUpon()
        if (group == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
        }
        player.trackSelectionParameters = builder.build()
    }

    private fun applyAudioChoice(tracks: Tracks) {
        if (choiceApplied) return
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audio.isEmpty()) return
        choiceApplied = true
        val current = title ?: return
        val choice = container.trackChoices.audio(choiceKey(current)) ?: return
        val candidates = audio.flatMap { group -> (0 until group.length).map { group to it } }
            .filter { (group, index) -> group.isTrackSupported(index) }
        val match = candidates.firstOrNull { (g, i) -> g.getTrackFormat(i).let { it.label == choice.label && it.language == choice.language } }
            ?: candidates.firstOrNull { (g, i) -> g.getTrackFormat(i).language == choice.language }
            ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
            .build()
    }

    private fun updateTimes() {
        positionMillis = player.currentPosition.coerceAtLeast(0)
        durationMillis = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
            ?: ((title?.item?.item?.runtimeSeconds ?: 0.0) * 1000).toLong()
    }

    /** Stores where playback stands. Started at once, in the app's scope: it survives the screen closing, and saves
     *  queue up in the order they were made. */
    private fun save(positionMillis: Long = player.currentPosition, ended: Boolean = false) {
        val current = title ?: return
        if (player.playbackState == Player.STATE_IDLE && message == null && positionMillis <= 0) return
        val now = System.currentTimeMillis()
        lastSave = now
        val durationSeconds = (player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000))
            ?: current.item.item.runtimeSeconds.toLong()
        // Jumped into the last tenth (by mistake, to look at the credits): kept as it was until it really played
        // on there for a while or reached the end.
        if (ProgressRules.holdBack(positionMillis, durationSeconds * 1000, jumpedTo, ended)) return
        container.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            container.progress.watched(accountId, current.id, positionMillis.coerceAtLeast(0) / 1000, durationSeconds)
        }
    }

    private fun ended() {
        val current = title ?: return
        save(player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: player.currentPosition, ended = true)
        val content = (container.stick.state.value as? StickState.Ready)?.content
        val upcoming = content?.let { ProgressRules.nextEpisode(it, current) }
        if (upcoming == null) {
            finished = true
            return
        }
        next = upcoming
        countdownJob?.cancel()
        countdownJob = scope.launch {
            for (left in COUNTDOWN_SECONDS downTo 1) {
                countdown = left
                delay(1000)
            }
            playNext()
        }
    }

    private fun failed(error: PlaybackException) {
        save(positionMillis)
        cancelCountdown()
        // Stopped for good: the screen may go off.
        player.pause()
        val io = error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED until PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        message = if (io) STICK_GONE else "Dieser Titel lässt sich nicht abspielen."
        // Was the stick pulled? The list shows it right after.
        if (io) container.stick.refresh()
    }

    private fun stickGone() {
        save(positionMillis)
        cancelCountdown()
        player.pause()
        player.stop()
        message = STICK_GONE
    }

    /** At the end of the screen: the last position is saved, then synced if the app is at home. */
    fun close() {
        visible = false
        cancelCountdown()
        player.pause()
        if (message == null) save()
        container.syncProgress()
    }

    fun release() {
        player.release()
    }

    private companion object {
        const val SEEK_MILLIS = 10_000L
        const val SAVE_EVERY_MILLIS = 10_000L
        const val COUNTDOWN_SECONDS = 10
        const val STICK_GONE = "Der Stick ist nicht mehr erreichbar. Die Stelle ist gemerkt."
    }
}
