package dev.welles.moviestick.ui.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import dev.welles.moviestick.MovieStickApp
import dev.welles.moviestick.data.stick.StickState
import dev.welles.moviestick.ui.MovieStickTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The player (spec 6.2, 6.4): full screen, landscape, the screen stays on while playing. */
class PlayerActivity : ComponentActivity() {
    private var playback: Playback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as MovieStickApp).container
        // Restarted by the system (rare: size changes do not restart it): the title that played last.
        val itemId = savedInstanceState?.getString(EXTRA_ITEM) ?: intent.getStringExtra(EXTRA_ITEM)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val fromStart = savedInstanceState == null && intent.getBooleanExtra(EXTRA_FROM_START, false)
        lifecycleScope.launch {
            // After the system restarted the app, the stick is still being read: wait for it, not for the cache.
            val state = container.stick.state.first { state ->
                when (state) {
                    StickState.Reading -> false
                    is StickState.Ready -> !state.refreshing || state.content.titles.any { it.id == itemId }
                    else -> true
                }
            }
            val title = (state as? StickState.Ready)?.content?.titles?.firstOrNull { it.id == itemId }
            if (title == null) {
                Toast.makeText(this@PlayerActivity, "Der Titel ist nicht auf dem Stick.", Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            // The account the progress belongs to: also read anew after the system restarted the app.
            container.session.loaded.first { it }
            val playback = Playback(this@PlayerActivity, container, lifecycleScope).also { playback = it }
            // Stopped while the stick was read: it waits for the screen to show again.
            playback.visible = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            playback.start(title, fromStart)
            setContent {
                MovieStickTheme { PlayerScreen(playback, onClose = {
                    // At once, not in onStop, which may come seconds later: no sound over the list, the right position.
                    playback.close()
                    finish()
                }) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        playback?.title?.let { outState.putString(EXTRA_ITEM, it.id) }
    }

    override fun onStart() {
        super.onStart()
        (application as MovieStickApp).container.playersVisible.incrementAndGet()
        playback?.shown()
    }

    override fun onStop() {
        super.onStop()
        (application as MovieStickApp).container.playersVisible.decrementAndGet()
        playback?.close()
    }

    override fun onDestroy() {
        playback?.release()
        playback = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_ITEM = "item"
        private const val EXTRA_FROM_START = "fromStart"

        fun intent(context: Context, itemId: String, fromStart: Boolean): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_ITEM, itemId)
                .putExtra(EXTRA_FROM_START, fromStart)
    }
}
